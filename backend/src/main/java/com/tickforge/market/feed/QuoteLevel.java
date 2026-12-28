package com.tickforge.market.feed;

import java.math.BigDecimal;

public record QuoteLevel(long priceFixed, long quantity) {
    public BigDecimal price() {
        return BigDecimal.valueOf(priceFixed, 4).stripTrailingZeros();
    }
}
