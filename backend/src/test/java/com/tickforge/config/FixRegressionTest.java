package com.tickforge.config;

import com.tickforge.domain.Market;
import com.tickforge.market.calendar.MarketCalendar;
import com.tickforge.market.rule.CnEtfRule;
import com.tickforge.market.rule.UsEquityRule;
import com.tickforge.quantlog.journal.JournalModels;
import com.tickforge.quantlog.journal.JournalService;
import com.tickforge.persistence.TradingRuntimeService;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class FixRegressionTest {

    @TempDir
    Path tempDir;

    @Test
    void securityGuardBlocksDnsRebindingCrossOriginAndEnforcesToken() throws Exception {
        SecurityGuardFilter guard = new SecurityGuardFilter("localhost,127.0.0.1", "");

        // 1. DNS Rebinding：Host 为外部域名 -> 403
        AtomicBoolean invoked = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> invoked.set(true);
        MockHttpServletRequest rebinding = new MockHttpServletRequest("POST", "/api/orders");
        rebinding.addHeader("Host", "evil.example.com");
        MockHttpServletResponse r1 = new MockHttpServletResponse();
        guard.doFilter(rebinding, r1, chain);
        assertThat(r1.getStatus()).isEqualTo(403);
        assertThat(invoked.get()).isFalse();

        // 2. 跨站网页 Origin 发起 POST -> 403
        invoked.set(false);
        MockHttpServletRequest csrf = new MockHttpServletRequest("POST", "/api/orders");
        csrf.addHeader("Host", "localhost:8080");
        csrf.addHeader("Origin", "https://evil.example.com");
        MockHttpServletResponse r2 = new MockHttpServletResponse();
        guard.doFilter(csrf, r2, chain);
        assertThat(r2.getStatus()).isEqualTo(403);
        assertThat(invoked.get()).isFalse();

        // 3. 本机同源与 Vite 开发源 -> 放行
        MockHttpServletRequest ok = new MockHttpServletRequest("POST", "/api/orders");
        ok.addHeader("Host", "localhost:5173");
        ok.addHeader("Origin", "http://localhost:5173");
        MockHttpServletResponse r3 = new MockHttpServletResponse();
        guard.doFilter(ok, r3, chain);
        assertThat(r3.getStatus()).isEqualTo(200);
        assertThat(invoked.get()).isTrue();

        // 4. 开启 API Token 后强制校验
        SecurityGuardFilter tokenGuard = new SecurityGuardFilter("localhost", "my-secret");
        MockHttpServletRequest noToken = new MockHttpServletRequest("GET", "/api/account");
        noToken.addHeader("Host", "localhost:8080");
        MockHttpServletResponse r4 = new MockHttpServletResponse();
        tokenGuard.doFilter(noToken, r4, chain);
        assertThat(r4.getStatus()).isEqualTo(401);

        MockHttpServletRequest withToken = new MockHttpServletRequest("GET", "/api/account");
        withToken.addHeader("Host", "localhost:8080");
        withToken.addHeader("X-TickForge-Token", "my-secret");
        MockHttpServletResponse r5 = new MockHttpServletResponse();
        tokenGuard.doFilter(withToken, r5, chain);
        assertThat(r5.getStatus()).isEqualTo(200);
    }

    @Test
    void calendarHonorsHolidaysWeekendsAndExtraConfiguredDates() {
        MarketCalendar calendar = new MarketCalendar("2026-12-31");
        assertThat(calendar.isTradingDay(Market.CN_A, LocalDate.of(2026, 10, 1))).isFalse(); // 国庆
        assertThat(calendar.isTradingDay(Market.CN_A, LocalDate.of(2026, 12, 27))).isFalse(); // 周日
        assertThat(calendar.isTradingDay(Market.CN_A, LocalDate.of(2026, 10, 9))).isTrue();  // 节后交易日
        assertThat(calendar.isTradingDay(Market.CN_A, LocalDate.of(2026, 12, 31))).isFalse(); // 外部补充休市日

        Instant holidayOpenTime = LocalDate.of(2026, 10, 1).atTime(10, 0).atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        assertThat(calendar.evaluate(Market.CN_A, holidayOpenTime).status()).isEqualTo("HOLIDAY_CLOSED");
        assertThat(calendar.evaluate(Market.CN_A, holidayOpenTime).open()).isFalse();
    }

    @Test
    void chinextEtf159SupportsTwentyPercentPriceBand() {
        CnEtfRule rule = new CnEtfRule();
        var chiEtf = new com.tickforge.domain.Instrument("159915.SZ", "创业板ETF", Market.CN_ETF, "CNY", 100, 4, 1);
        long prevClose = com.tickforge.domain.PriceScale.toFixed(new BigDecimal("10.000"));
        assertThat(rule.validateOrder(chiEtf, com.tickforge.domain.Side.BUY, com.tickforge.domain.OrderType.LIMIT,
                com.tickforge.domain.PriceScale.toFixed(new BigDecimal("12.000")), 100, prevClose).allowed()).isTrue();
        assertThat(rule.validateOrder(chiEtf, com.tickforge.domain.Side.BUY, com.tickforge.domain.OrderType.LIMIT,
                com.tickforge.domain.PriceScale.toFixed(new BigDecimal("12.001")), 100, prevClose).reason())
                .isEqualTo("PRICE_OUT_OF_LIMIT");
    }

    @Test
    void journalUsFeeUsesPerShareRuleAndUpdateRejectsBadNumbers() throws Exception {
        try (HikariDataSource ds = (HikariDataSource) new SqliteConfig().dataSource(tempDir.resolve("usj.db").toString(), 2)) {
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            jdbc.update("INSERT INTO trade_journal(symbol,direction,price,qty,trade_date,emotion_tag) VALUES('AAPL.US','BUY',345.00,100,'2026-12-01','冷静')");
            jdbc.update("INSERT INTO trade_journal(symbol,direction,price,qty,trade_date,emotion_tag) VALUES('AAPL.US','SELL',346.00,100,'2026-12-02','冷静')");

            TradingRuntimeService rt = mock(TradingRuntimeService.class);
            org.mockito.Mockito.when(rt.executeOnDbWriter(org.mockito.ArgumentMatchers.any())).thenAnswer(inv ->
                    ((java.util.concurrent.Callable<?>) inv.getArgument(0)).call());
            JournalService svc = new JournalService(ds, rt, List.of(new UsEquityRule()));

            List<JournalModels.RoundTrip> trips = svc.pairRoundTrips(svc.list(null, null, 10));
            assertThat(trips).hasSize(1);
            // 买费 max(1, 0.005*100)=1.00；卖费 1.00 + 34600*0.0000207(0.72)=1.72；净盈亏 = 100 - 1.00 - 1.72 = 97.28
            // 若错误走按金额 0.0002，买费会变成 6.90
            assertThat(trips.getFirst().pnl()).isEqualByComparingTo("97.28");

            long id = svc.list(null, null, 10).getFirst().id();
            assertThatThrownBy(() -> svc.update(id, new JournalModels.EntryRequest(
                    null, null, null, null, -10L, null, null, null, null)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> svc.update(id, new JournalModels.EntryRequest(
                    null, null, null, BigDecimal.valueOf(-1), null, "not-a-date", null, null, null)))
                    .isInstanceOf(IllegalArgumentException.class);

            // 仅改标签的部分更新保留其他字段
            JournalModels.Entry updated = svc.update(id, new JournalModels.EntryRequest(
                    null, null, null, null, null, null, "新逻辑", "追高", null));
            assertThat(updated.emotionTag()).isEqualTo("追高");
            assertThat(updated.qty()).isEqualTo(100L);
        }
    }
}
