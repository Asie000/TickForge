package com.tickforge.market.feed;

import com.tickforge.domain.Market;

import java.math.BigDecimal;
import java.util.List;

public record MarketTick(
        String symbol,
        String name,
        Market market,
        long lastPriceFixed,
        long prevCloseFixed,
        long openPriceFixed,
        long highPriceFixed,
        long lowPriceFixed,
        long cumulativeVolume,
        BigDecimal turnover,
        List<QuoteLevel> bids,
        List<QuoteLevel> asks,
        String source,
        long timestampMs,
        boolean stale
) {
    public BigDecimal lastPrice() {
        return BigDecimal.valueOf(lastPriceFixed, 4).stripTrailingZeros();
    }

    public BigDecimal prevClose() {
        return BigDecimal.valueOf(prevCloseFixed, 4).stripTrailingZeros();
    }

    public BigDecimal changePct() {
        if (prevCloseFixed <= 0) {
            return BigDecimal.ZERO;
        }
        return BigDecimal.valueOf((lastPriceFixed - prevCloseFixed) * 100.0 / prevCloseFixed)
                .setScale(2, java.math.RoundingMode.HALF_UP);
    }
}
