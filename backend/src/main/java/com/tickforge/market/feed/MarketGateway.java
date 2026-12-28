package com.tickforge.market.feed;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.market.calendar.MarketCalendar;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 多市场行情网关：按模式（MOCK / LIVE）定时产出 MarketTick。
 * LIVE 模式源优先级：腾讯 -> 东财 -> 新浪（仅 A 股）；
 * 每个源独立做超时隔离、连续失败指数退避冷却、最小请求间隔限流；
 * 全部源失败时对仍无数据的标的可启用本地 Mock 兜底并打上 MOCK_FALLBACK 标识，前端绝不受阻。
 */
@Service
public class MarketGateway {

    public enum FeedMode {MOCK, LIVE}

    public static final class SourceHealth {
        public volatile int consecutiveFailures = 0;
        public volatile long cooldownUntilMs = 0L;
        public volatile long lastSuccessMs = 0L;
        public volatile String lastError;
        public volatile long totalRequests = 0L;
        public volatile long totalSuccess = 0L;
    }

    private final MockMarketFeed mockFeed;
    private final TencentQuoteAdapter tencent;
    private final EastMoneyQuoteAdapter eastMoney;
    private final SinaQuoteAdapter sina;
    private final MarketCalendar calendar;

    private final List<Consumer<MarketTick>> tickConsumers = new CopyOnWriteArrayList<>();
    private final Map<String, MarketTick> lastTicks = new ConcurrentHashMap<>();
    private final Map<String, SourceHealth> sourceHealth = new ConcurrentHashMap<>();
    private final Map<String, Long> lastSourceCallMs = new ConcurrentHashMap<>();

    private final ScheduledExecutorService scheduler;
    private volatile FeedMode mode;
    private volatile boolean running = false;
    private volatile long lastPollDoneMs = 0L;

    private final long mockIntervalMs;
    private final long liveIntervalMs;
    private final boolean liveMockFallback;
    private volatile java.util.function.Supplier<List<Instrument>> instrumentSupplier = List::of;

    public MarketGateway(
            MockMarketFeed mockFeed,
            TencentQuoteAdapter tencent,
            EastMoneyQuoteAdapter eastMoney,
            SinaQuoteAdapter sina,
            MarketCalendar calendar,
            @Value("${tickforge.market.feed-mode:MOCK}") String initialMode,
            @Value("${tickforge.market.mock-interval-ms:500}") long mockIntervalMs,
            @Value("${tickforge.market.live-interval-ms:1500}") long liveIntervalMs,
            @Value("${tickforge.market.live-mock-fallback:true}") boolean liveMockFallback
    ) {
        this.mockFeed = mockFeed;
        this.tencent = tencent;
        this.eastMoney = eastMoney;
        this.sina = sina;
        this.calendar = calendar;
        this.mode = "LIVE".equalsIgnoreCase(initialMode) ? FeedMode.LIVE : FeedMode.MOCK;
        this.mockIntervalMs = mockIntervalMs;
        this.liveIntervalMs = liveIntervalMs;
        this.liveMockFallback = liveMockFallback;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tickforge-market-gateway");
            t.setDaemon(false);
            return t;
        });
        for (String src : List.of("TENCENT", "EASTMONEY", "SINA")) {
            sourceHealth.put(src, new SourceHealth());
        }
    }

    public void setInstrumentSupplier(java.util.function.Supplier<List<Instrument>> supplier) {
        this.instrumentSupplier = supplier;
    }

    public void start() {
        if (running) {
            return;
        }
        running = true;
        scheduler.scheduleWithFixedDelay(this::pollLoopSafe, 0, 150, TimeUnit.MILLISECONDS);
    }

    public void addTickConsumer(Consumer<MarketTick> consumer) {
        tickConsumers.add(consumer);
    }

    public FeedMode getMode() {
        return mode;
    }

    public void setMode(FeedMode newMode) {
        this.mode = newMode;
        // 立即触发一次轮询，减少切换感知延迟
        lastPollDoneMs = 0L;
    }

    public Map<String, MarketTick> lastTicks() {
        return Map.copyOf(lastTicks);
    }

    public MarketTick lastTick(String symbol) {
        return lastTicks.get(symbol);
    }

    public long lastPollDoneMs() {
        return lastPollDoneMs;
    }

    private void pollLoopSafe() {
        try {
            if (!running) {
                return;
            }
            long now = System.currentTimeMillis();
            long interval = mode == FeedMode.MOCK ? mockIntervalMs : liveIntervalMs;
            if (now - lastPollDoneMs < interval) {
                return;
            }
            lastPollDoneMs = now;
            List<Instrument> targets = instrumentSupplier.get();
            if (targets == null || targets.isEmpty()) {
                return;
            }
            if (mode == FeedMode.MOCK) {
                for (MarketTick tick : mockFeed.nextTicks(targets)) {
                    emit(tick);
                }
            } else {
                pollLive(targets);
            }
        } catch (Throwable t) {
            // 任何轮询异常都吞在调度层，保证调度线程永不死
            t.printStackTrace(System.err);
        }
    }

    private void pollLive(List<Instrument> targets) {
        Map<String, MarketTick> collected = new LinkedHashMap<>();

        // 1. 腾讯主源（全市场）
        if (isSourceAvailable(tencent.name(), System.currentTimeMillis())) {
            tryFetch(tencent, targets, collected);
        }
        // 2. 东财备源补齐腾讯未返回的标的
        List<Instrument> remaining = targets.stream()
                .filter(i -> !collected.containsKey(i.symbol())).toList();
        if (!remaining.isEmpty() && isSourceAvailable(eastMoney.name(), System.currentTimeMillis())) {
            tryFetch(eastMoney, remaining, collected);
            remaining = targets.stream()
                    .filter(i -> !collected.containsKey(i.symbol())).toList();
        }
        // 3. 新浪兜底 A 股 / ETF
        List<Instrument> cnRemaining = remaining.stream()
                .filter(i -> i.market() == Market.CN_A || i.market() == Market.CN_ETF).toList();
        if (!cnRemaining.isEmpty() && isSourceAvailable(sina.name(), System.currentTimeMillis())) {
            tryFetch(sina, cnRemaining, collected);
        }

        for (MarketTick tick : collected.values()) {
            mockFeed.anchorFromExternal(tick.symbol(), tick.lastPriceFixed());
            emit(tick);
        }

        // 4. 仍未拿到的标的：开启 Mock 兜底则模拟（标记来源 MOCK_FALLBACK），否则标记陈旧
        List<Instrument> missing = targets.stream()
                .filter(i -> !collected.containsKey(i.symbol())).toList();
        if (!missing.isEmpty()) {
            for (Instrument ins : missing) {
                if (liveMockFallback) {
                    MarketTick mockTick = mockFeed.nextTick(ins);
                    emit(new MarketTick(
                            mockTick.symbol(), mockTick.name(), mockTick.market(), mockTick.lastPriceFixed(),
                            mockTick.prevCloseFixed(), mockTick.openPriceFixed(), mockTick.highPriceFixed(),
                            mockTick.lowPriceFixed(), mockTick.cumulativeVolume(), mockTick.turnover(),
                            mockTick.bids(), mockTick.asks(), "MOCK_FALLBACK", mockTick.timestampMs(), false));
                } else {
                    MarketTick prev = lastTicks.get(ins.symbol());
                    if (prev != null) {
                        emit(new MarketTick(prev.symbol(), prev.name(), prev.market(), prev.lastPriceFixed(),
                                prev.prevCloseFixed(), prev.openPriceFixed(), prev.highPriceFixed(), prev.lowPriceFixed(),
                                prev.cumulativeVolume(), prev.turnover(), prev.bids(), prev.asks(),
                                prev.source(), prev.timestampMs(), true));
                    }
                }
            }
        }
    }

    private void tryFetch(MarketFeedAdapter adapter, List<Instrument> group, Map<String, MarketTick> collected) {
        SourceHealth health = sourceHealth.get(adapter.name());
        health.totalRequests++;
        try {
            List<MarketTick> ticks = adapter.fetch(group);
            long now = System.currentTimeMillis();
            lastSourceCallMs.put(adapter.name(), now);
            if (ticks != null && !ticks.isEmpty()) {
                for (MarketTick t : ticks) {
                    collected.putIfAbsent(t.symbol(), t);
                }
                health.consecutiveFailures = 0;
                health.lastError = null;
                health.lastSuccessMs = now;
                health.cooldownUntilMs = 0L;
                health.totalSuccess++;
            } else {
                recordFailure(health, "EMPTY_RESPONSE");
            }
        } catch (Exception e) {
            recordFailure(health, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private void recordFailure(SourceHealth health, String error) {
        health.consecutiveFailures++;
        health.lastError = error;
        long backoffMs = Math.min(120_000L, 5_000L * (1L << Math.min(health.consecutiveFailures - 1, 5)));
        health.cooldownUntilMs = System.currentTimeMillis() + backoffMs;
    }

    private boolean isSourceAvailable(String source, long now) {
        SourceHealth h = sourceHealth.get(source);
        if (now < h.cooldownUntilMs) {
            return false;
        }
        Long lastCall = lastSourceCallMs.get(source);
        return lastCall == null || now - lastCall >= 600L; // 源级最小请求间隔限流
    }

    private void emit(MarketTick tick) {
        lastTicks.put(tick.symbol(), tick);
        for (Consumer<MarketTick> consumer : tickConsumers) {
            try {
                consumer.accept(tick);
            } catch (Exception ignored) {
                // 单个消费者故障不影响其余扇出
            }
        }
    }

    public Map<String, Object> statusSnapshot() {
        Map<String, Object> out = new HashMap<>();
        out.put("mode", mode.name());
        out.put("running", running);
        out.put("lastPollDoneMs", lastPollDoneMs);
        List<Map<String, Object>> sources = new ArrayList<>();
        for (Map.Entry<String, SourceHealth> e : sourceHealth.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("source", e.getKey());
            m.put("healthy", e.getValue().consecutiveFailures == 0);
            m.put("consecutiveFailures", e.getValue().consecutiveFailures);
            m.put("cooldownUntilMs", e.getValue().cooldownUntilMs);
            m.put("lastSuccessMs", e.getValue().lastSuccessMs);
            m.put("lastError", e.getValue().lastError);
            m.put("totalRequests", e.getValue().totalRequests);
            m.put("totalSuccess", e.getValue().totalSuccess);
            sources.add(m);
        }
        out.put("sources", sources);
        Map<String, Object> sessions = new LinkedHashMap<>();
        for (Market m : Market.values()) {
            sessions.put(m.name(), calendar.evaluateNow(m));
        }
        out.put("sessions", sessions);
        return out;
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        scheduler.shutdownNow();
    }
}
