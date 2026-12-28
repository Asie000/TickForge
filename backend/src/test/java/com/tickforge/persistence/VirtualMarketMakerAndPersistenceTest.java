package com.tickforge.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tickforge.config.SqliteConfig;
import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.PriceScale;
import com.tickforge.market.FxRateService;
import com.tickforge.market.InstrumentCatalog;
import com.tickforge.market.QuoteHub;
import com.tickforge.market.bar.KlineHistoryService;
import com.tickforge.market.bar.RealTimeBarAggregator;
import com.tickforge.market.bot.VirtualMarketMaker;
import com.tickforge.market.calendar.MarketCalendar;
import com.tickforge.market.feed.EastMoneyQuoteAdapter;
import com.tickforge.market.feed.MarketGateway;
import com.tickforge.market.feed.MockMarketFeed;
import com.tickforge.market.feed.SinaQuoteAdapter;
import com.tickforge.market.feed.TencentQuoteAdapter;
import com.tickforge.matching.MatchingEngineService;
import com.tickforge.matching.core.BookSnapshot;
import com.tickforge.matching.risk.PreTradeRiskChecker;
import com.tickforge.matching.settlement.AccountBalance;
import com.tickforge.matching.settlement.LedgerService;
import com.tickforge.matching.settlement.LedgerSnapshot;
import com.tickforge.matching.settlement.Position;
import com.tickforge.persistence.OrderView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class VirtualMarketMakerAndPersistenceTest {

    @TempDir
    Path tempDir;

    private static final long PREV_CLOSE = PriceScale.toFixed(new BigDecimal("10.00"));

    @Test
    void hybridLiquidityBotProvidesDepthSettlesTradesAndDoesNotPolluteOrdersOrDb() throws Exception {
        Path db = tempDir.resolve("trading.db");
        Path journal = tempDir.resolve("journal.jsonl");
        DataSource ds = new SqliteConfig().dataSource(db.toString(), 4);

        LedgerService ledger1 = new LedgerService();
        try (MatchingEngineService engine1 = newEngine(ledger1, journal)) {
            InstrumentCatalog catalog = new InstrumentCatalog();
            MarketGateway gateway = newGateway(catalog);
            RealTimeBarAggregator bars = new RealTimeBarAggregator();
            QuoteHub quoteHub = new QuoteHub(new MarketCalendar());
            VirtualMarketMaker mm = new VirtualMarketMaker(engine1, catalog, true, 3);
            TradingRuntimeService runtime = new TradingRuntimeService(
                    ds, engine1, ledger1, catalog, gateway, mm, bars,
                    new KlineHistoryService(new ObjectMapper(), bars), quoteHub,
                    newFxService(ds), new MarketCalendar(),
                    "default", new BigDecimal("2000000"), new BigDecimal("1000000"), new BigDecimal("200000"));

            runtime.start(false);
            // 等待预灌历史线程启动完成不影响测试（直接手工注入稳定行情）
            feedTick(catalog, gateway, quoteHub, bars, mm, new BigDecimal("10.00"), new BigDecimal("9.99"), new BigDecimal("10.01"));

            // 等待虚拟做市买盘进入撮合簿
            BookSnapshot snap = waitForDepth(engine1, "600519.SH");
            assertThat(snap.bids()).isNotEmpty();
            assertThat(snap.asks()).isNotEmpty();
            assertThat(snap.bids().getFirst().priceFixed()).isEqualTo(PriceScale.toFixed(new BigDecimal("9.99")));

            // 1. 用户市价买入 100 股 -> 撮合对手为做市卖盘，立即成交
            TradingRuntimeService.OrderSubmitResponse buy = runtime.submitOrder(
                    "default", "600519.SH", "BUY", "MARKET", null, 100);
            assertThat(buy.success()).isTrue();
            assertThat(buy.filledQty()).isEqualTo(100L);
            assertThat(buy.status()).isEqualTo("FILLED");

            // T+1 锁仓：持仓增加但当日不可卖
            var pos = ledger1.getPosition("default", "600519.SH");
            assertThat(pos.totalQty()).isEqualTo(100L);
            assertThat(pos.availableQty()).isEqualTo(0L);

            // 2. 限价买单挂远低于现价 -> 挂单 NEW 冻结资金
            BigDecimal lowPrice = new BigDecimal("9.50");
            TradingRuntimeService.OrderSubmitResponse restBuy = runtime.submitOrder(
                    "default", "600519.SH", "BUY", "LIMIT", lowPrice, 200);
            assertThat(restBuy.resting()).isTrue();
            BigDecimal frozenBeforeCancel = ledger1.getBalance("default", "CNY").frozen();
            assertThat(frozenBeforeCancel.signum()).isPositive();

            // 先让异步消费者处理完再撤单，确认撤单后资金全部释放
            runtime.flushNowForTest().get(5, TimeUnit.SECONDS);
            CommandResultHolder.cancel(runtime, "600519.SH", restBuy.orderId());
            assertThat(ledger1.getBalance("default", "CNY").frozen()).isEqualByComparingTo("0.00");

            runtime.flushNowForTest().get(5, TimeUnit.SECONDS);
            JdbcTemplate jdbc = new JdbcTemplate(ds);

            // 3. 验证数据库落盘：绝不存在 bot 订单；有真实成交与用户订单记录；挂单已撤
            Integer botRows = jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE is_bot=1", Integer.class);
            assertThat(botRows).isZero();
            Integer canceledRow = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM orders WHERE order_id=? AND status='CANCELED'",
                    Integer.class, restBuy.orderId());
            assertThat(canceledRow).isEqualTo(1);
            Integer execRows = jdbc.queryForObject("SELECT COUNT(*) FROM trade_execution WHERE buy_order_id=?",
                    Integer.class, buy.orderId());
            assertThat(execRows).isEqualTo(1);

            runtime.stop();
        }
        gatewayCleanupClose(ds);
    }

    private void gatewayCleanupClose(DataSource ds) {
        try {
            ((com.zaxxer.hikari.HikariDataSource) ds).close();
        } catch (Exception ignored) {
        }
    }

    @Test
    void botIdsAreNegativeAndExternalOneLevelBookExpandsToFullDepth() throws Exception {
        LedgerService ledger = new LedgerService();
        try (MatchingEngineService engine = newEngine(ledger, tempDir.resolve("botids.jsonl"))) {
            Instrument hk = new Instrument("00700.HK", "腾讯控股", Market.HK, "HKD", 100, 4, 0);
            engine.registerInstrument(hk);

            // 只有 1 档外部买卖盘，且买卖同价（锁死盘）
            long last = PriceScale.toFixed(new BigDecimal("359.00"));
            com.tickforge.market.feed.MarketTick tick = new com.tickforge.market.feed.MarketTick(
                    hk.symbol(), hk.name(), Market.HK, last, last, last, last, last,
                    100_000L, BigDecimal.TEN,
                    List.of(new com.tickforge.market.feed.QuoteLevel(last, 10_000L)),
                    List.of(new com.tickforge.market.feed.QuoteLevel(last, 10_000L)),
                    "MOCK", System.currentTimeMillis(), false);
            for (int i = 0; i < 5; i++) {
                engine.trySyncMarketMaker(tick, 3);
            }
            engine.getLedgerSnapshot(); // 屏障确保上述 MM_SYNC 已处理完

            BookSnapshot snap = engine.getSnapshot(hk.symbol(), 5);
            assertThat(snap.bids().size()).isEqualTo(3);
            assertThat(snap.asks().size()).isEqualTo(3);
            assertThat(snap.bids().getFirst().priceFixed()).isLessThan(snap.asks().getFirst().priceFixed());

            // 用户下单号依然从 1 连续递增，不受做市单数量影响
            var r1 = engine.submitOrder("default", "00700.HK", com.tickforge.domain.Side.BUY,
                    com.tickforge.domain.OrderType.LIMIT, last, 100, last, true).join();
            assertThat(r1.matchResult().orderId()).isEqualTo(1L);
        }
    }

    @Test
    void restartRecoversCashAndPositionsAndCancelsStaleOrders() throws Exception {
        DataSource ds = new SqliteConfig().dataSource(tempDir.resolve("restart-test.db").toString(), 4);
        runRestartScenario(ds);
    }

    @Test
    void mockRealtimeBarsAreNeverPersistedIntoHistoryTable() throws Exception {
        try (com.zaxxer.hikari.HikariDataSource ds = (com.zaxxer.hikari.HikariDataSource)
                new SqliteConfig().dataSource(tempDir.resolve("bars-clean.db").toString(), 4)) {
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            LedgerService ledger = new LedgerService();
            try (MatchingEngineService engine = newEngine(ledger, tempDir.resolve("bars-clean.jsonl"))) {
                InstrumentCatalog catalog = new InstrumentCatalog();
                MarketGateway gateway = newGateway(catalog);
                RealTimeBarAggregator bars = new RealTimeBarAggregator();
                QuoteHub quoteHub = new QuoteHub(new MarketCalendar());
                VirtualMarketMaker mm = new VirtualMarketMaker(engine, catalog, true, 5);
                TradingRuntimeService runtime = new TradingRuntimeService(
                        ds, engine, ledger, catalog, gateway, mm, bars,
                        new KlineHistoryService(new ObjectMapper(), bars), quoteHub,
                        newFxService(ds), new MarketCalendar(),
                        "default", new BigDecimal("2000000"), new BigDecimal("1000000"), new BigDecimal("200000"));
                runtime.start(false);
                try {
                    feedTick(catalog, gateway, quoteHub, bars, mm, new BigDecimal("10.00"), new BigDecimal("9.99"), new BigDecimal("10.01"));
                    Thread.sleep(300L);
                    // 模拟旧库残留的 REALTIME 污染行，再触发 flush 与迁移验证清理逻辑
                    jdbc.update("INSERT INTO ohlcv_bar(symbol, interval, bar_time, open_price, high_price, low_price, close_price, volume, source) "
                            + "VALUES('600519.SH','1d','2099-01-01','10','10','10','10',100,'REALTIME')");
                    com.tickforge.config.SchemaMigrator.migrate(ds);
                    runtime.flushNowForTest().get(5, TimeUnit.SECONDS);
                    Thread.sleep(200L);
                    runtime.flushNowForTest().get(5, TimeUnit.SECONDS);

                    Integer realtimeRows = jdbc.queryForObject("SELECT COUNT(*) FROM ohlcv_bar WHERE source <> 'HISTORY'", Integer.class);
                    assertThat(realtimeRows).isZero();
                    Integer synthetic2099 = jdbc.queryForObject("SELECT COUNT(*) FROM ohlcv_bar WHERE bar_time='2099-01-01'", Integer.class);
                    assertThat(synthetic2099).isZero();
                } finally {
                    runtime.stop();
                }
            }
        }
    }

    @Test
    void hardPowerLossRecoversUnflushedTradesAndRestingOrdersFromWal() throws Exception {
        Path dbFile = tempDir.resolve("crash-test.db");
        Path walFile = tempDir.resolve("crash-journal.jsonl");

        LedgerSnapshot beforeCrashSnapshot;
        long filledBuyId;
        long restingBuyId;
        List<OrderView> ordersBefore;

        LedgerService ledgerA = new LedgerService();
        try (com.zaxxer.hikari.HikariDataSource dsA = (com.zaxxer.hikari.HikariDataSource) new SqliteConfig().dataSource(dbFile.toString(), 4)) {
        try (MatchingEngineService engineA = newEngine(ledgerA, walFile)) {
            InstrumentCatalog catalog = new InstrumentCatalog();
            MarketGateway gateway = newGateway(catalog);
            RealTimeBarAggregator bars = new RealTimeBarAggregator();
            QuoteHub quoteHub = new QuoteHub(new MarketCalendar());
            VirtualMarketMaker mm = new VirtualMarketMaker(engineA, catalog, true, 5);
            TradingRuntimeService runtimeA = new TradingRuntimeService(
                    dsA, engineA, ledgerA, catalog, gateway, mm, bars,
                    new KlineHistoryService(new ObjectMapper(), bars), quoteHub,
                    newFxService(dsA), new MarketCalendar(),
                    "default", new BigDecimal("2000000"), new BigDecimal("1000000"), new BigDecimal("200000"));
            runtimeA.start(false);
            feedTick(catalog, gateway, quoteHub, bars, mm, new BigDecimal("10.00"), new BigDecimal("9.99"), new BigDecimal("10.01"));
            waitForDepth(engineA, "600519.SH");
            runtimeA.flushNowForTest().get(5, TimeUnit.SECONDS); // 先落一个基线检查点

            // 检查点之后发生的多笔交易：立即在内存与 WAL 生效，但随后断电、不做任何 DB 刷盘
            var b1 = runtimeA.submitOrder("default", "600519.SH", "BUY", "LIMIT", new BigDecimal("10.01"), 100);
            assertThat(b1.filledQty()).isEqualTo(100L);
            var b2 = runtimeA.submitOrder("default", "600519.SH", "BUY", "LIMIT", new BigDecimal("9.50"), 200);
            assertThat(b2.resting()).isTrue();
            // IOC 报价低于卖盘但不破跌停（跌停 9.00，报 9.50）：不成交且尾量全撤，终态 CANCELED 且进入订单列表
            var ioc = runtimeA.submitOrder("default", "600519.SH", "BUY", "IOC", new BigDecimal("9.40"), 100);
            assertThat(ioc.status()).isEqualTo("CANCELED");
            assertThat(ioc.filledQty()).isEqualTo(0L);
            filledBuyId = b1.orderId();
            restingBuyId = b2.orderId();

            beforeCrashSnapshot = engineA.getLedgerSnapshot();
            ordersBefore = runtimeA.listOrders(null, null, 500);
            // 硬断电：直接杀掉 DB 写线程且不刷盘
            runtimeA.simulateCrashForTest();
            // 在 consumerThread 退出后，重新与关闭引擎（不触发 runtimeA.stop 的 flush）
        }
        }

        // 全新进程从同一 DB + 同一 WAL 恢复
        LedgerService ledgerB = new LedgerService();
        try (com.zaxxer.hikari.HikariDataSource dsB = (com.zaxxer.hikari.HikariDataSource) new SqliteConfig().dataSource(dbFile.toString(), 4);
             MatchingEngineService engineB = newEngine(ledgerB, walFile)) {
            InstrumentCatalog catalog = new InstrumentCatalog();
            MarketGateway gateway = newGateway(catalog);
            RealTimeBarAggregator bars = new RealTimeBarAggregator();
            QuoteHub quoteHub = new QuoteHub(new MarketCalendar());
            VirtualMarketMaker mm = new VirtualMarketMaker(engineB, catalog, true, 5);
            TradingRuntimeService runtimeB = new TradingRuntimeService(
                    dsB, engineB, ledgerB, catalog, gateway, mm, bars,
                    new KlineHistoryService(new ObjectMapper(), bars), quoteHub,
                    newFxService(dsB), new MarketCalendar(),
                    "default", new BigDecimal("2000000"), new BigDecimal("1000000"), new BigDecimal("200000"));
            runtimeB.start(false);
            try {
                LedgerSnapshot afterRecovery = engineB.getLedgerSnapshot();
                // 1. 所有币种余额与崩溃前逐分一致
                for (AccountBalance b : beforeCrashSnapshot.balances()) {
                    AccountBalance after = afterRecovery.balances().stream()
                            .filter(x -> x.accountId().equals(b.accountId()) && x.currency().equals(b.currency()))
                            .findFirst().orElseThrow();
                    assertThat(after.available()).isEqualByComparingTo(b.available());
                    assertThat(after.frozen()).isEqualByComparingTo(b.frozen());
                }
                // 2. 持仓数量（含 T+1 锁定与冻结数量）一致
                for (Position p : beforeCrashSnapshot.positions()) {
                    Position after = afterRecovery.positions().stream()
                            .filter(x -> x.accountId().equals(p.accountId()) && x.symbol().equals(p.symbol()))
                            .findFirst().orElseThrow();
                    assertThat(after.totalQty()).isEqualTo(p.totalQty());
                    assertThat(after.availableQty()).isEqualTo(p.availableQty());
                    assertThat(after.frozenQty()).isEqualTo(p.frozenQty());
                }
                // 3. 未成交挂单仍挂在 OrderBook 内，且占用冻结资金
                assertThat(engineB.getSnapshot("600519.SH", 10).bids())
                        .anyMatch(l -> l.priceFixed() == PriceScale.toFixed(new BigDecimal("9.50")) && l.totalVolume() >= 200);
                // 4. 重启后订单列表与撤单状态完整恢复（IOC 是 CANCELED 而非残留挂单，历史列表非空）
                List<OrderView> afterOrders = runtimeB.listOrders("600519.SH", null, 100);
                for (long oid : List.of(filledBuyId, restingBuyId)) {
                    assertThat(afterOrders).anyMatch(o -> o.orderId() == oid);
                }
                assertThat(afterOrders).anyMatch(o -> o.orderType().equals("IOC") && o.status().equals("CANCELED") && o.filledQty() == 0L);
                // 5. trade_execution 中没有因重放造成重复成交（exec_key 唯一约束生效）
                JdbcTemplate jdbc = new JdbcTemplate(dsB);
                Integer nullKeys = jdbc.queryForObject("SELECT COUNT(*) FROM trade_execution WHERE exec_key IS NULL", Integer.class);
                assertThat(nullKeys).isNotNull();
                List<String> keys = jdbc.queryForList("SELECT exec_key FROM trade_execution WHERE exec_key IS NOT NULL", String.class);
                assertThat(keys).doesNotHaveDuplicates();
            } finally {
                runtimeB.stop();
            }
        }
    }

    private void runRestartScenario(DataSource ds) throws Exception {
        Path journalA = tempDir.resolve("procA.jsonl");
        long userRestingOrderId;
        BigDecimal totalCashBeforeRestart;
        BigDecimal runtimeAAvailableBeforeRestart;

        LedgerService ledgerA = new LedgerService();
        try (MatchingEngineService engineA = newEngine(ledgerA, journalA)) {
            InstrumentCatalog catalog = new InstrumentCatalog();
            MarketGateway gateway = newGateway(catalog);
            RealTimeBarAggregator bars = new RealTimeBarAggregator();
            QuoteHub quoteHub = new QuoteHub(new MarketCalendar());
            VirtualMarketMaker mm = new VirtualMarketMaker(engineA, catalog, true, 3);
            TradingRuntimeService runtimeA = new TradingRuntimeService(
                    ds, engineA, ledgerA, catalog, gateway, mm, bars,
                    new KlineHistoryService(new ObjectMapper(), bars), quoteHub,
                    newFxService(ds), new MarketCalendar(),
                    "default", new BigDecimal("2000000"), new BigDecimal("1000000"), new BigDecimal("200000"));
            runtimeA.start(false);
            feedTick(catalog, gateway, quoteHub, bars, mm, new BigDecimal("10.00"), new BigDecimal("9.99"), new BigDecimal("10.01"));
            waitForDepth(engineA, "600519.SH");

            var filledBuy = runtimeA.submitOrder("default", "600519.SH", "BUY", "LIMIT", new BigDecimal("10.01"), 100);
            assertThat(filledBuy.filledQty()).isEqualTo(100L);
            var resting = runtimeA.submitOrder("default", "600519.SH", "BUY", "LIMIT", new BigDecimal("9.20"), 300);
            assertThat(resting.resting()).isTrue();
            userRestingOrderId = resting.orderId();
            runtimeA.flushNowForTest().get(5, TimeUnit.SECONDS);
            var balA = ledgerA.getBalance("default", "CNY");
            totalCashBeforeRestart = balA.available().add(balA.frozen());
            runtimeAAvailableBeforeRestart = balA.available();
            runtimeA.stop();
        }

        LedgerService ledgerB = new LedgerService();
        // 同一 WAL 文件路径跨进程延续（与生产一致）
        Path journalB = journalA;
            try (MatchingEngineService engineB = newEngine(ledgerB, journalB)) {
            InstrumentCatalog catalog = new InstrumentCatalog();
            MarketGateway gateway = newGateway(catalog);
            RealTimeBarAggregator bars = new RealTimeBarAggregator();
            QuoteHub quoteHub = new QuoteHub(new MarketCalendar());
            VirtualMarketMaker mm = new VirtualMarketMaker(engineB, catalog, true, 3);
            TradingRuntimeService runtimeB = new TradingRuntimeService(
                    ds, engineB, ledgerB, catalog, gateway, mm, bars,
                    new KlineHistoryService(new ObjectMapper(), bars), quoteHub,
                    newFxService(ds), new MarketCalendar(),
                    "default", new BigDecimal("2000000"), new BigDecimal("1000000"), new BigDecimal("200000"));
            runtimeB.start(false);
            try {
                // 持仓与 T+1 锁定跨重启保留
                var pos = ledgerB.getPosition("default", "600519.SH");
                assertThat(pos.totalQty()).isEqualTo(100L);
                assertThat(pos.availableQty()).isEqualTo(0L);

                // 重启不再粗暴撤掉挂单：冻结资金保留原值，可用资金与重启前完全一致
                assertThat(ledgerB.getBalance("default", "CNY").available())
                        .isEqualByComparingTo(runtimeAAvailableBeforeRestart);
                assertThat(ledgerB.getBalance("default", "CNY").frozen().signum()).isPositive();
                assertThat(engineB.getSnapshot("600519.SH", 10).bids()).anyMatch(l -> l.priceFixed() == PriceScale.toFixed(new BigDecimal("9.20")));

                JdbcTemplate jdbc = new JdbcTemplate(ds);
                String status = jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?",
                        String.class, userRestingOrderId);
                assertThat(status).isEqualTo("NEW");
                assertThat(runtimeB.listOrders("600519.SH", "NEW", 50))
                        .anyMatch(o -> o.orderId() == userRestingOrderId);

                // 新单 ID 不覆盖旧记录，且历史挂单可正常撤单解冻
                var cancel = runtimeB.cancelOrder("600519.SH", userRestingOrderId);
                assertThat(cancel.success()).isTrue();
                assertThat(ledgerB.getBalance("default", "CNY").frozen()).isEqualByComparingTo("0.00");
                var newOrder = runtimeB.submitOrder("default", "600519.SH", "BUY", "LIMIT", new BigDecimal("9.10"), 100);
                assertThat(newOrder.orderId()).isGreaterThan(userRestingOrderId);

                // 日终清算后当日买入解锁为可卖
                runtimeB.settleDayEndNow(Market.CN_A);
                assertThat(ledgerB.getPosition("default", "600519.SH").availableQty()).isEqualTo(100L);
            } finally {
                runtimeB.stop();
            }
            }
            gatewayCleanupClose(ds);
    }

    private MatchingEngineService newEngine(LedgerService ledger, Path journal) throws Exception {
        MatchingEngineService engine = new MatchingEngineService(
                List.of(new com.tickforge.market.rule.CnAShareRule(), new com.tickforge.market.rule.CnEtfRule(),
                        new com.tickforge.market.rule.HkEquityRule(), new com.tickforge.market.rule.UsEquityRule()),
                new PreTradeRiskChecker(ledger), ledger, new ObjectMapper(), journal.toString(), 4096);
        return engine;
    }

    private MarketGateway newGateway(InstrumentCatalog catalog) {
        ObjectMapper om = new ObjectMapper();
        MarketGateway gw = new MarketGateway(
                new MockMarketFeed(List.of(new com.tickforge.market.rule.CnAShareRule())),
                new TencentQuoteAdapter(), new EastMoneyQuoteAdapter(om), new SinaQuoteAdapter(),
                new MarketCalendar(), "MOCK", 500L, 1500L, true);
        gw.setInstrumentSupplier(catalog::all);
        return gw;
    }

    private FxRateService newFxService(DataSource ds) {
        FxRateService fx = new FxRateService(new JdbcTemplate(ds));
        // 不触发网络刷新定时器；只读默认汇率
        return new FxRateServiceNoNetwork(ds);
    }

    private static final class FxRateServiceNoNetwork extends FxRateService {
        FxRateServiceNoNetwork(DataSource ds) {
            super(new JdbcTemplate(ds));
        }
        @Override
        public void initFromDatabase() {
            // 测试不联网，默认 CNY 汇率即可（CNY 股票不依赖 HKD/USD 汇率）
        }
    }

    private void feedTick(InstrumentCatalog catalog, MarketGateway gateway, QuoteHub quoteHub,
                          RealTimeBarAggregator bars, VirtualMarketMaker mm,
                          BigDecimal last, BigDecimal bid, BigDecimal ask) {
        for (Instrument ins : catalog.all()) {
            if (ins.symbol().equals("600519.SH")) {
                com.tickforge.market.feed.MarketTick tick = new com.tickforge.market.feed.MarketTick(
                        ins.symbol(), ins.name(), ins.market(),
                        PriceScale.toFixed(last), PREV_CLOSE, PREV_CLOSE,
                        PriceScale.toFixed(last), PriceScale.toFixed(last),
                        1_000_000L, BigDecimal.TEN,
                        List.of(new com.tickforge.market.feed.QuoteLevel(PriceScale.toFixed(bid), 50_000L)),
                        List.of(new com.tickforge.market.feed.QuoteLevel(PriceScale.toFixed(ask), 50_000L)),
                        "MOCK", System.currentTimeMillis(), false);
                quoteHub.onExternalTick(tick);
                bars.onTick(tick);
                mm.onTick(tick);
            }
        }
    }

    private BookSnapshot waitForDepth(MatchingEngineService engine, String symbol) throws Exception {
        long deadline = System.currentTimeMillis() + 3000L;
        BookSnapshot snap;
        do {
            snap = engine.getSnapshot(symbol, 10);
            if (!snap.bids().isEmpty() && !snap.asks().isEmpty()) {
                return snap;
            }
            Thread.sleep(20);
        } while (System.currentTimeMillis() < deadline);
        return snap;
    }

    private static final class CommandResultHolder {
        static void cancel(TradingRuntimeService runtime, String symbol, long orderId) {
            runtime.cancelOrder(symbol, orderId);
        }
    }
}
