package com.tickforge.regression;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.tickforge.config.SecurityGuardFilter;
import com.tickforge.config.SqliteConfig;
import com.tickforge.controller.JournalController;
import com.tickforge.controller.MarketController;
import com.tickforge.controller.OrderController;
import com.tickforge.domain.Market;
import com.tickforge.market.InstrumentCatalog;
import com.tickforge.market.QuoteHub;
import com.tickforge.market.bar.KlineHistoryService;
import com.tickforge.market.feed.HttpQuoteSupport;
import com.tickforge.market.feed.MarketGateway;
import com.tickforge.market.rule.CnAShareRule;
import com.tickforge.market.rule.MarketRule;
import com.tickforge.matching.event.CommandResult;
import com.tickforge.matching.event.LedgerWalEntry;
import com.tickforge.matching.event.LedgerWalWriter;
import com.tickforge.persistence.TradingRuntimeService;
import com.tickforge.quantlog.backtest.BacktestEngine;
import com.tickforge.quantlog.backtest.BacktestHistoryRepository;
import com.tickforge.quantlog.backtest.BacktestModels;
import com.tickforge.quantlog.backtest.BacktestService;
import com.tickforge.quantlog.journal.DailyReviewService;
import com.tickforge.quantlog.journal.JournalService;
import com.tickforge.quantlog.strategy.Strategy;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ReviewFixesRegressionTest {

    @TempDir
    Path tempDir;

    private void runFilter(SecurityGuardFilter guard, MockHttpServletRequest req, int expectedStatus) throws Exception {
        MockHttpServletResponse resp = new MockHttpServletResponse();
        guard.doFilter(req, resp, (rq, rs) -> { });
        assertThat(resp.getStatus()).isEqualTo(expectedStatus);
    }

    @Test
    void tokenRejectsQueryParamAcceptsHeaderBearerAndWsSubprotocol() throws Exception {
        SecurityGuardFilter guard = new SecurityGuardFilter("localhost,192.168.1.20", "s3cret-token");

        // ?token= 查询参数必须被拒绝
        MockHttpServletRequest queryOnly = new MockHttpServletRequest("GET", "/api/account");
        queryOnly.addHeader("Host", "localhost:8080");
        queryOnly.addParameter("token", "s3cret-token");
        runFilter(guard, queryOnly, 401);

        // Bearer 请求头
        MockHttpServletRequest bearer = new MockHttpServletRequest("GET", "/api/account");
        bearer.addHeader("Host", "localhost:8080");
        bearer.addHeader("Authorization", "Bearer s3cret-token");
        runFilter(guard, bearer, 200);

        // WS 子协议 base64url（含非 ASCII 字符编码测试）
        SecurityGuardFilter unicodeGuard = new SecurityGuardFilter("localhost", "密钥-token");
        String b64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("密钥-token".getBytes(StandardCharsets.UTF_8));
        MockHttpServletRequest wsReq = new MockHttpServletRequest("GET", "/ws/market");
        wsReq.addHeader("Host", "localhost:8080");
        wsReq.addHeader("Sec-WebSocket-Protocol", "tickforge, tf-token." + b64);
        runFilter(unicodeGuard, wsReq, 200);

        // 错误令牌与非法 base64 子协议 -> 401
        MockHttpServletRequest badWs = new MockHttpServletRequest("GET", "/ws/market");
        badWs.addHeader("Host", "localhost:8080");
        badWs.addHeader("Sec-WebSocket-Protocol", "tf-token.%%%bad");
        runFilter(unicodeGuard, badWs, 401);

        // CORS / WS Origin patterns 与 allowed-hosts 联动（并用 Spring CorsConfiguration 实测匹配）
        String[] patterns = SecurityGuardFilter.allowedOriginPatterns("localhost,192.168.1.20,::1");
        assertThat(patterns).contains("http://192.168.1.20:*", "https://192.168.1.20:*", "http://[::1]:*");
        org.springframework.web.cors.CorsConfiguration corsCfg = new org.springframework.web.cors.CorsConfiguration();
        corsCfg.setAllowedOriginPatterns(List.of(patterns));
        assertThat(corsCfg.checkOrigin("http://192.168.1.20:5173")).isEqualTo("http://192.168.1.20:5173");
        assertThat(corsCfg.checkOrigin("http://evil.example.com:5173")).isNull();
        assertThat(SecurityGuardFilter.allowedOriginPatterns("*")).containsExactly("*");

        // CORS 预检 OPTIONS 不带 Token 也放行给 Spring CORS，但恶意 Origin 仍被 403 拦截
        MockHttpServletRequest preflightOk = new MockHttpServletRequest("OPTIONS", "/api/market/watchlist");
        preflightOk.addHeader("Host", "localhost:8080");
        preflightOk.addHeader("Origin", "http://192.168.1.20:5173");
        preflightOk.addHeader("Access-Control-Request-Method", "POST");
        runFilter(guard, preflightOk, 200);

        MockHttpServletRequest preflightBad = new MockHttpServletRequest("OPTIONS", "/api/market/watchlist");
        preflightBad.addHeader("Host", "localhost:8080");
        preflightBad.addHeader("Origin", "https://evil.example.com");
        preflightBad.addHeader("Access-Control-Request-Method", "POST");
        runFilter(guard, preflightBad, 403);
    }

    @Test
    void httpQuoteSupportBoundsBodyAndRefusesRedirects() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] big = new byte[HttpQuoteSupport.MAX_RESPONSE_BYTES + 1024];
        server.createContext("/big", ex -> {
            ex.getResponseHeaders().set("Content-Type", "text/plain");
            ex.sendResponseHeaders(200, big.length);
            ex.getResponseBody().write(big);
            ex.close();
        });
        server.createContext("/chunkedBig", ex -> {
            ex.sendResponseHeaders(200, 0); // chunked 无 Content-Length
            ex.getResponseBody().write(big);
            ex.close();
        });
        server.createContext("/redirect", ex -> {
            ex.getResponseHeaders().set("Location", "/big");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/ok", ex -> {
            byte[] body = "ok-body".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var client = HttpQuoteSupport.newHttpClient();
            assertThat(HttpQuoteSupport.getString(client, base + "/ok", StandardCharsets.UTF_8, null)).isEqualTo("ok-body");
            assertThatThrownBy(() -> HttpQuoteSupport.getString(client, base + "/big", StandardCharsets.UTF_8, null))
                    .isInstanceOf(Exception.class).hasMessageContaining("超过上限");
            assertThatThrownBy(() -> HttpQuoteSupport.getString(client, base + "/chunkedBig", StandardCharsets.UTF_8, null))
                    .isInstanceOf(Exception.class).hasMessageContaining("超过上限");
            assertThatThrownBy(() -> HttpQuoteSupport.getString(client, base + "/redirect", StandardCharsets.UTF_8, null))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("302");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void walStreamsLinesAndOnlySkipsLegacyTopLevelJournalSeqField() throws Exception {
        Path wal = tempDir.resolve("wal.jsonl");
        ObjectMapper om = new ObjectMapper();
        LedgerWalEntry entry = new LedgerWalEntry(
                2L, 100L, "ORDER_CANCEL", 101L, "default", "600519.SH", "BUY", "LIMIT",
                150_000L, 100L, "CANCELED", "reject text mentioning \"journalSeq\" literally", false, 0L,
                null, null, null, null, null, null, null);
        String legacyLine = "{\"journalSeq\":1,\"kind\":\"ORDER_SUBMIT\"}";
        String truncatedTail = "{\"seq\":3,\"commandKi";
        Files.writeString(wal, legacyLine + "\n" + om.writeValueAsString(entry) + "\n" + truncatedTail,
                StandardCharsets.UTF_8);

        try (LedgerWalWriter writer = new LedgerWalWriter(wal, om)) {
            // 构造函数截断尾部半行；正常 entry 内嵌字符串含 journalSeq 不得被误跳过；旧格式顶层 journalSeq 跳过
            List<LedgerWalEntry> all = writer.readAll();
            assertThat(all).hasSize(1);
            assertThat(all.get(0).seq()).isEqualTo(2L);
            assertThat(all.get(0).rejectReason()).contains("\"journalSeq\"");

            LedgerWalEntry e3 = new LedgerWalEntry(
                    3L, 200L, "ORDER_SUBMIT", 102L, "default", "600519.SH", "BUY", "LIMIT",
                    150_000L, 100L, "NEW", null, true, 0L, null, null, null, null, null, null, null);
            writer.appendAndFlush(e3);
            assertThat(writer.maxSeqOnDisk()).isEqualTo(3L);
            writer.compactAfter(2L);
            assertThat(writer.readAll()).extracting(LedgerWalEntry::seq).containsExactly(3L);
        }
    }

    @Test
    void schemaForeignKeysAreDeclaredAndEnforcedOnFreshDb() throws Exception {
        try (HikariDataSource ds = (HikariDataSource) new SqliteConfig().dataSource(
                tempDir.resolve("fk.db").toString(), 2)) {
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            assertThat(jdbc.queryForObject("PRAGMA foreign_keys", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForList("PRAGMA foreign_key_list(orders)")).isNotEmpty();
            assertThat(jdbc.queryForList("PRAGMA foreign_key_list(backtest_result_detail)")).isNotEmpty();

            assertThatThrownBy(() -> jdbc.update(
                    "INSERT INTO orders(order_id,account_id,symbol,side,order_type,price,qty,status) "
                            + "VALUES(9001,'default','999999.SZ','BUY','LIMIT','10',100,'NEW')"))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update(
                    "INSERT INTO backtest_result_detail(run_id,summary_json,equity_json,trades_json,bars_json) "
                            + "VALUES(888,'{}','[]','[]','[]')"))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void controllersValidateInputsAndCancelResolvesSymbolById() {
        TradingRuntimeService runtime = mock(TradingRuntimeService.class);
        OrderController orderCtrl = new OrderController(runtime);

        // price 负值 / 限价空 price -> 400（IllegalArgumentException）
        assertThatThrownBy(() -> orderCtrl.submit(new OrderController.SubmitOrderRequest(
                null, "600519.SH", "BUY", "LIMIT", new BigDecimal("-1"), 100L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> orderCtrl.submit(new OrderController.SubmitOrderRequest(
                null, "600519.SH", "BUY", "LIMIT", null, 100L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> orderCtrl.submit(new OrderController.SubmitOrderRequest(
                null, "600519.SH", "BUY", "BOGUS", BigDecimal.TEN, 100L)))
                .isInstanceOf(IllegalArgumentException.class);

        // 撤单无 symbol：走 resolveOrderSymbol 精确定位而非 listOrders(...,500)
        when(runtime.resolveOrderSymbol(12345L)).thenReturn("00700.HK");
        when(runtime.cancelOrder(eq("00700.HK"), eq(12345L))).thenReturn(CommandResult.ok());
        Map<String, Object> res = orderCtrl.cancel(12345L, null);
        assertThat(res.get("success")).isEqualTo(true);
        verify(runtime).cancelOrder("00700.HK", 12345L);
        verify(runtime, never()).listOrders(any(), any(), anyInt());

        when(runtime.resolveOrderSymbol(99999L)).thenReturn(null);
        assertThatThrownBy(() -> orderCtrl.cancel(99999L, " ")).isInstanceOf(IllegalArgumentException.class);

        // JournalController 非法日期（含 2 月 30 日严格拒绝）-> IllegalArgumentException（映射 HTTP 400）
        JournalController journalCtrl = new JournalController(
                mock(JournalService.class), mock(DailyReviewService.class));
        assertThatThrownBy(() -> journalCtrl.previewDaily("not-a-date")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> journalCtrl.saveDaily("2026-02-30")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> journalCtrl.exportDaily("2026-13-01")).isInstanceOf(IllegalArgumentException.class);

        // MarketController 缺失/null symbol 不得变成 "null" 字符串继续处理
        TradingRuntimeService mRuntime = mock(TradingRuntimeService.class);
        MarketController marketCtrl = new MarketController(
                mock(InstrumentCatalog.class), mock(QuoteHub.class), mock(MarketGateway.class), mRuntime, List.<MarketRule>of());
        assertThatThrownBy(() -> marketCtrl.updateWatchlist(Map.of("inWatchlist", true)))
                .isInstanceOf(IllegalArgumentException.class);
        Map<String, Object> nullSymbolBody = new java.util.HashMap<>();
        nullSymbolBody.put("symbol", null);
        assertThatThrownBy(() -> marketCtrl.updateWatchlist(nullSymbolBody)).isInstanceOf(IllegalArgumentException.class);
        verify(mRuntime, never()).updateWatchlist(anyString(), anyBoolean());

        // BacktestService 组合数 >64 直接报错，且在校验通过前不拉历史数据
        DataSource dsMock = mock(DataSource.class);
        KlineHistoryService klineMock = mock(KlineHistoryService.class);
        BacktestService btService = new BacktestService(
                dsMock, mock(InstrumentCatalog.class), mock(TradingRuntimeService.class), klineMock,
                mock(BacktestEngine.class), mock(BacktestHistoryRepository.class),
                List.of(new CnAShareRule()), List.of());
        try {
            Map<String, List<Object>> grid = Map.of(
                    "fast", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10),
                    "slow", List.of(11, 12, 13, 14, 15, 16, 17, 18, 19, 20));
            BacktestModels.OptimizeRequest req = new BacktestModels.OptimizeRequest(
                    "600519.SH", "1d", "MA_CROSS", null, null, BigDecimal.ONE, null, grid);
            assertThatThrownBy(() -> btService.optimize(req))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("超过单次寻优上限");
            verifyNoInteractions(klineMock);
        } finally {
            btService.shutdown();
        }
    }
}
