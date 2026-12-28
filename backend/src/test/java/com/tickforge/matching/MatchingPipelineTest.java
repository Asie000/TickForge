package com.tickforge.matching;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tickforge.config.SqliteConfig;
import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.OrderStatus;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.PriceScale;
import com.tickforge.domain.Side;
import com.tickforge.market.rule.CnAShareRule;
import com.tickforge.matching.core.BookSnapshot;
import com.tickforge.matching.event.CommandResult;
import com.tickforge.matching.event.JournalWriter;
import com.tickforge.matching.risk.PreTradeRiskChecker;
import com.tickforge.matching.settlement.AccountBalance;
import com.tickforge.matching.settlement.LedgerService;
import com.tickforge.matching.settlement.Position;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MatchingPipelineTest {

    private static final Instrument MAIN_BOARD =
            new Instrument("600519.SH", "贵州茅台", Market.CN_A, "CNY", 100, 4, 1);
    private static final Instrument CHINEXT =
            new Instrument("300750.SZ", "宁德时代", Market.CN_A, "CNY", 100, 4, 1);

    private static long px(String val) {
        return PriceScale.toFixed(new BigDecimal(val));
    }

    @TempDir
    Path tempDir;

    private MatchingEngineService newEngine(LedgerService ledger, Path journalPath) throws Exception {
        CnAShareRule rule = new CnAShareRule();
        PreTradeRiskChecker risk = new PreTradeRiskChecker(ledger);
        MatchingEngineService engine = new MatchingEngineService(
                List.of(rule), risk, ledger, new ObjectMapper(), journalPath.toString(), 1024
        );
        engine.registerInstrument(MAIN_BOARD);
        engine.registerInstrument(CHINEXT);
        return engine;
    }

    @Test
    void sqliteInitializesInWalModeWithSchema() throws Exception {
        Path dbFile = tempDir.resolve("tickforge-test.db");
        DataSource ds = new SqliteConfig().dataSource(dbFile.toString(), 1);
        try {
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
            JdbcTemplate jdbc = new JdbcTemplate(ds);

            String mode = jdbc.queryForObject("PRAGMA journal_mode;", String.class);
            Integer tableCount = jdbc.queryForObject(
                    "SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('instrument','orders','trade_execution')",
                    Integer.class
            );
            assertThat(mode).isEqualToIgnoringCase("wal");
            assertThat(tableCount).isEqualTo(3);
        } finally {
            ((HikariDataSource) ds).close();
        }
    }

    @Test
    void priceLimitsLotSizeAndTickValidation() throws Exception {
        LedgerService ledger = new LedgerService();
        ledger.seedBalance("u1", "CNY", new BigDecimal("100000.00"));
        try (MatchingEngineService engine = newEngine(ledger, tempDir.resolve("rule.jsonl"))) {
            long prevClose = px("10.00");

            CommandResult overLimit = engine.submitOrder(
                    "u1", "600519.SH", Side.BUY, OrderType.LIMIT, px("11.01"), 100, prevClose, false
            ).join();
            assertThat(overLimit.success()).isFalse();
            assertThat(overLimit.rejectReason()).isEqualTo("PRICE_OUT_OF_LIMIT");

            CommandResult chiNextOk = engine.submitOrder(
                    "u1", "300750.SZ", Side.BUY, OrderType.LIMIT, px("12.00"), 100, prevClose, false
            ).join();
            assertThat(chiNextOk.success()).isTrue();

            CommandResult oddLot = engine.submitOrder(
                    "u1", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.00"), 150, prevClose, false
            ).join();
            assertThat(oddLot.rejectReason()).isEqualTo("INVALID_LOT_SIZE");

            CommandResult badTick = engine.submitOrder(
                    "u1", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.005"), 100, prevClose, false
            ).join();
            assertThat(badTick.rejectReason()).isEqualTo("INVALID_TICK_SIZE");
        }
    }

    @Test
    void partialFillCancelUnfreezeAndExactFeeReconciliation() throws Exception {
        LedgerService ledger = new LedgerService();
        ledger.seedBalance("u1", "CNY", new BigDecimal("10000.00"));
        try (MatchingEngineService engine = newEngine(ledger, tempDir.resolve("fee.jsonl"))) {
            long prevClose = px("10.00");
            engine.submitOrder("bot", "600519.SH", Side.SELL, OrderType.LIMIT, px("9.90"), 100, prevClose, true).join();

            CommandResult buyRes = engine.submitOrder(
                    "u1", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.00"), 200, prevClose, false
            ).join();
            assertThat(buyRes.matchResult().finalStatus()).isEqualTo(OrderStatus.PARTIALLY_FILLED);
            assertThat(buyRes.matchResult().resting()).isTrue();

            AccountBalance afterFill = ledger.getBalance("u1", "CNY");
            assertThat(afterFill.available()).isEqualByComparingTo("7994.98");
            assertThat(afterFill.frozen()).isEqualByComparingTo("1010.01");

            CommandResult cancelRes = engine.cancelOrder("600519.SH", buyRes.matchResult().orderId()).join();
            assertThat(cancelRes.success()).isTrue();

            AccountBalance afterCancel = ledger.getBalance("u1", "CNY");
            assertThat(afterCancel.frozen()).isEqualByComparingTo("0.00");
            assertThat(afterCancel.available()).isEqualByComparingTo("9004.99");
        }
    }

    @Test
    void tPlusOneLockAndDayEndUnlock() throws Exception {
        LedgerService ledger = new LedgerService();
        ledger.seedBalance("u1", "CNY", new BigDecimal("10000.00"));
        try (MatchingEngineService engine = newEngine(ledger, tempDir.resolve("t1.jsonl"))) {
            long prevClose = px("10.00");
            engine.submitOrder("bot", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.00"), 100, prevClose, true).join();
            engine.submitOrder("u1", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.00"), 100, prevClose, false).join();

            CommandResult sellToday = engine.submitOrder(
                    "u1", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.50"), 100, prevClose, false
            ).join();
            assertThat(sellToday.success()).isFalse();
            assertThat(sellToday.rejectReason()).isEqualTo("INSUFFICIENT_AVAILABLE_POSITION");

            engine.settleDayEnd(Market.CN_A).join();
            Position pos = ledger.getPosition("u1", "600519.SH");
            assertThat(pos.availableQty()).isEqualTo(100);

            engine.submitOrder("u1", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.50"), 100, prevClose, false).join();
            engine.submitOrder("bot", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.50"), 100, prevClose, true).join();

            Position settled = ledger.getPosition("u1", "600519.SH");
            assertThat(settled.totalQty()).isZero();
            assertThat(settled.realizedPnl()).isEqualByComparingTo("39.45");
        }
    }

    @Test
    void journalReplayRestoresExactBookAndLedgerStateWithoutGrowingJournal() throws Exception {
        Path journalFile = tempDir.resolve("replay.jsonl");
        long prevClose = px("10.00");

        BookSnapshot expectedSnap;
        AccountBalance expectedBal;
        Position expectedPos;

        LedgerService ledger1 = new LedgerService();
        ledger1.seedBalance("u1", "CNY", new BigDecimal("20000.00"));
        try (MatchingEngineService engine1 = newEngine(ledger1, journalFile)) {
            engine1.submitOrder("bot", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.00"), 100, prevClose, true).join();
            engine1.submitOrder("u1", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.00"), 200, prevClose, false).join();
            long restingOrder = engine1.submitOrder(
                    "u1", "600519.SH", Side.BUY, OrderType.LIMIT, px("9.80"), 100, prevClose, false
            ).join().matchResult().orderId();
            engine1.cancelOrder("600519.SH", restingOrder).join();
            engine1.settleDayEnd(Market.CN_A).join();

            expectedSnap = engine1.getSnapshot("600519.SH", 5);
            expectedBal = ledger1.getBalance("u1", "CNY");
            expectedPos = ledger1.getPosition("u1", "600519.SH");
        }

        long sizeAfterFirstRun = Files.size(journalFile);

        LedgerService ledger2 = new LedgerService();
        ledger2.seedBalance("u1", "CNY", new BigDecimal("20000.00"));
        try (MatchingEngineService engine2 = newEngine(ledger2, journalFile)) {
            int replayed = engine2.replayJournal();
            assertThat(replayed).isEqualTo(5);

            assertThat(engine2.getSnapshot("600519.SH", 5)).isEqualTo(expectedSnap);
            assertThat(ledger2.getBalance("u1", "CNY")).isEqualTo(expectedBal);
            assertThat(ledger2.getPosition("u1", "600519.SH")).isEqualTo(expectedPos);

            // 重放事件绝不能重复写回 WAL
            assertThat(Files.size(journalFile)).isEqualTo(sizeAfterFirstRun);

            // 重放后新订单 ID 不得与历史订单冲突
            CommandResult afterRestart = engine2.submitOrder(
                    "u1", "600519.SH", Side.BUY, OrderType.LIMIT, px("9.70"), 100, prevClose, false
            ).join();
            assertThat(afterRestart.success()).isTrue();
            // 历史共 3 笔下单（orderId 1/2/3），重启后下一笔应为 4，不与历史冲突
            assertThat(afterRestart.matchResult().orderId()).isEqualTo(4L);
        }
    }

    @Test
    void fokUnfillableReleasesFrozenCashAndSellPartialCancelReleasesPosition() throws Exception {
        LedgerService ledger = new LedgerService();
        ledger.seedBalance("u1", "CNY", new BigDecimal("10000.00"));
        ledger.seedPosition("u1", "600519.SH", 500, 500, new BigDecimal("9.0000"));
        try (MatchingEngineService engine = newEngine(ledger, tempDir.resolve("fok-sell.jsonl"))) {
            long prevClose = px("10.00");
            engine.submitOrder("bot", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.00"), 100, prevClose, true).join();

            // FOK 买 300 > 对手盘 100：未成交撤销，冻结资金全部退回
            CommandResult fok = engine.submitOrder(
                    "u1", "600519.SH", Side.BUY, OrderType.FOK, px("10.50"), 300, prevClose, false
            ).join();
            assertThat(fok.matchResult().finalStatus()).isEqualTo(OrderStatus.CANCELED);
            AccountBalance afterFok = ledger.getBalance("u1", "CNY");
            assertThat(afterFok.frozen()).isEqualByComparingTo("0.00");
            assertThat(afterFok.available()).isEqualByComparingTo("10000.00");

            // 做市挂买 100 @ 9.50，用户挂卖 300 @ 9.50 -> 成交 100，剩余 200 挂单后撤单
            engine.submitOrder("bot", "600519.SH", Side.BUY, OrderType.LIMIT, px("9.50"), 100, prevClose, true).join();
            CommandResult sell = engine.submitOrder(
                    "u1", "600519.SH", Side.SELL, OrderType.LIMIT, px("9.50"), 300, prevClose, false
            ).join();
            assertThat(sell.matchResult().finalStatus()).isEqualTo(OrderStatus.PARTIALLY_FILLED);

            Position midPos = ledger.getPosition("u1", "600519.SH");
            assertThat(midPos.totalQty()).isEqualTo(400);
            // 原持仓 500 只冻结了 300，剩余 200 始终可卖
            assertThat(midPos.availableQty()).isEqualTo(200);
            assertThat(midPos.frozenQty()).isEqualTo(200);

            engine.cancelOrder("600519.SH", sell.matchResult().orderId()).join();
            Position afterCancel = ledger.getPosition("u1", "600519.SH");
            assertThat(afterCancel.totalQty()).isEqualTo(400);
            assertThat(afterCancel.availableQty()).isEqualTo(400);
            assertThat(afterCancel.frozenQty()).isZero();
        }
    }

    @Test
    void corruptedTailLineIsIgnoredAndTruncatedBeforeAppend() throws Exception {
        Path journalFile = tempDir.resolve("tail.jsonl");
        Files.writeString(journalFile, "{broken-json-without-newline", StandardCharsets.UTF_8);

        ObjectMapper mapper = new ObjectMapper();
        JournalWriter.truncateIncompleteTail(journalFile, mapper);
        try (JournalWriter writer = new JournalWriter(journalFile, mapper)) {
            writer.append(new com.tickforge.matching.event.JournalEntry(
                    1L, com.tickforge.matching.event.CommandType.DAY_END_SETTLE,
                    0L, null, null, null, null, 0L, 0L, 0L, false, Market.CN_A, 123L
            ), true);
            assertThat(writer.readAll()).hasSize(1);
        }
        assertThat(Files.readString(journalFile, StandardCharsets.UTF_8)).startsWith("{");

        // 场景二：完整 JSON 末行只缺换行符 -> 追加前自动补换行，两条记录都能解析
        Path missingNewlineFile = tempDir.resolve("missing-newline.jsonl");
        String validJson = mapper.writeValueAsString(new com.tickforge.matching.event.JournalEntry(
                1L, com.tickforge.matching.event.CommandType.DAY_END_SETTLE,
                0L, null, null, null, null, 0L, 0L, 0L, false, Market.CN_A, 123L));
        Files.writeString(missingNewlineFile, validJson, StandardCharsets.UTF_8);
        JournalWriter.truncateIncompleteTail(missingNewlineFile, mapper);
        try (JournalWriter writer = new JournalWriter(missingNewlineFile, mapper)) {
            writer.append(new com.tickforge.matching.event.JournalEntry(
                    2L, com.tickforge.matching.event.CommandType.DAY_END_SETTLE,
                    0L, null, null, null, null, 0L, 0L, 0L, false, Market.CN_A, 124L
            ), true);
            assertThat(writer.readAll()).hasSize(2);
        }
    }

    @Test
    void nonTailCorruptedJournalFailsFastInsteadOfSilentlySkipping() throws Exception {
        Path journalFile = tempDir.resolve("corrupt-middle.jsonl");
        Files.writeString(journalFile,
                "{bad-line}\n{\"journalSeq\":1}\n", StandardCharsets.UTF_8);
        JournalWriter writer = new JournalWriter(journalFile, new ObjectMapper());
        try {
            assertThatThrownBy(writer::readAll)
                    .isInstanceOf(java.io.IOException.class)
                    .hasMessageContaining("non-tail");
        } finally {
            writer.close();
        }
    }

    @Test
    void snapshotQueryRunsThroughDisruptorUnderConcurrentLoad() throws Exception {
        LedgerService ledger = new LedgerService();
        ledger.seedBalance("u1", "CNY", new BigDecimal("10000000.00"));
        try (MatchingEngineService engine = newEngine(ledger, tempDir.resolve("concurrent.jsonl"))) {
            long prevClose = px("10.00");
            List<CompletableFuture<CommandResult>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 200; i++) {
                String price = String.format("9.%02d", i % 50);
                futures.add(engine.submitOrder(
                        "u1", "600519.SH", Side.BUY, OrderType.LIMIT, px(price), 100, prevClose, false));
            }
            BookSnapshot midSnapshot = engine.getSnapshot("600519.SH", 10);
            assertThat(midSnapshot.symbol()).isEqualTo("600519.SH");

            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            BookSnapshot finalSnapshot = engine.getSnapshot("600519.SH", 5);
            assertThat(finalSnapshot.bids()).hasSize(5);
            // 所有买单价格均低于当时唯一市价外部卖盘（无卖盘），全部挂单
            long sumVol = finalSnapshot.bids().stream().mapToLong(BookSnapshot.LevelQuote::totalVolume).sum();
            assertThat(sumVol).isPositive();
        }
    }
}
