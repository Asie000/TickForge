package com.tickforge.market;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.PriceScale;
import com.tickforge.market.calendar.MarketCalendar;
import com.tickforge.market.feed.MarketTick;
import com.tickforge.market.feed.QuoteLevel;
import com.tickforge.matching.core.BookSnapshot;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 统一行情视图缓存：外部最新价/涨跌幅 + 内部撮合簿（含做市深度与用户挂单）五档 + 交易时段状态。
 */
@Component
public class QuoteHub {

    public record LevelView(BigDecimal price, long volume, int orderCount) {
    }

    public record QuoteView(
            String symbol,
            String name,
            String market,
            String currency,
            BigDecimal last,
            BigDecimal changePct,
            BigDecimal prevClose,
            BigDecimal open,
            BigDecimal high,
            BigDecimal low,
            long volume,
            BigDecimal turnover,
            String source,
            boolean stale,
            long timestampMs,
            String marketStatus,
            List<LevelView> bids,
            List<LevelView> asks
    ) {
    }

    private final Map<String, MarketTick> externalTicks = new ConcurrentHashMap<>();
    private final Map<String, BookSnapshot> internalBooks = new ConcurrentHashMap<>();
    private final MarketCalendar calendar;

    public QuoteHub(MarketCalendar calendar) {
        this.calendar = calendar;
    }

    public void onExternalTick(MarketTick tick) {
        externalTicks.put(tick.symbol(), tick);
    }

    public void onInternalBook(BookSnapshot snapshot) {
        if (snapshot != null) {
            internalBooks.put(snapshot.symbol(), snapshot);
        }
    }

    public MarketTick externalTick(String symbol) {
        return externalTicks.get(symbol);
    }

    public long prevCloseFixed(String symbol) {
        MarketTick t = externalTicks.get(symbol);
        return t != null ? t.prevCloseFixed() : 0L;
    }

    public long lastPriceFixed(String symbol) {
        MarketTick t = externalTicks.get(symbol);
        if (t != null && t.lastPriceFixed() > 0) {
            return t.lastPriceFixed();
        }
        BookSnapshot b = internalBooks.get(symbol);
        return b != null ? b.lastTradePriceFixed() : 0L;
    }

    public QuoteView getQuote(String symbol) {
        Instrument ins = null;
        MarketTick t = externalTicks.get(symbol);
        if (t != null) {
            String marketStatus = calendar.evaluateNow(t.market()).status();
            List<LevelView> bids = internalBookLevels(internalBooks.get(symbol), true, t.bids());
            List<LevelView> asks = internalBookLevels(internalBooks.get(symbol), false, t.asks());
            return new QuoteView(
                    symbol,
                    t.name(),
                    t.market().name(),
                    currencyOf(t.market()),
                    PriceScale.toBigDecimal(t.lastPriceFixed()).stripTrailingZeros(),
                    t.changePct(),
                    PriceScale.toBigDecimal(t.prevCloseFixed()).stripTrailingZeros(),
                    PriceScale.toBigDecimal(t.openPriceFixed()).stripTrailingZeros(),
                    PriceScale.toBigDecimal(t.highPriceFixed()).stripTrailingZeros(),
                    PriceScale.toBigDecimal(t.lowPriceFixed()).stripTrailingZeros(),
                    t.cumulativeVolume(),
                    t.turnover(),
                    t.source(),
                    t.stale(),
                    t.timestampMs(),
                    marketStatus,
                    bids,
                    asks
            );
        }
        BookSnapshot b = internalBooks.get(symbol);
        if (b != null) {
            return new QuoteView(symbol, symbol, "", "", null, BigDecimal.ZERO, null, null, null, null,
                    0L, BigDecimal.ZERO, "INTERNAL", false, System.currentTimeMillis(), "UNKNOWN",
                    internalBookLevels(b, true, List.of()), internalBookLevels(b, false, List.of()));
        }
        return null;
    }

    private List<LevelView> internalBookLevels(BookSnapshot snap, boolean isBid, List<QuoteLevel> fallback) {
        if (snap == null) {
            return fallback.stream()
                    .limit(5)
                    .map(q -> new LevelView(PriceScale.toBigDecimal(q.priceFixed()), q.quantity(), 0))
                    .toList();
        }
        List<BookSnapshot.LevelQuote> src = isBid ? snap.bids() : snap.asks();
        return src.stream()
                .limit(5)
                .map(q -> new LevelView(PriceScale.toBigDecimal(q.priceFixed()), q.totalVolume(), q.orderCount()))
                .toList();
    }

    private String currencyOf(com.tickforge.domain.Market market) {
        return switch (market) {
            case CN_A, CN_ETF -> "CNY";
            case HK -> "HKD";
            case US -> "USD";
        };
    }
}
