package com.tickforge.matching;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lmax.disruptor.BlockingWaitStrategy;
import com.lmax.disruptor.EventHandler;
import com.lmax.disruptor.dsl.Disruptor;
import com.lmax.disruptor.dsl.ProducerType;
import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.OrderStatus;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.Side;
import com.tickforge.market.feed.MarketTick;
import com.tickforge.market.feed.QuoteLevel;
import com.tickforge.market.rule.MarketRule;
import com.tickforge.market.rule.OrderCheckResult;
import com.tickforge.matching.core.BookSnapshot;
import com.tickforge.matching.core.ExecutionReport;
import com.tickforge.matching.core.MatchResult;
import com.tickforge.matching.core.OrderBook;
import com.tickforge.matching.core.OrderNode;
import com.tickforge.matching.core.RestingOrderSnapshot;
import com.tickforge.matching.event.CommandResult;
import com.tickforge.matching.event.CommandType;
import com.tickforge.matching.event.EngineEvent;
import com.tickforge.matching.event.EngineEventListener;
import com.tickforge.matching.event.LedgerWalEntry;
import com.tickforge.matching.event.LedgerWalWriter;
import com.tickforge.matching.event.MatchingCommandEvent;
import com.tickforge.matching.risk.PreTradeRiskChecker;
import com.tickforge.matching.settlement.AccountBalance;
import com.tickforge.matching.settlement.LedgerService;
import com.tickforge.matching.settlement.LedgerSnapshot;
import com.tickforge.matching.settlement.Position;
import com.tickforge.matching.settlement.TradeSettlement;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 撮合引擎总装配：Disruptor 单线程事件循环。
 * 持久化原则（Write-Ahead Log）：
 * 先执行确定性撮合与账本变更 -> 计算状态增量并 force 写入结果 WAL -> 发布外发事件 -> 最后完成下单 Future。
 * 因此客户端收到成功响应时，该笔变更必定已持久化在 WAL，可在崩溃后由检查点快照 + 增量重放精确恢复。
 */
@Service
public class MatchingEngineService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MatchingEngineService.class);
    private static final String BOT_ACCOUNT_ID = "MM_BOT";

    private record CommandOutcome(CommandResult result, EngineEvent eventToPublish) {
    }

    private final Map<Market, MarketRule> ruleMap = new ConcurrentHashMap<>();
    private final Map<String, Instrument> instruments = new ConcurrentHashMap<>();
    private final Map<String, OrderBook> books = new HashMap<>();
    private final Map<String, List<Long>> botOrderIdsBySymbol = new HashMap<>();
    private final List<EngineEventListener> eventListeners = new CopyOnWriteArrayList<>();

    private final PreTradeRiskChecker riskChecker;
    private final LedgerService ledgerService;
    private final ObjectMapper objectMapper;
    private final LedgerWalWriter walWriter;
    private final Object walLock = new Object();
    private final Disruptor<MatchingCommandEvent> disruptor;
    private final AtomicLong orderIdSeq = new AtomicLong(0L);
    private final AtomicLong botOrderIdSeq = new AtomicLong(0L);
    // 以下两个变量只在撮合单线程中读写
    private long walSeqCounter = 0L;
    private long appliedWalSeq = 0L;
    private final long commandTimeoutSeconds;

    @Autowired
    public MatchingEngineService(
            List<MarketRule> rules,
            PreTradeRiskChecker riskChecker,
            LedgerService ledgerService,
            ObjectMapper objectMapper,
            @Value("${tickforge.matching.journal-path:./data/matching-journal.jsonl}") String journalPath,
            @Value("${tickforge.matching.ring-buffer-size:16384}") int ringBufferSize
    ) throws IOException {
        this(rules, riskChecker, ledgerService, objectMapper, journalPath, ringBufferSize, 10L);
    }

    public MatchingEngineService(
            List<MarketRule> rules,
            PreTradeRiskChecker riskChecker,
            LedgerService ledgerService,
            ObjectMapper objectMapper,
            String journalPath,
            int ringBufferSize,
            long commandTimeoutSeconds
    ) throws IOException {
        for (MarketRule rule : rules) {
            ruleMap.put(rule.market(), rule);
        }
        this.riskChecker = riskChecker;
        this.ledgerService = ledgerService;
        this.objectMapper = objectMapper;
        this.commandTimeoutSeconds = commandTimeoutSeconds;

        // 结果 WAL 直接复用配置的日志路径（格式升级为确定性状态增量）
        this.walWriter = new LedgerWalWriter(Path.of(journalPath), objectMapper);

        ThreadFactory threadFactory = Thread.ofPlatform()
                .name("tickforge-matching-", 0)
                .daemon(false)
                .factory();

        this.disruptor = new Disruptor<>(
                MatchingCommandEvent::new,
                ringBufferSize,
                threadFactory,
                ProducerType.MULTI,
                new BlockingWaitStrategy()
        );

        EventHandler<MatchingCommandEvent> matchingHandler = (event, seq, endOfBatch) -> {
            CompletableFuture<CommandResult> future = event.future;
            CompletableFuture<BookSnapshot> snapshotFuture = event.snapshotFuture;
            CompletableFuture<LedgerSnapshot> ledgerFuture = event.ledgerFuture;
            CompletableFuture<List<EngineEvent>> replayEventsFuture = event.replayEventsFuture;
            event.future = null;
            event.snapshotFuture = null;
            event.ledgerFuture = null;
            event.replayEventsFuture = null;
            try {
                if (event.type == CommandType.QUERY_SNAPSHOT) {
                    OrderBook book = books.get(event.symbol);
                    int depth = (int) event.qty;
                    BookSnapshot snapshot = book == null
                            ? new BookSnapshot(event.symbol, List.of(), List.of(), 0L)
                            : book.snapshot(depth);
                    if (snapshotFuture != null) snapshotFuture.complete(snapshot);
                    if (future != null) future.complete(CommandResult.ok());
                    return;
                }
                if (event.type == CommandType.QUERY_LEDGER) {
                    if (ledgerFuture != null) ledgerFuture.complete(currentFullLedgerSnapshot());
                    if (future != null) future.complete(CommandResult.ok());
                    return;
                }
                if (event.type == CommandType.REPLAY_WAL_AFTER) {
                    List<EngineEvent> events = applyWalEntriesAfter(event.baseWalSeq);
                    if (replayEventsFuture != null) replayEventsFuture.complete(events);
                    if (future != null) future.complete(CommandResult.ok());
                    return;
                }

                // MM_QUOTE_SYNC 也纳入增量捕获：纯铺撤无成交时 entry.isEmpty() 自动跳过写盘，只有成交了用户单才落 WAL
                boolean trackWal = isStateChanging(event.type);
                List<AccountBalance> beforeBalances = trackWal ? ledgerService.getAllBalances() : List.of();
                List<Position> beforePositions = trackWal ? ledgerService.getAllPositions() : List.of();
                if (trackWal) ledgerService.drainDirtyReservations();
                long myWalSeq = trackWal ? ++walSeqCounter : 0L;
                CommandOutcome outcome = handleCommand(event, seq);
                if (trackWal) {
                    LedgerWalEntry entry = buildWalEntry(event, outcome, myWalSeq, beforeBalances, beforePositions);
                    if (!entry.isEmpty()) {
                        synchronized (walLock) {
                            walWriter.appendAndFlush(entry);
                        }
                        appliedWalSeq = entry.seq();
                        if (outcome.eventToPublish() != null) {
                            publishEventSafe(outcome.eventToPublish().withWalSeq(entry.seq()));
                        }
                    } else if (outcome.eventToPublish() != null) {
                        publishEventSafe(outcome.eventToPublish().withWalSeq(0L));
                    }
                } else if (outcome.eventToPublish() != null) {
                    publishEventSafe(outcome.eventToPublish());
                }
                if (future != null) {
                    future.complete(outcome.result());
                }
            } catch (Throwable ex) {
                log.error("Matching command failed: type={} symbol={} orderId={}", event.type, event.symbol, event.orderId, ex);
                if (snapshotFuture != null) snapshotFuture.completeExceptionally(ex);
                if (ledgerFuture != null) ledgerFuture.completeExceptionally(ex);
                if (replayEventsFuture != null) replayEventsFuture.completeExceptionally(ex);
                if (future != null) {
                    future.completeExceptionally(ex);
                }
                // 绝不向上抛出导致 Disruptor 停止消费（否则后续所有下单都会超时卡死）
            }
        };

        this.disruptor.handleEventsWith(matchingHandler);
        this.disruptor.start();
    }

    private boolean isStateChanging(CommandType type) {
        return type == CommandType.SUBMIT_ORDER || type == CommandType.CANCEL_ORDER
                || type == CommandType.DAY_END_SETTLE || type == CommandType.MM_QUOTE_SYNC;
    }

    public void registerInstrument(Instrument instrument) {
        instruments.put(instrument.symbol(), instrument);
    }

    public Map<String, Instrument> registeredInstruments() {
        return Map.copyOf(instruments);
    }

    public void addEventListener(EngineEventListener listener) {
        eventListeners.add(listener);
    }

    public void removeEventListener(EngineEventListener listener) {
        eventListeners.remove(listener);
    }

    public CompletableFuture<CommandResult> submitOrder(
            String accountId,
            String symbol,
            Side side,
            OrderType orderType,
            long priceFixed,
            long qty,
            long prevCloseFixed,
            boolean bot
    ) {
        long orderId = orderIdSeq.incrementAndGet();
        return submitWithId(orderId, accountId, symbol, side, orderType, priceFixed, qty, prevCloseFixed, bot, false);
    }

    private CompletableFuture<CommandResult> submitWithId(
            long orderId,
            String accountId,
            String symbol,
            Side side,
            OrderType orderType,
            long priceFixed,
            long qty,
            long prevCloseFixed,
            boolean bot,
            boolean skipJournal
    ) {
        CompletableFuture<CommandResult> future = new CompletableFuture<>();
        disruptor.publishEvent((event, seq) -> {
            event.clear();
            event.type = CommandType.SUBMIT_ORDER;
            event.orderId = orderId;
            event.accountId = accountId;
            event.symbol = symbol;
            event.side = side;
            event.orderType = orderType;
            event.priceFixed = priceFixed;
            event.prevCloseFixed = prevCloseFixed;
            event.qty = qty;
            event.bot = bot;
            event.timestampMs = System.currentTimeMillis();
            event.skipJournal = skipJournal;
            event.future = future;
        });
        return future;
    }

    public CompletableFuture<CommandResult> cancelOrder(String symbol, long orderId) {
        CompletableFuture<CommandResult> future = new CompletableFuture<>();
        disruptor.publishEvent((event, seq) -> {
            event.clear();
            event.type = CommandType.CANCEL_ORDER;
            event.symbol = symbol;
            event.orderId = orderId;
            event.timestampMs = System.currentTimeMillis();
            event.future = future;
        });
        return future;
    }

    public CompletableFuture<CommandResult> settleDayEnd(Market market) {
        CompletableFuture<CommandResult> future = new CompletableFuture<>();
        disruptor.publishEvent((event, seq) -> {
            event.clear();
            event.type = CommandType.DAY_END_SETTLE;
            event.market = market;
            event.timestampMs = System.currentTimeMillis();
            event.future = future;
        });
        return future;
    }

    public boolean trySyncMarketMaker(MarketTick tick, int depthLevels) {
        return disruptor.getRingBuffer().tryPublishEvent((event, seq) -> {
            event.clear();
            event.type = CommandType.MM_QUOTE_SYNC;
            event.symbol = tick.symbol();
            event.externalTick = tick;
            event.mmDepthLevels = depthLevels;
            event.timestampMs = System.currentTimeMillis();
            event.skipJournal = true; // MM 铺撤本身不入 WAL；若成交了用户单，则在该分支内显式写 WAL
        });
    }

    public LedgerSnapshot getLedgerSnapshot() {
        CompletableFuture<LedgerSnapshot> future = new CompletableFuture<>();
        disruptor.publishEvent((event, seq) -> {
            event.clear();
            event.type = CommandType.QUERY_LEDGER;
            event.skipJournal = true;
            event.ledgerFuture = future;
        });
        try {
            return future.get(commandTimeoutSeconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to query ledger snapshot", e);
        }
    }

    public List<LedgerWalEntry> readWalEntries() {
        synchronized (walLock) {
            try {
                return walWriter.readAll();
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read WAL", e);
            }
        }
    }

    /**
     * 原子压缩 WAL：仅保留 seq > checkpointSeq 的尾部记录。
     */
    public void compactWalAfter(long checkpointSeq) {
        synchronized (walLock) {
            try {
                walWriter.compactAfter(checkpointSeq);
            } catch (IOException e) {
                log.error("Failed to compact WAL after seq {}", checkpointSeq, e);
            }
        }
    }

    public void ensureMinOrderId(long minOrderId) {
        orderIdSeq.updateAndGet(cur -> Math.max(cur, minOrderId));
    }

    /**
     * 用 SQLite 检查点快照恢复基线状态（全量替换内存账本、预约与订单簿挂单）。
     */
    public void recoverFromBaseline(LedgerSnapshot snapshot) {
        CompletableFuture<CommandResult> future = new CompletableFuture<>();
        disruptor.publishEvent((event, seq) -> {
            event.clear();
            event.type = CommandType.RECOVER_BASELINE;
            event.snapshot = snapshot;
            event.skipJournal = true;
            event.future = future;
        });
        future.join();
    }

    /**
     * 从磁盘 WAL 重放 seq > afterSeq 的全部增量到当前账本与订单簿，并返回还原出的外发事件供补写 orders/trade_execution。
     */
    public List<EngineEvent> replayWalAfter(long afterSeq) {
        CompletableFuture<List<EngineEvent>> future = new CompletableFuture<>();
        disruptor.publishEvent((event, seq) -> {
            event.clear();
            event.type = CommandType.REPLAY_WAL_AFTER;
            event.baseWalSeq = afterSeq;
            event.skipJournal = true;
            event.replayEventsFuture = future;
        });
        try {
            return future.get(60, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to replay WAL after seq " + afterSeq, e);
        }
    }

    /**
     * 兼容单测：重放当前 WAL 中的全部状态增量，返回重放条数。
     */
    public int replayJournal() throws IOException {
        List<EngineEvent> events = replayWalAfter(0L);
        for (EngineEvent e : events) {
            publishEventSafe(e);
        }
        return events.size();
    }

    public BookSnapshot getSnapshot(String symbol, int depth) {
        CompletableFuture<BookSnapshot> snapshotFuture = new CompletableFuture<>();
        disruptor.publishEvent((event, seq) -> {
            event.clear();
            event.type = CommandType.QUERY_SNAPSHOT;
            event.skipJournal = true;
            event.symbol = symbol;
            event.qty = depth;
            event.snapshotFuture = snapshotFuture;
        });
        try {
            return snapshotFuture.get(commandTimeoutSeconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to query order book snapshot for " + symbol, e);
        }
    }

    private LedgerWalEntry buildWalEntry(
            MatchingCommandEvent event,
            CommandOutcome outcome,
            long seq,
            List<AccountBalance> beforeBalances,
            List<Position> beforePositions
    ) {
        // 计算账本余额差额
        Map<String, AccountBalance> beforeBalMap = new HashMap<>();
        for (AccountBalance b : beforeBalances) beforeBalMap.put(b.accountId() + "|" + b.currency(), b);
        List<LedgerWalEntry.BalanceDelta> balDeltas = new ArrayList<>();
        for (AccountBalance b : ledgerService.getAllBalances()) {
            AccountBalance old = beforeBalMap.remove(b.accountId() + "|" + b.currency());
            BigDecimal availDelta = old == null ? b.available() : b.available().subtract(old.available());
            BigDecimal frozenDelta = old == null ? b.frozen() : b.frozen().subtract(old.frozen());
            if (availDelta.signum() != 0 || frozenDelta.signum() != 0) {
                balDeltas.add(new LedgerWalEntry.BalanceDelta(b.accountId(), b.currency(), availDelta, frozenDelta));
            }
        }

        // 计算持仓差额（avgCostAfter 记录变动后的成本均价绝对值）
        Map<String, Position> beforePosMap = new HashMap<>();
        for (Position p : beforePositions) beforePosMap.put(p.accountId() + "|" + p.symbol(), p);
        List<LedgerWalEntry.PositionDelta> posDeltas = new ArrayList<>();
        for (Position p : ledgerService.getAllPositions()) {
            Position old = beforePosMap.remove(p.accountId() + "|" + p.symbol());
            long tq = old == null ? p.totalQty() : p.totalQty() - old.totalQty();
            long aq = old == null ? p.availableQty() : p.availableQty() - old.availableQty();
            long fq = old == null ? p.frozenQty() : p.frozenQty() - old.frozenQty();
            BigDecimal costAfter = p.avgCost();
            boolean costChanged = old == null ? p.totalQty() != 0 : (tq != 0 || p.avgCost().compareTo(old.avgCost()) != 0);
            BigDecimal rDelta = old == null ? p.realizedPnl() : p.realizedPnl().subtract(old.realizedPnl());
            if (tq != 0 || aq != 0 || fq != 0 || rDelta.signum() != 0 || (costChanged && p.totalQty() > 0)) {
                posDeltas.add(new LedgerWalEntry.PositionDelta(
                        p.accountId(), p.symbol(), tq, aq, fq, costAfter, rDelta));
            }
        }

        // 预约表变更
        Set<Long> dirty = ledgerService.drainDirtyReservations();
        List<LedgerWalEntry.ReservationState> resUpserts = new ArrayList<>();
        List<Long> resDeletes = new ArrayList<>();
        for (Long id : dirty) {
            var snap = ledgerService.exportReservation(id);
            if (snap != null) resUpserts.add(snap);
            else resDeletes.add(id);
        }

        // 订单簿挂单变化（收集本次命令涉及的全部 orderId 的最终簿内状态）
        Set<Long> affectedOrderIds = new HashSet<>();
        if (event.orderId != 0L) affectedOrderIds.add(event.orderId);
        List<ExecutionReport> trades = outcome.eventToPublish() != null ? outcome.eventToPublish().trades() : List.of();
        List<TradeSettlement> settlements = outcome.eventToPublish() != null ? outcome.eventToPublish().settlements() : List.of();
        List<LedgerWalEntry.TradeItem> tradeItems = new ArrayList<>();
        for (int i = 0; i < trades.size(); i++) {
            ExecutionReport tr = trades.get(i);
            affectedOrderIds.add(tr.buyOrderId());
            affectedOrderIds.add(tr.sellOrderId());
            TradeSettlement st = i < settlements.size() ? settlements.get(i) : null;
            tradeItems.add(new LedgerWalEntry.TradeItem(
                    tr.buyOrderId(), tr.sellOrderId(), tr.buyAccountId(), tr.sellAccountId(),
                    tr.buyerBot(), tr.sellerBot(), tr.symbol(), tr.priceFixed(), tr.qty(),
                    st != null ? st.buyerFeeDelta() : BigDecimal.ZERO,
                    st != null ? st.sellerFeeDelta() : BigDecimal.ZERO));
        }
        List<LedgerWalEntry.RestingOrderState> restingUpserts = new ArrayList<>();
        List<Long> restingRemovals = new ArrayList<>();
        if (event.type == CommandType.SUBMIT_ORDER || event.type == CommandType.CANCEL_ORDER
                || event.type == CommandType.MM_QUOTE_SYNC) {
            Map<Long, OrderNode> currentNodes = new HashMap<>();
            if (event.symbol != null && books.containsKey(event.symbol)) {
                for (OrderNode n : books.get(event.symbol).allRestingOrders()) currentNodes.put(n.orderId, n);
            }
            // MM_SYNC 可能撮合多个标的以外的用户挂单（同一 symbol 内），上面按 event.symbol 收集足够
            for (Long oid : affectedOrderIds) {
                OrderNode n = currentNodes.get(oid);
                if (n != null) {
                    restingUpserts.add(new LedgerWalEntry.RestingOrderState(
                            n.orderId, n.accountId, n.symbol, n.side.name(), n.orderType.name(),
                            n.priceFixed, n.originalQty, n.remainingQty, n.status.name(), n.bot));
                } else if (oid != 0L) {
                    restingRemovals.add(oid);
                }
            }
        }

        CommandResult result = outcome.result();
        String status = result.matchResult() != null && result.matchResult().finalStatus() != null
                ? result.matchResult().finalStatus().name()
                : (result.cancelResult() != null ? "CANCELED" : null);
        return new LedgerWalEntry(
                seq, System.currentTimeMillis(),
                event.type.name(), event.orderId, event.accountId, event.symbol,
                event.side != null ? event.side.name() : null,
                event.orderType != null ? event.orderType.name() : null,
                event.priceFixed, event.qty, status, result.rejectReason(),
                result.matchResult() != null && result.matchResult().resting(),
                result.cancelResult() != null ? result.cancelResult().canceledQty()
                        : (result.matchResult() != null ? result.matchResult().canceledQty() : 0L),
                tradeItems, balDeltas, posDeltas, resUpserts, resDeletes, restingUpserts, restingRemovals
        );
    }

    private CommandOutcome handleCommand(MatchingCommandEvent event, long seq) {
        if (event.type == null) {
            return new CommandOutcome(CommandResult.ok(), null);
        }
        return switch (event.type) {
            case SUBMIT_ORDER -> handleSubmit(event, seq);
            case CANCEL_ORDER -> handleCancel(event);
            case DAY_END_SETTLE -> {
                ledgerService.settleDayEnd(event.market, instruments.values());
                yield new CommandOutcome(CommandResult.ok(), null);
            }
            case QUERY_SNAPSHOT, QUERY_LEDGER, REPLAY_WAL_AFTER -> new CommandOutcome(CommandResult.ok(), null);
            case MM_QUOTE_SYNC -> handleMarketMakerSync(event, seq);
            case RECOVER_BASELINE -> {
                applyBaselineSnapshot(event.snapshot);
                yield new CommandOutcome(CommandResult.ok(), null);
            }
        };
    }

    private LedgerSnapshot currentFullLedgerSnapshot() {
        List<RestingOrderSnapshot> resting = new ArrayList<>();
        for (OrderBook b : books.values()) {
            for (OrderNode n : b.allRestingOrders()) {
                resting.add(new RestingOrderSnapshot(n.orderId, n.accountId, n.symbol, n.side.name(),
                        n.orderType.name(), n.priceFixed, n.originalQty, n.remainingQty, n.status.name(), n.bot));
            }
        }
        Map<String, Long> lastTrades = new HashMap<>();
        for (Map.Entry<String, OrderBook> e : books.entrySet()) {
            lastTrades.put(e.getKey(), e.getValue().snapshot(1).lastTradePriceFixed());
        }
        return new LedgerSnapshot(ledgerService.getAllBalances(), ledgerService.getAllPositions(),
                System.currentTimeMillis(), appliedWalSeq, ledgerService.exportAllReservations(), resting, lastTrades);
    }

    private void applyBaselineSnapshot(LedgerSnapshot snapshot) {
        if (snapshot == null) return;
        books.clear();
        botOrderIdsBySymbol.clear();
        ledgerService.seedFullState(snapshot.balances(), snapshot.positions(), snapshot.reservations());
        for (RestingOrderSnapshot r : snapshot.restingOrders()) {
            OrderBook book = books.computeIfAbsent(r.symbol(), OrderBook::new);
            OrderNode node = new OrderNode(r.orderId(), r.accountId(), r.symbol(), Side.valueOf(r.side()),
                    OrderType.valueOf(r.orderType()), r.priceFixed(), r.originalQty(), r.bot(), r.orderId());
            node.remainingQty = r.remainingQty();
            node.status = OrderStatus.valueOf(r.status());
            book.applyRestoredOrder(node);
        }
        if (snapshot.lastTradePriceBySymbol() != null) {
            for (Map.Entry<String, Long> e : snapshot.lastTradePriceBySymbol().entrySet()) {
                books.computeIfAbsent(e.getKey(), OrderBook::new).restoreLastTradePrice(e.getValue());
            }
        }
        appliedWalSeq = snapshot.appliedWalSeq();
        walSeqCounter = Math.max(walSeqCounter, snapshot.appliedWalSeq());
    }

    private List<EngineEvent> applyWalEntriesAfter(long afterSeq) throws IOException {
        List<LedgerWalEntry> entries;
        synchronized (walLock) {
            entries = walWriter.readAll();
        }
        TreeMap<Long, LedgerWalEntry> ordered = new TreeMap<>();
        for (LedgerWalEntry e : entries) {
            if (e.seq() > afterSeq) ordered.put(e.seq(), e);
        }
        List<EngineEvent> events = new ArrayList<>();
        for (LedgerWalEntry entry : ordered.values()) {
            ledgerService.applyWalDeltas(entry.balanceDeltas(), entry.positionDeltas());
            for (var s : entry.reservationUpserts()) ledgerService.upsertReservation(s);
            for (Long id : entry.reservationDeletes()) ledgerService.removeReservation(id);

            // 恢复订单簿挂单变化
            for (var r : entry.restingUpserts()) {
                OrderBook book = books.computeIfAbsent(r.symbol(), OrderBook::new);
                OrderNode node = new OrderNode(r.orderId(), r.accountId(), r.symbol(), Side.valueOf(r.side()),
                        OrderType.valueOf(r.orderType()), r.priceFixed(), r.originalQty(), r.bot(), r.orderId());
                node.remainingQty = r.remainingQty();
                node.status = OrderStatus.valueOf(r.status());
                book.applyRestoredOrder(node);
            }
            for (Long oid : entry.restingRemovals()) {
                for (OrderBook b : books.values()) {
                    if (b.containsOrder(oid)) b.cancelOrder(oid);
                }
            }
            if (!entry.trades().isEmpty()) {
                for (var t : entry.trades()) {
                    OrderBook b = books.computeIfAbsent(t.symbol(), OrderBook::new);
                    b.restoreLastTradePrice(t.priceFixed());
                }
            }

            appliedWalSeq = Math.max(appliedWalSeq, entry.seq());
            walSeqCounter = Math.max(walSeqCounter, entry.seq());
            if (entry.orderId() > 0L) {
                orderIdSeq.updateAndGet(cur -> Math.max(cur, entry.orderId()));
            }
            for (var r : entry.restingUpserts()) {
                if (!r.bot() && r.orderId() > 0L) {
                    orderIdSeq.updateAndGet(cur -> Math.max(cur, r.orderId()));
                }
            }

            // 还原外发事件供订单状态跟踪与落库（execKey 幂等）
            List<ExecutionReport> reports = new ArrayList<>();
            List<TradeSettlement> settlements = new ArrayList<>();
            for (var t : entry.trades()) {
                reports.add(new ExecutionReport(t.buyOrderId(), t.sellOrderId(), t.buyAccountId(), t.sellAccountId(),
                        t.buyerBot(), t.sellerBot(), t.symbol(), t.priceFixed(), t.qty(), t.sellOrderId()));
                settlements.add(new TradeSettlement(t.buyOrderId(), t.sellOrderId(), t.priceFixed(), t.qty(),
                        t.buyerFee(), t.sellerFee()));
            }
            String kind = switch (entry.commandKind()) {
                case "SUBMIT_ORDER" -> "ORDER_SUBMIT";
                case "CANCEL_ORDER" -> "ORDER_CANCEL";
                case "MM_QUOTE_SYNC" -> "MM_SYNC";
                default -> "WAL_REPLAY";
            };
            OrderBook.CancelResult cr = null;
            if ("ORDER_CANCEL".equals(kind)) {
                cr = new OrderBook.CancelResult(entry.orderId(), entry.accountId(), entry.symbol(),
                        entry.side() != null ? Side.valueOf(entry.side()) : Side.BUY, entry.priceFixed(),
                        entry.canceledQty(), false);
            }
            EngineEvent ee = new EngineEvent(kind, entry.timestampMs(), entry.symbol(), entry.orderId(), entry.accountId(),
                    entry.side() != null ? Side.valueOf(entry.side()) : null,
                    entry.orderType() != null ? OrderType.valueOf(entry.orderType()) : null,
                    entry.priceFixed(), entry.qty(),
                    entry.orderStatus() != null ? OrderStatus.valueOf(entry.orderStatus()) : null,
                    entry.rejectReason(), entry.resting(), entry.canceledQty(),
                    reports, settlements, cr, null, entry.seq());
            events.add(ee);
        }
        return events;
    }

    private CommandOutcome handleSubmit(MatchingCommandEvent event, long seq) {
        Instrument instrument = instruments.get(event.symbol);
        if (instrument == null) {
            MatchResult rejected = MatchResult.rejected(event.orderId, "UNKNOWN_SYMBOL");
            return new CommandOutcome(CommandResult.fromMatch(rejected),
                    buildOrderEvent(event, rejected, List.of(), List.of(), null));
        }
        MarketRule rule = ruleMap.get(instrument.market());
        if (rule == null) {
            MatchResult rejected = MatchResult.rejected(event.orderId, "NO_MARKET_RULE");
            return new CommandOutcome(CommandResult.fromMatch(rejected),
                    buildOrderEvent(event, rejected, List.of(), List.of(), null));
        }
        OrderCheckResult check = riskChecker.checkAndFreeze(
                event.orderId, event.accountId, instrument, rule, event.side, event.orderType,
                event.priceFixed, event.prevCloseFixed, event.qty, event.bot
        );
        if (!check.allowed()) {
            MatchResult rejected = MatchResult.rejected(event.orderId, check.reason());
            return new CommandOutcome(CommandResult.fromMatch(rejected),
                    buildOrderEvent(event, rejected, List.of(), List.of(), null));
        }

        OrderBook book = books.computeIfAbsent(event.symbol, OrderBook::new);
        OrderNode node = new OrderNode(
                event.orderId, event.accountId, event.symbol, event.side, event.orderType,
                event.priceFixed, event.qty, event.bot, seq
        );
        MatchResult result = book.processOrder(node);
        List<TradeSettlement> settlements = ledgerService.applyMatchResult(
                result, rule, instrument, event.orderId, event.bot);
        if (result.finalStatus() == OrderStatus.REJECTED && !event.bot) {
            ledgerService.releaseReservation(event.orderId);
        }
        return new CommandOutcome(CommandResult.fromMatch(result),
                buildOrderEvent(event, result, result.trades(), settlements, book.snapshot(10)));
    }

    private CommandOutcome handleCancel(MatchingCommandEvent event) {
        OrderBook book = books.get(event.symbol);
        if (book == null) {
            return new CommandOutcome(CommandResult.rejected("ORDER_NOT_FOUND"), null);
        }
        OrderBook.CancelResult cancelResult = book.cancelOrder(event.orderId);
        if (cancelResult != null) {
            ledgerService.releaseOnCancel(cancelResult);
            EngineEvent ee = new EngineEvent(
                    "ORDER_CANCEL", System.currentTimeMillis(), event.symbol, event.orderId, cancelResult.accountId(),
                    cancelResult.side(), null, cancelResult.priceFixed(), cancelResult.canceledQty(),
                    OrderStatus.CANCELED, null, false, cancelResult.canceledQty(),
                    List.of(), List.of(), cancelResult, book.snapshot(10));
            return new CommandOutcome(CommandResult.fromCancel(cancelResult), ee);
        }
        return new CommandOutcome(CommandResult.fromCancel(null), null);
    }

    private CommandOutcome handleMarketMakerSync(MatchingCommandEvent event, long seq) {
        MarketTick tick = event.externalTick;
        Instrument ins = instruments.get(event.symbol);
        MarketRule rule = ins != null ? ruleMap.get(ins.market()) : null;
        if (tick == null || ins == null || rule == null) {
            return new CommandOutcome(CommandResult.rejected("MM_UNKNOWN_SYMBOL"), null);
        }
        OrderBook book = books.computeIfAbsent(event.symbol, OrderBook::new);
        // 撤掉簿内全部现存做市单（含可能残留的异常节点），不依赖仅内存的索引
        for (OrderNode existing : book.allRestingOrders()) {
            if (existing.bot) {
                book.cancelOrder(existing.orderId);
            }
        }
        List<Long> newBotIds = new ArrayList<>();
        botOrderIdsBySymbol.put(event.symbol, newBotIds);

        long tickSize = rule.tickSizeFixed(tick.lastPriceFixed());
        List<QuoteLevel> bidLevels = buildBotLadder(tick.bids(), true, tick.lastPriceFixed(), tickSize, ins.lotSize(), event.mmDepthLevels);
        List<QuoteLevel> askLevels = buildBotLadder(tick.asks(), false, tick.lastPriceFixed(), tickSize, ins.lotSize(), event.mmDepthLevels);

        List<ExecutionReport> trades = new ArrayList<>();
        List<TradeSettlement> settlements = new ArrayList<>();

        long maxBid = bidLevels.isEmpty() ? 0L : bidLevels.getFirst().priceFixed();
        List<QuoteLevel> sortedRawAsks = new ArrayList<>(askLevels);
        sortedRawAsks.sort(java.util.Comparator.comparingLong(QuoteLevel::priceFixed));
        List<QuoteLevel> safeAsks = new ArrayList<>(sortedRawAsks.size());
        long minAllowedPrice = maxBid + tickSize;
        for (QuoteLevel a : sortedRawAsks) {
            long price = Math.max(a.priceFixed(), minAllowedPrice);
            price = alignToTick(price, tickSize);
            safeAsks.add(new QuoteLevel(price, a.quantity()));
            minAllowedPrice = price + tickSize;
        }

        long prevClose = tick.prevCloseFixed() > 0 ? tick.prevCloseFixed() : tick.lastPriceFixed();
        for (QuoteLevel q : safeAsks) {
            placeBotOrder(book, ins, Side.SELL, q.priceFixed(), q.quantity(), prevClose, seq, newBotIds, trades, settlements);
        }
        for (QuoteLevel q : bidLevels) {
            long p = alignToTick(q.priceFixed(), tickSize);
            placeBotOrder(book, ins, Side.BUY, p, q.quantity(), prevClose, seq, newBotIds, trades, settlements);
        }

        BookSnapshot snapshot = book.snapshot(10);
        EngineEvent ee = new EngineEvent(
                "MM_SYNC", System.currentTimeMillis(), event.symbol, 0L, BOT_ACCOUNT_ID, null, null,
                tick.lastPriceFixed(), 0L, null, null, false, 0L, trades, settlements, null, snapshot);
        return new CommandOutcome(CommandResult.ok(), ee);
    }

    private long alignToTick(long price, long tick) {
        if (tick <= 0L) return price;
        long aligned = Math.round((double) price / tick) * tick;
        return aligned > 0 ? aligned : tick;
    }

    private List<QuoteLevel> buildBotLadder(List<QuoteLevel> external, boolean isBid, long lastFixed, long tickSize,
                                            long lotSize, int depth) {
        int levels = Math.max(1, depth);
        List<QuoteLevel> out = new ArrayList<>(levels);
        if (external != null && !external.isEmpty()) {
            long lotAlign = Math.max(1L, lotSize);
            for (int i = 0; i < Math.min(levels, external.size()); i++) {
                QuoteLevel q = external.get(i);
                if (q.priceFixed() <= 0) {
                    continue;
                }
                long qty = Math.max(lotAlign, (q.quantity() / lotAlign) * lotAlign);
                qty = Math.min(qty, lotAlign * 20_000L);
                out.add(new QuoteLevel(alignToTick(q.priceFixed(), tickSize), qty));
            }
            while (!out.isEmpty() && out.size() < levels) {
                QuoteLevel last = out.get(out.size() - 1);
                long nextPrice = isBid ? last.priceFixed() - tickSize : last.priceFixed() + tickSize;
                if (nextPrice <= 0) {
                    break;
                }
                out.add(new QuoteLevel(nextPrice, Math.max(lotAlign, last.quantity())));
            }
        }
        if (out.isEmpty()) {
            for (int i = 1; i <= levels; i++) {
                long price = isBid ? lastFixed - tickSize * i : lastFixed + tickSize * i;
                if (price <= 0) {
                    break;
                }
                out.add(new QuoteLevel(price, lotSize * (100L + i * 50L)));
            }
        }
        return out;
    }

    private void placeBotOrder(OrderBook book, Instrument ins, Side side, long priceFixed, long qty, long prevClose,
                               long seq, List<Long> botIds, List<ExecutionReport> trades, List<TradeSettlement> settlements) {
        MarketRule rule = ruleMap.get(ins.market());
        // 做市单同样遵守最小报价与价格笼子约束（不校验资金）
        OrderCheckResult check = rule.validateOrder(ins, side, OrderType.LIMIT, priceFixed, qty, prevClose);
        if (!check.allowed()) {
            return;
        }
        long orderId = botOrderIdSeq.decrementAndGet();
        OrderNode botNode = new OrderNode(orderId, BOT_ACCOUNT_ID, ins.symbol(), side, OrderType.LIMIT,
                priceFixed, qty, true, seq);
        MatchResult mr = book.processOrder(botNode);
        if (mr.resting()) {
            botIds.add(orderId);
        }
        trades.addAll(mr.trades());
        List<TradeSettlement> st = ledgerService.applyMatchResult(mr, rule, ins, orderId, true);
        settlements.addAll(st);
    }

    private EngineEvent buildOrderEvent(MatchingCommandEvent event, MatchResult result,
                                        List<ExecutionReport> trades, List<TradeSettlement> settlements,
                                        BookSnapshot snapshot) {
        return new EngineEvent(
                "ORDER_SUBMIT", System.currentTimeMillis(), event.symbol, event.orderId, event.accountId,
                event.side, event.orderType, event.priceFixed, event.qty, result.finalStatus(), result.rejectReason(),
                result.resting(), result.canceledQty(), trades, settlements, null, snapshot);
    }

    private void publishEventSafe(EngineEvent event) {
        if (event == null) return;
        for (EngineEventListener listener : eventListeners) {
            try {
                listener.onEngineEvent(event);
            } catch (Throwable t) {
                log.warn("Engine event listener error: {}", t.toString());
            }
        }
    }

    @PreDestroy
    @Override
    public void close() throws IOException {
        try {
            disruptor.shutdown(30, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            disruptor.halt();
        } finally {
            synchronized (walLock) {
                walWriter.close();
            }
        }
    }
}
