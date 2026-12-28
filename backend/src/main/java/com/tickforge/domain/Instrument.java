package com.tickforge.domain;

public record Instrument(
        String symbol,
        String name,
        Market market,
        String currency,
        long lotSize,
        int tickScale,
        int tPlus
) {
}
