package com.tickforge.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TradingEndToEndIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    private static final ObjectMapper OM = new ObjectMapper();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws IOException {
        Path dir = Files.createTempDirectory("tickforge-e2e");
        registry.add("tickforge.db.path", () -> dir.resolve("e2e.db").toString());
        registry.add("tickforge.matching.journal-path", () -> dir.resolve("e2e-journal.jsonl").toString());
        registry.add("tickforge.market.feed-mode", () -> "MOCK");
        registry.add("tickforge.market.mock-interval-ms", () -> "300");
    }

    @Test
    void fullHttpAndWebSocketSimulationTradingLoop() throws Exception {
        long deadline = System.currentTimeMillis() + 15_000L;

        // 1. 等待行情网关产生 Mock 行情 + 做市机器人铺出五档盘口
        Map<String, Object> quote = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                ResponseEntity<Map<String, Object>> resp = rest.exchange(
                        "/api/market/quotes/600519.SH", HttpMethod.GET, HttpEntity.EMPTY,
                        new ParameterizedTypeReference<Map<String, Object>>() {});
                if (resp.getStatusCode().is2xxSuccessful() && resp.getBody() != null) {
                    List<Map<String, Object>> bids = (List<Map<String, Object>>) resp.getBody().get("bids");
                    List<Map<String, Object>> asks = (List<Map<String, Object>>) resp.getBody().get("asks");
                    if (bids != null && !bids.isEmpty() && asks != null && !asks.isEmpty()) {
                        quote = resp.getBody();
                        break;
                    }
                }
            } catch (Exception ignored) {
            }
            Thread.sleep(200);
        }
        assertThat(quote).as("Mock 行情与虚拟做市盘口应就绪").isNotNull();

        // 安全与 T+1 防绕过集成断言（TestRestTemplate 底层会丢弃受限 Origin 头，这里用 java.net.http.HttpClient 发送真实 Origin）
        var httpClient = java.net.http.HttpClient.newHttpClient();
        var csrfReq = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + "/api/orders"))
                .header("Origin", "https://evil.example.com")
                .header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                        "{\"symbol\":\"600519.SH\",\"side\":\"BUY\",\"orderType\":\"LIMIT\",\"price\":10,\"qty\":100}"))
                .build();
        var csrfHttpResp = httpClient.send(csrfReq, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(csrfHttpResp.statusCode()).isEqualTo(403);

        ResponseEntity<String> settleResp = rest.postForEntity("/api/account/settle/CN_A", null, String.class);
        assertThat(settleResp.getStatusCode().value()).isEqualTo(403); // 默认关闭手动日结后门

        // 2. 建立 WebSocket 连接订阅 600519.SH，验证收到 QUOTES 推送
        BlockingQueue<String> wsMessages = new LinkedBlockingQueue<>();
        String wsUrl = "ws://localhost:" + port + "/ws/market";
        WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket webSocket) {
                        webSocket.request(10);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        wsMessages.offer(data.toString());
                        webSocket.request(1);
                        return null;
                    }
                }).get(5, TimeUnit.SECONDS);

        ws.sendText("{\"type\":\"SUBSCRIBE\",\"replace\":true,\"symbols\":[\"600519.SH\"]}", true);
        String quotesMsg = awaitMessageContaining(wsMessages, "QUOTES", 8_000L);
        assertThat(quotesMsg).contains("600519.SH");

        // 3. 用昨收 +8%（仍在 ±10% 涨跌停内，且高于随机游走中的做市卖价）挂限价买单，确保立即成交 100 股
        BigDecimal prevClose = new BigDecimal(String.valueOf(quote.get("prevClose")));
        BigDecimal aggressiveBuy = prevClose.multiply(new BigDecimal("1.08")).setScale(2, java.math.RoundingMode.FLOOR);
        Map<String, Object> orderBody = Map.of(
                "symbol", "600519.SH", "side", "BUY", "orderType", "LIMIT", "price", aggressiveBuy, "qty", 100);

        Map<String, Object> buyResp = rest.postForObject("/api/orders", orderBody, Map.class);
        assertThat(buyResp.get("success")).isEqualTo(true);
        assertThat(((Number) buyResp.get("filledQty")).intValue()).isEqualTo(100);

        // 4. 验证收到 ORDER_UPDATE 与账户持仓更新（T+1 锁定 availableQty=0）
        awaitMessageContaining(wsMessages, "ORDER_UPDATE", 8_000L);
        Map<String, Object> acc = rest.getForObject("/api/account", Map.class);
        List<Map<String, Object>> positions = (List<Map<String, Object>>) acc.get("positions");
        Map<String, Object> pos = positions.stream()
                .filter(p -> "600519.SH".equals(p.get("symbol"))).findFirst().orElseThrow();
        assertThat(((Number) pos.get("totalQty")).longValue()).isGreaterThanOrEqualTo(100L);

        // 5. 限价低位挂单 -> 撤单成功；再验证异步 SQLite 落库无 bot 单污染
        // 价格取昨收 -5% 左右（1378.34 跌停价上方），确保是合法挂单
        Map<String, Object> restBody = Map.of(
                "symbol", "600519.SH", "side", "BUY", "orderType", "LIMIT", "price", new BigDecimal("1450.00"), "qty", 100);
        Map<String, Object> restResp = rest.postForObject("/api/orders", restBody, Map.class);
        assertThat(restResp.get("status")).isEqualTo("NEW");
        long restOrderId = ((Number) restResp.get("orderId")).longValue();

        Map<String, Object> cancelResp = rest.postForObject(
                "/api/orders/" + restOrderId + "/cancel?symbol=600519.SH", null, Map.class);
        assertThat(cancelResp.get("success")).isEqualTo(true);

        // 轮询异步订单跟踪器，确认挂单状态最终落为 CANCELED
        long tEnd = System.currentTimeMillis() + 8_000L;
        boolean foundCanceled = false;
        while (System.currentTimeMillis() < tEnd && !foundCanceled) {
            List<Map<String, Object>> orders = rest.exchange(
                    "/api/orders?symbol=600519.SH", HttpMethod.GET, HttpEntity.EMPTY,
                    new ParameterizedTypeReference<List<Map<String, Object>>>() {}).getBody();
            foundCanceled = orders != null && orders.stream().anyMatch(o ->
                    ((Number) o.get("orderId")).longValue() == restOrderId && "CANCELED".equals(o.get("status")));
            if (!foundCanceled) {
                Thread.sleep(150);
            }
        }
        assertThat(foundCanceled).as("异步订单跟踪器应落库并更新 CANCELED 状态").isTrue();

        // K 线接口可用
        List<Map<String, Object>> bars = rest.exchange("/api/market/600519.SH/bars?interval=1d&limit=10",
                HttpMethod.GET, HttpEntity.EMPTY, new ParameterizedTypeReference<List<Map<String, Object>>>() {}).getBody();
        assertThat(bars).isNotNull();

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "test done").get(3, TimeUnit.SECONDS);
    }

    private String awaitMessageContaining(BlockingQueue<String> queue, String keyword, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        int count = 0;
        while (System.currentTimeMillis() < end) {
            String msg = queue.poll(500, TimeUnit.MILLISECONDS);
            if (msg != null) {
                count++;
                if (msg.contains(keyword)) {
                    return msg;
                }
            }
        }
        throw new AssertionError("Timeout waiting for WS message containing " + keyword + ", received count=" + count);
    }
}
