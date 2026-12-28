package com.tickforge.market.bar;

import com.tickforge.domain.PriceScale;
import com.tickforge.market.feed.MarketTick;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tick -> 1m / 5m / 1d 实时 K 线聚合（不可变快照写 ConcurrentHashMap，读线程无锁安全）
 */
@Component
public class RealTimeBarAggregator {

    public record BarKey(String symbol, String interval, String barTime) {
    }

    public record BarPoint(String symbol, String interval, String barTime,
                           BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close,
                           long volume) {
    }

    private static final DateTimeFormatter MIN_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:00");
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final List<String> INTERVALS = List.of("1m", "5m", "1d");
    private static final int MAX_BARS_PER_SERIES = 3000;

    private final Map<BarKey, BarPoint> bars = new ConcurrentHashMap<>();
    private final Map<String, Long> lastCumVolume = new ConcurrentHashMap<>();
    private final Map<String, ZoneId> marketZones = new ConcurrentHashMap<>();

    public void onTick(MarketTick tick) {
        ZoneId zone = marketZones.computeIfAbsent(tick.symbol(), k -> switch (tick.market()) {
            case CN_A, CN_ETF -> ZoneId.of("Asia/Shanghai");
            case HK -> ZoneId.of("Asia/Hong_Kong");
            case US -> ZoneId.of("America/New_York");
        });
        ZonedDateTime zt = Instant.ofEpochMilli(tick.timestampMs()).atZone(zone);
        long prevCum = lastCumVolume.getOrDefault(tick.symbol(), tick.cumulativeVolume());
        long deltaVol = tick.cumulativeVolume() >= prevCum ? tick.cumulativeVolume() - prevCum : tick.cumulativeVolume();
        lastCumVolume.put(tick.symbol(), tick.cumulativeVolume());

        for (String interval : INTERVALS) {
            String barTime = bucketTime(zt, interval);
            BarKey key = new BarKey(tick.symbol(), interval, barTime);
            bars.compute(key, (k, old) -> {
                if (old == null) {
                    BigDecimal open = PriceScale.toBigDecimal(tick.lastPriceFixed());
                    return new BarPoint(tick.symbol(), interval, barTime, open, open, open, open, deltaVol);
                }
                BigDecimal close = PriceScale.toBigDecimal(tick.lastPriceFixed());
                return new BarPoint(tick.symbol(), interval, barTime,
                        old.open(), old.high().max(close), old.low().min(close), close,
                        old.volume() + deltaVol);
            });
        }
        trimSeries(tick.symbol(), "1m");
        trimSeries(tick.symbol(), "5m");
    }

    public void upsertHistory(String symbol, String interval, List<BarPoint> history) {
        for (BarPoint p : history) {
            bars.merge(new BarKey(symbol, interval, p.barTime()), p, (old, incoming) -> {
                // 若内存已有当日正在实时聚合的 K 线，保留实时收盘价并合并最高/最低/成交量
                if (isTodayBar(incoming.barTime(), interval)) {
                    return new BarPoint(symbol, interval, incoming.barTime(),
                            incoming.open(), old.high().max(incoming.high()),
                            old.low().min(incoming.low()),
                            old.close(), Math.max(old.volume(), incoming.volume()));
                }
                return incoming;
            });
        }
    }

    private boolean isTodayBar(String barTime, String interval) {
        String today = java.time.LocalDate.now().toString();
        return barTime.startsWith(today);
    }

    public List<BarPoint> getBars(String symbol, String interval, int limit) {
        List<BarPoint> list = new ArrayList<>();
        for (BarPoint p : bars.values()) {
            if (p.symbol().equals(symbol) && p.interval().equals(interval)) {
                list.add(p);
            }
        }
        list.sort(Comparator.comparing(BarPoint::barTime));
        if (list.size() > limit) {
            return List.copyOf(list.subList(list.size() - limit, list.size()));
        }
        return list;
    }

    private void trimSeries(String symbol, String interval) {
        List<BarPoint> list = getBars(symbol, interval, Integer.MAX_VALUE);
        if (list.size() > MAX_BARS_PER_SERIES) {
            for (int i = 0; i < list.size() - MAX_BARS_PER_SERIES; i++) {
                BarPoint p = list.get(i);
                bars.remove(new BarKey(symbol, interval, p.barTime()));
            }
        }
    }

    private String bucketTime(ZonedDateTime zt, String interval) {
        return switch (interval) {
            case "1m" -> zt.withSecond(0).withNano(0).format(MIN_FMT);
            case "5m" -> zt.withMinute((zt.getMinute() / 5) * 5).withSecond(0).withNano(0).format(MIN_FMT);
            default -> zt.toLocalDate().format(DAY_FMT);
        };
    }
}
