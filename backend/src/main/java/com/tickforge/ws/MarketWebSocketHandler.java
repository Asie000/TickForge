package com.tickforge.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tickforge.market.InstrumentCatalog;
import com.tickforge.market.QuoteHub;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 原生 WebSocket 行情与交易推送中心：
 * - 客户端 -> 服务端：{"type":"SUBSCRIBE","symbols":[...],"replace":true} / UNSUBSCRIBE / PING
 * - 服务端 -> 客户端：QUOTES（默认 4 帧/秒节流聚合）、ORDER_UPDATE、TRADE、PONG、SUBSCRIBED
 * 所有 sendMessage 收口到唯一 ws-sender 线程，杜绝多线程并发写同一 WebSocketSession。
 */
@Component
public class MarketWebSocketHandler extends TextWebSocketHandler {

    private static final long QUOTE_INTERVAL_MS = 250L;

    private final QuoteHub quoteHub;
    private final InstrumentCatalog catalog;
    private final ObjectMapper objectMapper;

    private static final int MAX_SUBSCRIPTIONS_PER_SESSION = 500;
    private static final int SEND_TIME_LIMIT_MS = 2_000;
    private static final int SEND_BUFFER_LIMIT_BYTES = 256 * 1024;

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, WebSocketSession> rawSessions = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> subscriptions = new ConcurrentHashMap<>();
    private final Map<String, BlockingQueue<String>> outboxes = new ConcurrentHashMap<>();
    private final BlockingQueue<String> notificationQueue = new LinkedBlockingQueue<>(50_000);

    private final ScheduledExecutorService sender = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tickforge-ws-sender");
        t.setDaemon(true);
        return t;
    });

    public MarketWebSocketHandler(QuoteHub quoteHub, InstrumentCatalog catalog, ObjectMapper objectMapper) {
        this.quoteHub = quoteHub;
        this.catalog = catalog;
        this.objectMapper = objectMapper;
        sender.scheduleWithFixedDelay(this::sendLoopSafe, 0, 50, TimeUnit.MILLISECONDS);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        String id = session.getId();
        // 用装饰器隔离慢客户端：发送超时 2 秒、发送缓冲上限 256KB，防止单个慢连接阻塞全局推送线程
        WebSocketSession guarded = new org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator(
                session, SEND_TIME_LIMIT_MS, SEND_BUFFER_LIMIT_BYTES);
        rawSessions.put(id, session);
        sessions.put(id, guarded);
        subscriptions.put(id, ConcurrentHashMap.newKeySet());
        subscriptions.get(id).addAll(catalog.watchlistSymbols()); // 默认推自选，前端可发 replace=true 覆盖
        outboxes.put(id, new LinkedBlockingQueue<>(10_000));
        enqueueDirect(id, mapOf("type", "CONNECTED", "defaultSubscriptions", new ArrayList<>(catalog.watchlistSymbols())));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        String id = session.getId();
        try {
            JsonNode node = objectMapper.readTree(message.getPayload());
            String type = node.path("type").asText("");
            switch (type) {
                case "SUBSCRIBE" -> {
                    Set<String> subs = subscriptions.computeIfAbsent(id, k -> ConcurrentHashMap.newKeySet());
                    boolean replace = node.path("replace").asBoolean(false);
                    if (replace) {
                        subs.clear();
                    }
                    List<String> added = new ArrayList<>();
                    for (JsonNode s : node.path("symbols")) {
                        if (subs.size() >= MAX_SUBSCRIPTIONS_PER_SESSION) break;
                        String sym = s.asText().toUpperCase(java.util.Locale.ROOT);
                        if (sym.isBlank() || sym.length() > 32) continue;
                        subs.add(sym);
                        added.add(sym);
                    }
                    enqueueDirect(id, mapOf("type", "SUBSCRIBED", "symbols", added));
                }
                case "UNSUBSCRIBE" -> {
                    Set<String> subs = subscriptions.computeIfAbsent(id, k -> ConcurrentHashMap.newKeySet());
                    for (JsonNode s : node.path("symbols")) {
                        subs.remove(s.asText().toUpperCase(java.util.Locale.ROOT));
                    }
                    enqueueDirect(id, mapOf("type", "UNSUBSCRIBED"));
                }
                case "PING" -> enqueueDirect(id, mapOf("type", "PONG", "ts", System.currentTimeMillis()));
                default -> { }
            }
        } catch (Exception e) {
            enqueueDirect(id, mapOf("type", "ERROR", "message", "Invalid JSON message"));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        removeSession(session.getId());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        removeSession(session.getId());
    }

    private void removeSession(String id) {
        sessions.remove(id);
        subscriptions.remove(id);
        outboxes.remove(id);
        WebSocketSession raw = rawSessions.remove(id);
        if (raw != null && raw.isOpen()) {
            try {
                raw.close(CloseStatus.SESSION_NOT_RELIABLE);
            } catch (Exception ignored) {
            }
        }
    }

    public void enqueueNotification(String type, Object payload) {
        try {
            String json = objectMapper.writeValueAsString(mapOf("type", type, "data", payload));
            notificationQueue.offer(json); // 非阻塞入队
        } catch (Exception ignored) {
        }
    }

    private void sendLoopSafe() {
        try {
            // 1. 交易/委托通知广播到所有在线会话的 outbox
            String note;
            int drained = 0;
            while ((note = notificationQueue.poll()) != null && drained++ < 500) {
                for (BlockingQueue<String> box : outboxes.values()) {
                    box.offer(note);
                }
            }

            long now = System.currentTimeMillis();
            boolean pushQuotes = now - lastQuotePushMs >= QUOTE_INTERVAL_MS;
            if (pushQuotes) {
                lastQuotePushMs = now;
            }

            for (Map.Entry<String, WebSocketSession> entry : sessions.entrySet()) {
                String id = entry.getKey();
                WebSocketSession session = entry.getValue();
                if (!session.isOpen()) {
                    removeSession(id);
                    continue;
                }
                if (pushQuotes) {
                    Set<String> subs = subscriptions.get(id);
                    if (subs != null && !subs.isEmpty()) {
                        List<String> symbols = subs.contains("*")
                                ? catalog.watchlistSymbols().stream().sorted().toList()
                                : subs.stream().sorted().toList();
                        List<QuoteHub.QuoteView> quotes = new ArrayList<>();
                        for (String sym : symbols) {
                            QuoteHub.QuoteView q = quoteHub.getQuote(sym);
                            if (q != null) {
                                quotes.add(q);
                            }
                        }
                        if (!quotes.isEmpty()) {
                            enqueueDirect(id, mapOf("type", "QUOTES", "data", quotes));
                        }
                    }
                }
                flushOutbox(session, id);
            }
        } catch (Throwable ignored) {
            // 发送调度循环自身永不退出
        }
    }

    private volatile long lastQuotePushMs = 0L;

    private void flushOutbox(WebSocketSession session, String id) {
        BlockingQueue<String> box = outboxes.get(id);
        if (box == null) {
            return;
        }
        int count = 0;
        String msg;
        while (count++ < 200 && (msg = box.poll()) != null) {
            try {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(msg)); // ConcurrentWebSocketSessionDecorator 自带线程安全与超时保护
                }
            } catch (IOException | IllegalStateException e) {
                removeSession(id);
                return;
            }
        }
    }

    private void enqueueDirect(String sessionId, Object payload) {
        BlockingQueue<String> box = outboxes.get(sessionId);
        if (box != null) {
            try {
                box.offer(objectMapper.writeValueAsString(payload));
            } catch (Exception ignored) {
            }
        }
    }

    private Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    @PreDestroy
    public void shutdown() {
        sender.shutdownNow();
    }
}
