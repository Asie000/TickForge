package com.tickforge.quantlog;

import com.tickforge.config.SqliteConfig;
import com.tickforge.market.rule.CnAShareRule;
import com.tickforge.quantlog.journal.JournalModels;
import com.tickforge.quantlog.journal.JournalService;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class JournalServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void fifoPairingAppliesFeesAndEmotionAttribution() throws Exception {
        DataSource ds = new SqliteConfig().dataSource(tempDir.resolve("j.db").toString(), 2);
        try {
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
            JournalService svc = new JournalService(ds, null, List.of(new CnAShareRule()));
            JdbcTemplate jdbc = new JdbcTemplate(ds);

            // 第一笔追高买 100 @10.00，第二笔冷静买 100 @10.00；后续先卖高 10.50 再卖低 9.80（FIFO 先配第一笔）
            jdbc.update("INSERT INTO trade_journal(symbol,direction,price,qty,trade_date,emotion_tag,thesis,review_note) VALUES('600519.SH','BUY',10,100,'2026-12-21','追高','追涨买入','应该等回踩')");
            jdbc.update("INSERT INTO trade_journal(symbol,direction,price,qty,trade_date,emotion_tag,thesis) VALUES('600519.SH','BUY',10,100,'2026-12-22','冷静','缩量企稳')");
            jdbc.update("INSERT INTO trade_journal(symbol,direction,price,qty,trade_date,emotion_tag) VALUES('600519.SH','SELL',10.5,100,'2026-12-23','冷静')");
            jdbc.update("INSERT INTO trade_journal(symbol,direction,price,qty,trade_date,emotion_tag) VALUES('600519.SH','SELL',9.8,100,'2026-12-24','恐慌')");

            List<JournalModels.RoundTrip> trips = svc.pairRoundTrips(svc.list(null, null, 100));
            assertThat(trips).hasSize(2);

            JournalModels.RoundTrip first = trips.stream().filter(t -> t.openEmotionTag().equals("追高")).findFirst().orElseThrow();
            assertThat(first.sellPrice()).isEqualByComparingTo("10.50");
            // 100 股买 1000：费 5.01；卖 1050：费 5+0.53+0.01=5.54 -> 净盈亏 = 1050 - 1000 - 5.01 - 5.54 = 39.45
            assertThat(first.pnl()).isEqualByComparingTo("39.45");
            assertThat(first.thesis()).isEqualTo("追涨买入");

            JournalModels.StatsResponse stats = svc.stats();
            assertThat(stats.closedCount()).isEqualTo(2);
            assertThat(stats.losingRoundTrips()).hasSize(1);
            assertThat(stats.losingRoundTrips().getFirst().openEmotionTag()).isEqualTo("冷静"); // 亏损那笔是第二笔冷静买入

            var coolStat = stats.emotionStats().stream().filter(s -> s.tag().equals("冷静")).findFirst().orElseThrow();
            assertThat(coolStat.winCount()).isZero(); // 冷静买入的那笔亏了
            var chaseStat = stats.emotionStats().stream().filter(s -> s.tag().equals("追高")).findFirst().orElseThrow();
            assertThat(chaseStat.winRatePct()).isEqualByComparingTo("100.0");
        } finally {
            ((HikariDataSource) ds).close();
        }
    }

    @Test
    void simulatedTradesSyncDedupesAndNeverImportsBots() throws Exception {
        DataSource ds = new SqliteConfig().dataSource(tempDir.resolve("sync.db").toString(), 2);
        try {
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
            JdbcTemplate jdbc = new JdbcTemplate(ds);

            // 用户单 ID 正数，账户 default；写一笔买成交（对手为负数 bot ID，orders 无记录）与一笔卖成交
            jdbc.update("INSERT OR IGNORE INTO instrument(symbol,name,market,currency) VALUES('600519.SH','贵州茅台','CN_A','CNY')");
            jdbc.update("INSERT INTO orders(order_id,account_id,symbol,side,order_type,price,qty,status,is_bot) VALUES(101,'default','600519.SH','BUY','LIMIT','10',100,'FILLED',0)");
            jdbc.update("INSERT INTO orders(order_id,account_id,symbol,side,order_type,price,qty,status,is_bot) VALUES(102,'default','600519.SH','SELL','LIMIT','10.5',100,'FILLED',0)");
            jdbc.update("INSERT INTO trade_execution(symbol,buy_order_id,sell_order_id,price,qty,fee_buyer,fee_seller) VALUES('600519.SH',101,-5,'10',100,'5.01','0')");
            jdbc.update("INSERT INTO trade_execution(symbol,buy_order_id,sell_order_id,price,qty,fee_buyer,fee_seller) VALUES('600519.SH',-7,102,'10.5',100,'0','5.53')");
            // 纯机器人互撮单（两端均无用户 orders 记录）不应同步进来
            jdbc.update("INSERT INTO trade_execution(symbol,buy_order_id,sell_order_id,price,qty,fee_buyer,fee_seller) VALUES('600519.SH',-1,-2,'10.2',100,'0','0')");

            // TradingRuntimeService 用 null 不行（sync 调 runtime.executeOnDbWriter）——用手工实例化最小真实运行时太重，直接子类覆盖? 用 Mockito mock
            TradingRuntimeServiceHolder holder = new TradingRuntimeServiceHolder(ds);
            JournalService svc = new JournalService(ds, holder.mockRuntime(), List.of(new CnAShareRule()));

            JournalModels.SyncResult r1 = svc.syncSimulatedTrades("default");
            assertThat(r1.inserted()).isEqualTo(2); // 一买一卖两条腿，纯 bot 单跳过
            JournalModels.SyncResult r2 = svc.syncSimulatedTrades("default");
            assertThat(r2.inserted()).isZero();
            assertThat(r2.skipped()).isEqualTo(2);

            List<JournalModels.Entry> list = svc.list(null, null, 10);
            assertThat(list).hasSize(2);
            assertThat(list.stream().map(JournalModels.Entry::direction)).containsExactlyInAnyOrder("BUY", "SELL");
            assertThat(list).allMatch(e -> e.tradeId() != null && e.emotionTag().equals("未标记"));
        } finally {
            ((HikariDataSource) ds).close();
        }
    }

    private static final class TradingRuntimeServiceHolder {
        private final DataSource ds;
        TradingRuntimeServiceHolder(DataSource ds) { this.ds = ds; }
        com.tickforge.persistence.TradingRuntimeService mockRuntime() {
            return org.mockito.Mockito.mock(
                    com.tickforge.persistence.TradingRuntimeService.class,
                    invocation -> invocation.getMethod().getName().equals("executeOnDbWriter")
                            ? ((java.util.concurrent.Callable<?>) invocation.getArgument(0)).call()
                            : org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation)
            );
        }
    }
}
