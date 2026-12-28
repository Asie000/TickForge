package com.tickforge.persistence;

import com.tickforge.config.SchemaMigrator;
import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.PriceScale;
import com.tickforge.domain.Side;
import com.tickforge.market.FxRateService;
import com.tickforge.market.InstrumentCatalog;
import com.tickforge.market.QuoteHub;
import com.tickforge.market.SymbolMapper;
import com.tickforge.market.bar.KlineHistoryService;
import com.tickforge.market.bar.RealTimeBarAggregator;
import com.tickforge.market.bot.VirtualMarketMaker;
import com.tickforge.market.calendar.MarketCalendar;
import com.tickforge.market.feed.MarketGateway;
import com.tickforge.matching.MatchingEngineService;
import com.tickforge.matching.core.BookSnapshot;
import com.tickforge.matching.core.ExecutionReport;
import com.tickforge.matching.core.MatchResult;
import com.tickforge.matching.event.CommandResult;
import com.tickforge.matching.event.EngineEvent;
import com.tickforge.matching.event.LedgerWalEntry;
import com.tickforge.matching.settlement.AccountBalance;
import com.tickforge.matching.settlement.LedgerService;
import com.tickforge.matching.settlement.LedgerSnapshot;
import com.tickforge.matching.settlement.Position;
import com.tickforge.matching.settlement.TradeSettlement;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 交易运行时协调器：
 * 1. 启动恢复：SQLite 检查点快照（资金/持仓/挂单/reservation 严格同一水位） + 重放 seq > checkpoint 的 WAL 增量，
 *    精确恢复崩溃前已确认的全部成交与挂单（不强制撤销挂单、不重复冻结、不丢失未落库成交）；
 * 2. 引擎事件外发：无界队列严格不丢事件，独立消费者线程更新订单跟踪与 orders/trade_execution（成交按 exec_key 幂等）；
 * 3. 检查点持久化：只在单写线程中串行推进 last_wal_seq，同一事务内补齐所有 seq<=水位 的成交明细，提交后原子压缩 WAL；
 * 4. K 线：ohlcv_bar 只持久化外部真实历史（source='HISTORY'），实时聚合柱只留内存，绝不污染回测数据。
 */
@Service
public class TradingRuntimeService {

    private static final Logger log = LoggerFactory.getLogger(TradingRuntimeService.class);

    public record Notification(String type, Object payload) {
    }

    public record OrderSubmitResponse(
            boolean success,
            String rejectReason,
            long orderId,
            String symbol,
            String side,
            String orderType,
            String status,
            long qty,
            long filledQty,
            BigDecimal avgFillPrice,
            long canceledQty,
            boolean resting
    ) {
    }

    public record PositionView(
            String symbol,
            String name,
            long totalQty,
            long availableQty,
            long frozenQty,
            BigDecimal avgCost,
            BigDecimal lastPrice,
            BigDecimal marketValue,
            BigDecimal unrealizedPnl,
            BigDecimal realizedPnl,
            String currency
    ) {
    }

    public record AccountSummary(
            String accountId,
            List<AccountBalance> balances,
            List<PositionView> positions,
            BigDecimal totalEquityCny,
            BigDecimal totalAvailableCny,
            Map<String, BigDecimal> fxRates
    ) {
    }

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final MatchingEngineService engine;
    private final LedgerService ledgerService;
    private final InstrumentCatalog catalog;
    private final MarketGateway marketGateway;
    private final VirtualMarketMaker marketMaker;
    private final RealTimeBarAggregator barAggregator;
    private final KlineHistoryService klineHistoryService;
    private final QuoteHub quoteHub;
    private final FxRateService fxRateService;
    private final MarketCalendar marketCalendar;

    private final String defaultAccountId;
    private final BigDecimal initialCny;
    private final BigDecimal initialHkd;
    private final BigDecimal initialUsd;

    // 无界队列 + offer 必然成功，杜绝静默丢事件导致账本与订单记录分叉
    private final BlockingQueue<EngineEvent> engineEvents = new LinkedBlockingQueue<>();
    private final BlockingQueue<Runnable> dbSideTasks = new LinkedBlockingQueue<>(50_000);
    private final UserOrderTracker orderTracker = new UserOrderTracker();
    private final List<java.util.function.Consumer<Notification>> notificationListeners = new CopyOnWriteArrayList<>();

    private final Thread consumerThread;
    private final Thread historyLoaderThread;
    private final AtomicBoolean ready = new AtomicBoolean(false);
    private volatile boolean running = true;
    private final Map<String, String> lastT1SettleDate = new ConcurrentHashMap<>();
    private volatile boolean allowManualSettle;

    @org.springframework.beans.factory.annotation.Autowired
    public TradingRuntimeService(
            DataSource dataSource,
            MatchingEngineService engine,
            LedgerService ledgerService,
            InstrumentCatalog catalog,
            MarketGateway marketGateway,
            VirtualMarketMaker marketMaker,
            RealTimeBarAggregator barAggregator,
            KlineHistoryService klineHistoryService,
            QuoteHub quoteHub,
            FxRateService fxRateService,
            MarketCalendar marketCalendar,
            @Value("${tickforge.account.default-id:default}") String defaultAccountId,
            @Value("${tickforge.account.initial-cny:2000000}") BigDecimal initialCny,
            @Value("${tickforge.account.initial-hkd:1000000}") BigDecimal initialHkd,
            @Value("${tickforge.account.initial-usd:200000}") BigDecimal initialUsd,
            @Value("${tickforge.account.allow-manual-settle:false}") boolean allowManualSettle
    ) {
        this.dataSource = dataSource;
        this.jdbc = new JdbcTemplate(dataSource);
        this.txTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.engine = engine;
        this.ledgerService = ledgerService;
        this.catalog = catalog;
        this.marketGateway = marketGateway;
        this.marketMaker = marketMaker;
        this.barAggregator = barAggregator;
        this.klineHistoryService = klineHistoryService;
        this.quoteHub = quoteHub;
        this.fxRateService = fxRateService;
        this.marketCalendar = marketCalendar;
        this.defaultAccountId = defaultAccountId;
        this.initialCny = initialCny;
        this.initialHkd = initialHkd;
        this.initialUsd = initialUsd;
        this.allowManualSettle = allowManualSettle;

        this.consumerThread = new Thread(this::consumerLoop, "tickforge-db-writer");
        this.consumerThread.setDaemon(true);
        this.historyLoaderThread = new Thread(this::preloadHistoricalBars, "tickforge-history-loader");
        this.historyLoaderThread.setDaemon(true);
    }

    public TradingRuntimeService(
            DataSource dataSource, MatchingEngineService engine, LedgerService ledgerService,
            InstrumentCatalog catalog, MarketGateway marketGateway, VirtualMarketMaker marketMaker,
            RealTimeBarAggregator barAggregator, KlineHistoryService klineHistoryService,
            QuoteHub quoteHub, FxRateService fxRateService, MarketCalendar marketCalendar,
            String defaultAccountId, BigDecimal initialCny, BigDecimal initialHkd, BigDecimal initialUsd
    ) {
        this(dataSource, engine, ledgerService, catalog, marketGateway, marketMaker, barAggregator,
                klineHistoryService, quoteHub, fxRateService, marketCalendar,
                defaultAccountId, initialCny, initialHkd, initialUsd, false);
    }

    public void start() throws Exception {
        start(true);
    }

    public synchronized void start(boolean autoStartFeedGateway) throws Exception {
        if (ready.get()) {
            return;
        }
        SchemaMigrator.migrate(dataSource);
        fxRateService.initFromDatabase();

        // 1. 恢复标的目录
        Map<String, Map<String, Object>> dbInstruments = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT * FROM instrument")) {
            dbInstruments.put(String.valueOf(row.get("symbol")), row);
        }
        for (Instrument preset : catalog.all()) {
            Map<String, Object> row = dbInstruments.get(preset.symbol());
            Instrument merged = preset;
            boolean inWatch = catalog.isInWatchlist(preset.symbol());
            String liq = catalog.liquidityMode(preset.symbol());
            if (row != null) {
                long lot = ((Number) row.get("lot_size")).longValue();
                int tPlus = ((Number) row.get("t_plus")).intValue();
                merged = new Instrument(preset.symbol(), preset.name(), preset.market(), preset.currency(), lot, 4, tPlus);
                inWatch = ((Number) row.get("in_watchlist")).intValue() == 1;
                liq = String.valueOf(row.getOrDefault("liquidity_mode", liq));
            }
            catalog.register(merged, inWatch, liq);
            engine.registerInstrument(merged);
            upsertInstrumentRow(merged, inWatch, liq);
        }

        Long maxOrderId = jdbc.queryForObject("SELECT COALESCE(MAX(order_id), 0) FROM orders", Long.class);
        engine.ensureMinOrderId(maxOrderId == null ? 0L : maxOrderId);

        // 2. 读取 SQLite 检查点快照（资金/持仓严格原样恢复，不合并 frozen）
        List<AccountBalance> dbBalances = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT * FROM account_balance")) {
            dbBalances.add(new AccountBalance(
                    String.valueOf(row.get("account_id")), String.valueOf(row.get("currency")),
                    new BigDecimal(String.valueOf(row.get("available"))),
                    new BigDecimal(String.valueOf(row.get("frozen")))));
        }
        if (dbBalances.isEmpty()) {
            dbBalances.add(new AccountBalance(defaultAccountId, "CNY", initialCny, BigDecimal.ZERO));
            dbBalances.add(new AccountBalance(defaultAccountId, "HKD", initialHkd, BigDecimal.ZERO));
            dbBalances.add(new AccountBalance(defaultAccountId, "USD", initialUsd, BigDecimal.ZERO));
        }
        List<Position> dbPositions = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT * FROM position")) {
            dbPositions.add(new Position(
                    String.valueOf(row.get("account_id")), String.valueOf(row.get("symbol")),
                    ((Number) row.get("total_qty")).longValue(),
                    ((Number) row.get("available_qty")).longValue(),
                    ((Number) row.get("frozen_qty")).longValue(),
                    new BigDecimal(String.valueOf(row.get("avg_cost"))),
                    new BigDecimal(String.valueOf(row.get("realized_pnl")))));
        }

        long checkpointWalSeq = 0L;
        List<Map<String, Object>> metaRows = jdbc.queryForList(
                "SELECT meta_value FROM runtime_meta WHERE meta_key='last_wal_seq'");
        if (!metaRows.isEmpty()) {
            checkpointWalSeq = Long.parseLong(String.valueOf(metaRows.getFirst().get("meta_value")));
        }

        List<LedgerWalEntry.ReservationState> reservations = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM reservation_snapshot")) {
            reservations.add(new LedgerWalEntry.ReservationState(
                    ((Number) r.get("order_id")).longValue(),
                    String.valueOf(r.get("account_id")), String.valueOf(r.get("currency")),
                    String.valueOf(r.get("symbol")), String.valueOf(r.get("side")),
                    new BigDecimal(String.valueOf(r.get("remaining_frozen_cash"))),
                    ((Number) r.get("remaining_frozen_qty")).longValue(),
                    new BigDecimal(String.valueOf(r.get("cum_filled_amount"))),
                    ((Number) r.get("cum_filled_qty")).longValue(),
                    new BigDecimal(String.valueOf(r.get("cum_fee_charged")))));
        }

        List<com.tickforge.matching.core.RestingOrderSnapshot> restingOrders = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM resting_snapshot")) {
            restingOrders.add(new com.tickforge.matching.core.RestingOrderSnapshot(
                    ((Number) r.get("order_id")).longValue(),
                    String.valueOf(r.get("account_id")), String.valueOf(r.get("symbol")),
                    String.valueOf(r.get("side")), String.valueOf(r.get("order_type")),
                    ((Number) r.get("price_fixed")).longValue(),
                    ((Number) r.get("original_qty")).longValue(),
                    ((Number) r.get("remaining_qty")).longValue(),
                    String.valueOf(r.get("status")),
                    ((Number) r.get("is_bot")).intValue() == 1));
        }

        LedgerSnapshot baseline = new LedgerSnapshot(dbBalances, dbPositions, System.currentTimeMillis(),
                checkpointWalSeq, reservations, restingOrders);
        engine.recoverFromBaseline(baseline);
        List<EngineEvent> replayedEvents = engine.replayWalAfter(checkpointWalSeq);
        if (!replayedEvents.isEmpty()) {
            log.info("Recovered {} WAL incremental events after checkpoint seq {}", replayedEvents.size(), checkpointWalSeq);
        }

        // 3. 预载 orders 表进订单跟踪器（含 filled_amount），再叠加本次重放事件
        loadTrackerFromOrdersTable();
        Set<Long> touchedOrderIds = new HashSet<>();
        for (EngineEvent e : replayedEvents) {
            for (OrderView o : orderTracker.apply(e)) touchedOrderIds.add(o.orderId());
        }

        // 4. 在同一事务里落库恢复后的自洽状态与检查点水位
        LedgerSnapshot postRecoverySnap = engine.getLedgerSnapshot();
        persistFullCheckpointTx(postRecoverySnap, touchedOrderIds);

        // 5. 挂载监听器并启动单写线程与行情
        engine.addEventListener(this::onEngineEventFromMatchingThread);
        marketGateway.addTickConsumer(quoteHub::onExternalTick);
        marketGateway.addTickConsumer(barAggregator::onTick);
        marketGateway.addTickConsumer(marketMaker::onTick);
        marketGateway.setInstrumentSupplier(catalog::all);

        running = true;
        consumerThread.start();
        ready.set(true);
        if (autoStartFeedGateway) {
            marketGateway.start();
        }
        historyLoaderThread.start();
    }

    public boolean isAllowManualSettle() {
        return allowManualSettle;
    }

    public boolean isReady() {
        return ready.get();
    }

    private void loadTrackerFromOrdersTable() {
        List<OrderView> existing = new ArrayList<>();
        Map<Long, BigDecimal> amounts = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM orders WHERE is_bot=0 ORDER BY order_id DESC LIMIT 5000")) {
            OrderView v = orderViewFromRow(r);
            // orderViewFromRow 使用真实 updated_at 解析毫秒时间
            existing.add(v);
            amounts.put(v.orderId(), new BigDecimal(String.valueOf(r.get("filled_amount"))));
        }
        orderTracker.loadFromDatabase(existing, amounts);
    }

    private OrderView orderViewFromRow(Map<String, Object> r) {
        long qty = ((Number) r.get("qty")).longValue();
        long filled = ((Number) r.get("filled_qty")).longValue();
        BigDecimal avg = new BigDecimal(String.valueOf(r.get("avg_fill_price")));
        BigDecimal amt = r.get("filled_amount") != null ? new BigDecimal(String.valueOf(r.get("filled_amount")))
                : avg.multiply(BigDecimal.valueOf(filled));
        return new OrderView(
                ((Number) r.get("order_id")).longValue(),
                String.valueOf(r.get("account_id")), String.valueOf(r.get("symbol")),
                String.valueOf(r.get("side")), String.valueOf(r.get("order_type")),
                new BigDecimal(String.valueOf(r.get("price"))), qty, filled, avg,
                String.valueOf(r.get("status")),
                r.get("reject_reason") != null ? String.valueOf(r.get("reject_reason")) : null,
                ((Number) r.get("is_bot")).intValue(), parseSqliteTimeMs(r.get("created_at")),
                parseSqliteTimeMs(r.get("updated_at")), amt);
    }

    private long parseSqliteTimeMs(Object raw) {
        if (raw == null) return 0L;
        try {
            String s = raw.toString();
            java.time.LocalDateTime dt = s.length() >= 19
                    ? java.time.LocalDateTime.parse(s.substring(0, 19), java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    : java.time.LocalDate.parse(s.substring(0, 10)).atStartOfDay();
            return dt.atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        } catch (Exception e) {
            return 0L;
        }
    }

    private void onEngineEventFromMatchingThread(EngineEvent event) {
        engineEvents.offer(event); // 无界队列永不失败，绝不静默丢事件
    }

    public void addNotificationListener(java.util.function.Consumer<Notification> listener) {
        notificationListeners.add(listener);
    }

    private void consumerLoop() {
        while (running) {
            try {
                EngineEvent first = engineEvents.poll(200, TimeUnit.MILLISECONDS);
                List<EngineEvent> batch = new ArrayList<>();
                if (first != null) {
                    batch.add(first);
                    engineEvents.drainTo(batch, 499);
                }
                List<Runnable> sideWork = new ArrayList<>();
                dbSideTasks.drainTo(sideWork, 50);

                if (!batch.isEmpty()) {
                    // 同一批失败必须重试，绝不带着失败批次继续推进后续 checkpoint
                    int attempts = 0;
                    while (true) {
                        try {
                            processEngineBatch(batch);
                            break;
                        } catch (Exception ex) {
                            attempts++;
                            if (attempts >= 5) {
                                log.error("Engine batch persistence failed after 5 attempts, halting DB consumer to protect consistency", ex);
                                running = false;
                                throw ex;
                            }
                            Thread.sleep(200L);
                        }
                    }
                }
                for (Runnable r : sideWork) {
                    try {
                        r.run();
                    } catch (Exception e) {
                        log.error("Side DB task failed", e);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (!running) {
                    break;
                }
            } catch (Throwable t) {
                log.error("DB consumer loop error", t);
                if (!running) break;
            }
        }
    }

    private void processEngineBatch(List<EngineEvent> batch) {
        Map<Long, OrderView> changedOrders = new HashMap<>();
        List<RowTrade> tradesToInsert = new ArrayList<>();
        Map<String, BookSnapshot> snapshots = new HashMap<>();

        for (EngineEvent e : batch) {
            List<OrderView> changed = orderTracker.apply(e);
            for (OrderView o : changed) {
                changedOrders.put(o.orderId(), o);
            }
            if (e.bookSnapshot() != null) {
                snapshots.put(e.symbol(), e.bookSnapshot());
            }
            if (e.hasTrades()) {
                for (int i = 0; i < e.trades().size(); i++) {
                    ExecutionReport tr = e.trades().get(i);
                    if (tr.buyerBot() && tr.sellerBot()) {
                        continue;
                    }
                    TradeSettlement st = (e.settlements() != null && i < e.settlements().size())
                            ? e.settlements().get(i) : null;
                    String execKey = e.walSeq() > 0 ? (e.walSeq() + ":" + i) : null;
                    tradesToInsert.add(new RowTrade(tr, st, execKey));
                }
            }
        }

        for (BookSnapshot snap : snapshots.values()) {
            quoteHub.onInternalBook(snap);
        }

        List<OrderView> ordersList = new ArrayList<>(changedOrders.values());
        txTemplate.executeWithoutResult(status -> {
            upsertOrdersBatch(ordersList);
            insertTradesBatch(tradesToInsert);
        });

        for (OrderView o : ordersList) {
            notifyListeners(new Notification("ORDER_UPDATE", o));
        }
        for (EngineEvent e : batch) {
            if (e.hasTrades()) {
                for (ExecutionReport tr : e.trades()) {
                    if (!tr.buyerBot() || !tr.sellerBot()) {
                        notifyListeners(new Notification("TRADE", tradeToMap(tr)));
                    }
                }
            }
        }
    }

    private Map<String, Object> tradeToMap(ExecutionReport tr) {
        Map<String, Object> m = new HashMap<>();
        m.put("buyOrderId", tr.buyOrderId());
        m.put("sellOrderId", tr.sellOrderId());
        m.put("symbol", tr.symbol());
        m.put("price", PriceScale.toBigDecimal(tr.priceFixed()).stripTrailingZeros());
        m.put("qty", tr.qty());
        m.put("buyerBot", tr.buyerBot());
        m.put("sellerBot", tr.sellerBot());
        m.put("time", System.currentTimeMillis());
        return m;
    }

    private void notifyListeners(Notification n) {
        for (var listener : notificationListeners) {
            try {
                listener.accept(n);
            } catch (Exception e) {
                log.warn("Notification listener failed, continuing others: {}", e.getMessage());
            }
        }
    }

    private record RowTrade(ExecutionReport report, TradeSettlement settlement, String execKey) {
    }

    private void upsertOrdersBatch(List<OrderView> orders) {
        if (orders.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("""
                INSERT INTO orders(order_id, account_id, symbol, side, order_type, price, qty, filled_qty,
                                   avg_fill_price, filled_amount, status, reject_reason, is_bot, created_at, updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,0, datetime('now','localtime'), datetime('now','localtime'))
                ON CONFLICT(order_id) DO UPDATE SET
                    filled_qty=excluded.filled_qty,
                    avg_fill_price=excluded.avg_fill_price,
                    filled_amount=excluded.filled_amount,
                    status=excluded.status,
                    reject_reason=excluded.reject_reason,
                    updated_at=datetime('now','localtime')
                """, orders.stream().map(o -> new Object[]{
                o.orderId(), o.accountId(), o.symbol(), o.side(), o.orderType(),
                o.price().toPlainString(), o.qty(), o.filledQty(), o.avgFillPrice().toPlainString(),
                o.filledAmount() != null ? o.filledAmount().toPlainString() : "0", o.status(), o.rejectReason()
        }).toList());
    }

    private void insertTradesBatch(List<RowTrade> trades) {
        if (trades.isEmpty()) {
            return;
        }
        List<Object[]> args = new ArrayList<>(trades.size());
        for (RowTrade rt : trades) {
            ExecutionReport tr = rt.report();
            BigDecimal fb = rt.settlement() != null ? rt.settlement().buyerFeeDelta() : BigDecimal.ZERO;
            BigDecimal fs = rt.settlement() != null ? rt.settlement().sellerFeeDelta() : BigDecimal.ZERO;
            args.add(new Object[]{
                    rt.execKey(), tr.symbol(), tr.buyOrderId(), tr.sellOrderId(),
                    PriceScale.toBigDecimal(tr.priceFixed()).toPlainString(), tr.qty(),
                    fb.toPlainString(), fs.toPlainString()
            });
        }
        jdbc.batchUpdate("INSERT INTO trade_execution(exec_key, symbol, buy_order_id, sell_order_id, price, qty, fee_buyer, fee_seller) "
                + "VALUES (?,?,?,?,?,?,?,?) ON CONFLICT(exec_key) DO NOTHING", args);
    }

    /**
     * 唯一允许写 account_balance / position / 挂单快照 / last_wal_seq 的方法，严格在单写线程串行执行。
     * 同一事务内补齐全部 seq <= snap.appliedWalSeq() 的成交明细，保证该水位之前的成交绝不缺失。
     */
    private void persistFullCheckpointTx(LedgerSnapshot snap, Set<Long> extraTouchedOrderIds) {
        List<LedgerWalEntry> coveredEntries = engine.readWalEntries().stream()
                .filter(e -> e.seq() <= snap.appliedWalSeq())
                .toList();
        List<RowTrade> coveredTrades = new ArrayList<>();
        for (LedgerWalEntry entry : coveredEntries) {
            for (int i = 0; i < entry.trades().size(); i++) {
                var ti = entry.trades().get(i);
                if (ti.buyerBot() && ti.sellerBot()) continue;
                ExecutionReport report = new ExecutionReport(ti.buyOrderId(), ti.sellOrderId(),
                        ti.buyAccountId(), ti.sellAccountId(), ti.buyerBot(), ti.sellerBot(),
                        ti.symbol(), ti.priceFixed(), ti.qty(), ti.sellOrderId());
                TradeSettlement st = new TradeSettlement(ti.buyOrderId(), ti.sellOrderId(),
                        ti.priceFixed(), ti.qty(), ti.buyerFee(), ti.sellerFee());
                coveredTrades.add(new RowTrade(report, st, entry.seq() + ":" + i));
            }
        }

        Set<Long> orderIdsToUpsert = new HashSet<>();
        if (extraTouchedOrderIds != null) orderIdsToUpsert.addAll(extraTouchedOrderIds);
        // 本次覆盖成交涉及的用户订单也刷新到 orders 表（若 tracker 已跟踪）
        for (LedgerWalEntry e : coveredEntries) {
            for (var ti : e.trades()) {
                if (!ti.buyerBot()) orderIdsToUpsert.add(ti.buyOrderId());
                if (!ti.sellerBot()) orderIdsToUpsert.add(ti.sellOrderId());
            }
        }

        txTemplate.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM account_balance");
            jdbc.update("DELETE FROM position");
            persistLedgerInTx(snap);

            jdbc.update("DELETE FROM reservation_snapshot");
            if (!snap.reservations().isEmpty()) {
                jdbc.batchUpdate("""
                        INSERT INTO reservation_snapshot(order_id, account_id, currency, symbol, side,
                            remaining_frozen_cash, remaining_frozen_qty, cum_filled_amount, cum_filled_qty, cum_fee_charged)
                        VALUES (?,?,?,?,?,?,?,?,?,?)
                        """, snap.reservations().stream().map(r -> new Object[]{
                        r.orderId(), r.accountId(), r.currency(), r.symbol(), r.side(),
                        r.remainingFrozenCash().toPlainString(), r.remainingFrozenQty(),
                        r.cumFilledAmount().toPlainString(), r.cumFilledQty(), r.cumFeeCharged().toPlainString()
                }).toList());
            }

            jdbc.update("DELETE FROM resting_snapshot");
            List<com.tickforge.matching.core.RestingOrderSnapshot> userResting = snap.restingOrders().stream()
                    .filter(r -> !r.bot()).toList();
            if (!userResting.isEmpty()) {
                jdbc.batchUpdate("""
                        INSERT INTO resting_snapshot(order_id, account_id, symbol, side, order_type, price_fixed,
                            original_qty, remaining_qty, status, is_bot)
                        VALUES (?,?,?,?,?,?,?,?,?,?)
                        """, userResting.stream().map(r -> new Object[]{
                        r.orderId(), r.accountId(), r.symbol(), r.side(), r.orderType(), r.priceFixed(),
                        r.originalQty(), r.remainingQty(), r.status(), 0
                }).toList());
            }

            insertTradesBatch(coveredTrades);

            // 对快照时已不在簿上的残留挂单状态修正（由订单跟踪器内存状态或成交单状态决定）
            List<OrderView> allTracked = new ArrayList<>();
            for (Long id : orderIdsToUpsert) {
                OrderView v = orderTracker.get(id);
                if (v != null) allTracked.add(v);
            }
            upsertOrdersBatch(allTracked);

            jdbc.update("INSERT INTO runtime_meta(meta_key, meta_value) VALUES ('last_wal_seq', ?) "
                    + "ON CONFLICT(meta_key) DO UPDATE SET meta_value=excluded.meta_value",
                    String.valueOf(snap.appliedWalSeq()));
        });

        // 事务提交成功后才原子截断已落盘检查点的 WAL
        engine.compactWalAfter(snap.appliedWalSeq());
    }

    private void persistLedgerInTx(LedgerSnapshot snap) {
        List<Object[]> balArgs = new ArrayList<>();
        for (AccountBalance b : snap.balances()) {
            balArgs.add(new Object[]{b.accountId(), b.currency(), b.available().toPlainString(), b.frozen().toPlainString()});
        }
        if (!balArgs.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO account_balance(account_id, currency, available, frozen) VALUES (?,?,?,?)", balArgs);
        }
        List<Object[]> posArgs = new ArrayList<>();
        for (Position p : snap.positions()) {
            posArgs.add(new Object[]{p.accountId(), p.symbol(), p.totalQty(), p.availableQty(), p.frozenQty(),
                    p.avgCost().toPlainString(), p.realizedPnl().toPlainString()});
        }
        if (!posArgs.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO position(account_id, symbol, total_qty, available_qty, frozen_qty, avg_cost, realized_pnl)
                    VALUES (?,?,?,?,?,?,?)
                    """, posArgs);
        }
    }

    public OrderSubmitResponse submitOrder(String accountId, String symbol, String side, String orderType,
                                           BigDecimal price, long qty) {
        String acc = accountId == null || accountId.isBlank() ? defaultAccountId : accountId;
        String sym = symbol.toUpperCase(java.util.Locale.ROOT);
        Side sideEnum = Side.valueOf(side.toUpperCase(java.util.Locale.ROOT));
        OrderType typeEnum = OrderType.valueOf(orderType.toUpperCase(java.util.Locale.ROOT));

        ensureInstrumentRegistered(sym);
        long prevClose = quoteHub.prevCloseFixed(sym);
        if (prevClose <= 0) {
            List<RealTimeBarAggregator.BarPoint> daily = barAggregator.getBars(sym, "1d", 2);
            if (!daily.isEmpty()) {
                prevClose = PriceScale.toFixed(daily.get(daily.size() - 1).close());
            }
        }
        long priceFixed;
        if (typeEnum == OrderType.MARKET) {
            priceFixed = 0L;
        } else {
            if (price == null || price.signum() <= 0) {
                throw new IllegalArgumentException("限价/IOC/FOK 委托必须提供大于 0 的价格");
            }
            priceFixed = PriceScale.toFixed(price);
        }
        try {
            CommandResult cr = engine.submitOrder(acc, sym, sideEnum, typeEnum, priceFixed, qty, prevClose, false)
                    .get(10, TimeUnit.SECONDS);
            MatchResult mr = cr.matchResult();
            long filled = 0L;
            BigDecimal amount = BigDecimal.ZERO;
            if (mr != null && mr.trades() != null) {
                for (ExecutionReport tr : mr.trades()) {
                    if (tr.buyOrderId() == mr.orderId() || tr.sellOrderId() == mr.orderId()) {
                        filled += tr.qty();
                        amount = amount.add(PriceScale.calcAmount(tr.priceFixed(), tr.qty()));
                    }
                }
            }
            BigDecimal avgFill = filled > 0
                    ? amount.divide(BigDecimal.valueOf(filled), PriceScale.SCALE, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO.setScale(PriceScale.SCALE, RoundingMode.HALF_UP);
            long oid = mr != null ? mr.orderId() : 0L;
            if (mr != null && mr.resting()) {
                quoteHub.onInternalBook(engine.getSnapshot(sym, 10));
            }
            return new OrderSubmitResponse(cr.success(), cr.rejectReason(), oid, sym, sideEnum.name(), typeEnum.name(),
                    mr != null ? mr.finalStatus().name() : (cr.cancelResult() != null ? "CANCELED" : "REJECTED"),
                    qty, filled, avgFill, mr != null ? mr.canceledQty() : 0L, mr != null && mr.resting());
        } catch (Exception e) {
            throw new IllegalStateException("Submit order failed: " + e.getMessage(), e);
        }
    }

    public CommandResult cancelOrder(String symbol, long orderId) {
        try {
            CommandResult cr = engine.cancelOrder(symbol.toUpperCase(java.util.Locale.ROOT), orderId)
                    .get(10, TimeUnit.SECONDS);
            if (cr.cancelResult() != null) {
                quoteHub.onInternalBook(engine.getSnapshot(symbol.toUpperCase(java.util.Locale.ROOT), 10));
            }
            return cr;
        } catch (Exception e) {
            throw new IllegalStateException("Cancel order failed: " + e.getMessage(), e);
        }
    }

    public Instrument ensureInstrumentRegistered(String symbol) {
        Instrument ins = catalog.get(symbol);
        if (ins == null) {
            ins = SymbolMapper.defaultInstrument(symbol, SymbolMapper.codeOf(symbol));
            catalog.register(ins, false, "HYBRID_L1");
            engine.registerInstrument(ins);
            upsertInstrumentRow(ins, false, "HYBRID_L1");
            Instrument target = ins;
            Thread t = new Thread(() -> {
                List<RealTimeBarAggregator.BarPoint> daily = klineHistoryService.fetchAndMergeHistory(target, "1d", 250);
                List<RealTimeBarAggregator.BarPoint> m5 = klineHistoryService.fetchAndMergeHistory(target, "5m", 100);
                persistBarsAsync(daily);
                persistBarsAsync(m5);
            }, "tickforge-on-demand-history");
            t.setDaemon(true);
            t.start();
        }
        return ins;
    }

    private void upsertInstrumentRow(Instrument ins, boolean inWatchlist, String liquidityMode) {
        jdbc.update("""
                INSERT INTO instrument(symbol, name, market, currency, lot_size, tick_scale, t_plus, liquidity_mode, in_watchlist, updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,datetime('now','localtime'))
                ON CONFLICT(symbol) DO UPDATE SET name=excluded.name, lot_size=excluded.lot_size, t_plus=excluded.t_plus,
                    liquidity_mode=excluded.liquidity_mode, in_watchlist=excluded.in_watchlist, updated_at=excluded.updated_at
                """, ins.symbol(), ins.name(), ins.market().name(), ins.currency(), ins.lotSize(), ins.tickScale(),
                ins.tPlus(), liquidityMode, inWatchlist ? 1 : 0);
    }

    public Instrument registerInstrumentWithName(Instrument base, String name) {
        Instrument renamed = new Instrument(base.symbol(), name, base.market(), base.currency(),
                base.lotSize(), base.tickScale(), base.tPlus());
        catalog.register(renamed, catalog.isInWatchlist(renamed.symbol()), catalog.liquidityMode(renamed.symbol()));
        engine.registerInstrument(renamed);
        upsertInstrumentRow(renamed, catalog.isInWatchlist(renamed.symbol()), catalog.liquidityMode(renamed.symbol()));
        return renamed;
    }

    public void updateWatchlist(String symbol, boolean inWatchlist) {
        String sym = symbol.toUpperCase(java.util.Locale.ROOT);
        ensureInstrumentRegistered(sym);
        catalog.setWatchlist(sym, inWatchlist);
        jdbc.update("UPDATE instrument SET in_watchlist=?, updated_at=datetime('now','localtime') WHERE symbol=?",
                inWatchlist ? 1 : 0, sym);
    }

    public AccountSummary accountSummary(String accountId) {
        String acc = accountId == null || accountId.isBlank() ? defaultAccountId : accountId;
        LedgerSnapshot snap = engine.getLedgerSnapshot();
        List<AccountBalance> bals = snap.balances().stream().filter(b -> b.accountId().equals(acc)).toList();
        BigDecimal totalEquity = BigDecimal.ZERO;
        BigDecimal totalAvailable = BigDecimal.ZERO;
        for (AccountBalance b : bals) {
            BigDecimal fx = fxRateService.toCnyRate(b.currency());
            totalEquity = totalEquity.add(b.available().add(b.frozen()).multiply(fx));
            totalAvailable = totalAvailable.add(b.available().multiply(fx));
        }
        List<PositionView> posViews = new ArrayList<>();
        for (Position p : snap.positions()) {
            if (!p.accountId().equals(acc) || p.totalQty() == 0L) {
                continue;
            }
            Instrument ins = catalog.get(p.symbol());
            String ccy = ins != null ? ins.currency() : "CNY";
            BigDecimal fx = fxRateService.toCnyRate(ccy);
            long lastFixed = quoteHub.lastPriceFixed(p.symbol());
            BigDecimal lastPrice = lastFixed > 0 ? PriceScale.toBigDecimal(lastFixed) : p.avgCost();
            BigDecimal mv = lastPrice.multiply(BigDecimal.valueOf(p.totalQty()));
            BigDecimal costBasis = p.avgCost().multiply(BigDecimal.valueOf(p.totalQty()));
            BigDecimal unrealized = mv.subtract(costBasis);
            totalEquity = totalEquity.add(mv.multiply(fx));
            posViews.add(new PositionView(p.symbol(), ins != null ? ins.name() : p.symbol(), p.totalQty(),
                    p.availableQty(), p.frozenQty(), p.avgCost(), lastPrice, mv, unrealized, p.realizedPnl(), ccy));
        }
        return new AccountSummary(acc, bals, posViews,
                totalEquity.setScale(2, RoundingMode.HALF_UP),
                totalAvailable.setScale(2, RoundingMode.HALF_UP), fxRateService.allRates());
    }

    public List<OrderView> listOrders(String symbol, String status, int limit) {
        return orderTracker.query(symbol, status, limit);
    }

    /**
     * 按订单 ID 精确定位所属标的：优先 O(1) 查内存跟踪器（挂单永不淘汰），未命中再按主键查 SQLite。
     */
    public String resolveOrderSymbol(long orderId) {
        OrderView tracked = orderTracker.get(orderId);
        if (tracked != null) return tracked.symbol();
        List<String> rows = jdbc.query("SELECT symbol FROM orders WHERE order_id=? LIMIT 1",
                (rs, rowNum) -> rs.getString(1), orderId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> listTradesFromDb(String symbol, int limit) {
        if (symbol != null && !symbol.isBlank()) {
            return jdbc.queryForList(
                    "SELECT * FROM trade_execution WHERE symbol=? ORDER BY trade_id DESC LIMIT ?",
                    symbol.toUpperCase(java.util.Locale.ROOT), limit);
        }
        return jdbc.queryForList("SELECT * FROM trade_execution ORDER BY trade_id DESC LIMIT ?", limit);
    }

    /**
     * T+1 开盘前自动解锁（仅交易日且北京时间 >= 09:00 执行一次，周末与法定节假日绝不解锁）。
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60_000L)
    public void checkDailySettlement() {
        if (!ready.get()) {
            return;
        }
        ZonedDateTime sh = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"));
        String today = sh.toLocalDate().toString();
        boolean morningBeforeClose = sh.toLocalTime().isAfter(java.time.LocalTime.of(9, 0))
                && sh.toLocalTime().isBefore(java.time.LocalTime.of(15, 0));
        for (Market market : List.of(Market.CN_A, Market.CN_ETF)) {
            boolean tradingDay = marketCalendar.isTradingDay(market, sh.toLocalDate());
            if (tradingDay && morningBeforeClose && !today.equals(lastT1SettleDate.get(market.name()))) {
                lastT1SettleDate.put(market.name(), today);
                engine.settleDayEnd(market)
                        .thenRun(this::flushNowForTest)
                        .exceptionally(ex -> {
                            log.error("T+1 auto settle failed for {}", market, ex);
                            return null;
                        });
            }
        }
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 3000L)
    public void periodicSnapshotFlush() {
        if (ready.get()) {
            flushNowForTest();
        }
    }

    public void settleDayEndNow(Market market) {
        engine.settleDayEnd(market).join();
        flushNowForTest().join();
    }

    public void enqueueBarPersistence(List<RealTimeBarAggregator.BarPoint> bars) {
        if (bars == null || bars.isEmpty()) {
            return;
        }
        List<RealTimeBarAggregator.BarPoint> copy = List.copyOf(bars);
        dbSideTasks.offer(() -> upsertBarsInDb(copy));
    }

    private void persistBarsAsync(List<RealTimeBarAggregator.BarPoint> bars) {
        enqueueBarPersistence(bars);
    }

    private void upsertBarsInDb(List<RealTimeBarAggregator.BarPoint> bars) {
        if (bars.isEmpty()) return;
        jdbc.batchUpdate("""
                INSERT INTO ohlcv_bar(symbol, interval, bar_time, open_price, high_price, low_price, close_price, volume, source)
                VALUES (?,?,?,?,?,?,?,?, 'HISTORY')
                ON CONFLICT(symbol, interval, bar_time) DO UPDATE SET
                    open_price=excluded.open_price, high_price=excluded.high_price, low_price=excluded.low_price,
                    close_price=excluded.close_price, volume=excluded.volume
                WHERE ohlcv_bar.source = 'HISTORY'
                """, bars.stream().map(b -> new Object[]{
                b.symbol(), b.interval(), b.barTime(), b.open().toPlainString(), b.high().toPlainString(),
                b.low().toPlainString(), b.close().toPlainString(), b.volume()
        }).toList());
    }

    public List<RealTimeBarAggregator.BarPoint> getBarsMerged(String symbol, String interval, int limit) {
        // 只从 DB 读真实历史（HISTORY），再叠加内存实时聚合的最新柱；实时合成柱永不落库污染历史
        String sql = "SELECT * FROM ohlcv_bar WHERE symbol=? AND interval=? AND source='HISTORY' "
                + "ORDER BY bar_time DESC LIMIT ?";
        Map<String, RealTimeBarAggregator.BarPoint> merged = new java.util.TreeMap<>();
        for (Map<String, Object> row : jdbc.queryForList(sql, symbol, interval, Math.max(limit, 200))) {
            String bt = String.valueOf(row.get("bar_time"));
            merged.put(bt, new RealTimeBarAggregator.BarPoint(symbol, interval, bt,
                    new BigDecimal(String.valueOf(row.get("open_price"))),
                    new BigDecimal(String.valueOf(row.get("high_price"))),
                    new BigDecimal(String.valueOf(row.get("low_price"))),
                    new BigDecimal(String.valueOf(row.get("close_price"))),
                    ((Number) row.get("volume")).longValue()));
        }
        for (RealTimeBarAggregator.BarPoint p : barAggregator.getBars(symbol, interval, limit)) {
            merged.put(p.barTime(), p);
        }
        List<RealTimeBarAggregator.BarPoint> list = new ArrayList<>(merged.values());
        if (list.size() > limit) {
            return list.subList(list.size() - limit, list.size());
        }
        return list;
    }

    private void preloadHistoricalBars() {
        List<Instrument> ordered = new ArrayList<>();
        for (String preferred : List.of("600519.SH", "300750.SZ", "00700.HK", "510300.SH", "AAPL.US")) {
            Instrument ins = catalog.get(preferred);
            if (ins != null) ordered.add(ins);
        }
        for (Instrument ins : catalog.all()) {
            if (!ordered.contains(ins)) ordered.add(ins);
        }

        for (Instrument ins : ordered) {
            if (!running) return;
            try {
                List<RealTimeBarAggregator.BarPoint> daily = klineHistoryService.fetchAndMergeHistory(ins, "1d", 500);
                enqueueBarPersistence(daily);
                List<RealTimeBarAggregator.BarPoint> m5 = klineHistoryService.fetchAndMergeHistory(ins, "5m", 240);
                enqueueBarPersistence(m5);
                List<RealTimeBarAggregator.BarPoint> m1 = klineHistoryService.fetchAndMergeHistory(ins, "1m", 240);
                enqueueBarPersistence(m1);
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("Preload history failed for {}: {}", ins.symbol(), e.getMessage());
            }
        }
    }

    public <T> T executeOnDbWriter(java.util.concurrent.Callable<T> task) {
        if (Thread.currentThread() == consumerThread) {
            try {
                return task.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        java.util.concurrent.FutureTask<T> ft = new java.util.concurrent.FutureTask<>(task);
        boolean offered = dbSideTasks.offer(ft::run);
        if (!offered) {
            throw new IllegalStateException("DB writer task queue is full");
        }
        try {
            return ft.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for DB writer", e);
        } catch (Exception e) {
            throw new IllegalStateException("DB writer task failed: " + e.getMessage(), e);
        }
    }

    public Map<String, Object> runtimeStats() {
        Map<String, Object> m = new HashMap<>();
        m.put("ready", ready.get());
        m.put("eventQueueSize", engineEvents.size());
        m.put("allowManualSettle", allowManualSettle);
        return m;
    }

    public CompletableFuture<Void> flushNowForTest() {
        CompletableFuture<Void> f = new CompletableFuture<>();
        dbSideTasks.offer(() -> {
            try {
                // 只刷账本/持仓/挂单/reservation 检查点与 WAL 截断，绝不把内存实时合成 K 线写入 ohlcv_bar
                persistFullCheckpointTx(engine.getLedgerSnapshot(), Set.of());
                f.complete(null);
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
        });
        return f;
    }

    /**
     * 测试专用：模拟进程异常断电——立即终止 DB 写线程且绝不执行最终刷盘（此时部分成交只在 WAL 里，未写进 SQLite）。
     */
    public void simulateCrashForTest() {
        running = false;
        ready.set(false);
        consumerThread.interrupt();
        try {
            consumerThread.join(3_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        historyLoaderThread.interrupt();
    }

    @PreDestroy
    public void stop() {
        if (!ready.getAndSet(false)) {
            running = false;
            return;
        }
        try {
            flushNowForTest().get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted during final shutdown flush");
        } catch (Exception e) {
            log.warn("Final flush before shutdown did not complete cleanly: {}", e.getMessage());
        }
        running = false;
        consumerThread.interrupt();
        try {
            consumerThread.join(5_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        historyLoaderThread.interrupt();
    }
}
