package com.tickforge.matching.core;

import java.util.List;

public record BookSnapshot(
        String symbol,
        List<LevelQuote> bids,
        List<LevelQuote> asks,
        long lastTradePriceFixed
) {
    public record LevelQuote(long priceFixed, long totalVolume, int orderCount) {
    }
}
