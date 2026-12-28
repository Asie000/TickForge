package com.tickforge.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

public final class PriceScale {
    public static final int SCALE = 4;
    public static final long FACTOR = 10_000L;
    private static final BigDecimal FACTOR_BD = BigDecimal.valueOf(FACTOR);

    private PriceScale() {
    }

    public static long toFixed(BigDecimal price) {
        return price.multiply(FACTOR_BD).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    public static BigDecimal toBigDecimal(long fixedPrice) {
        return BigDecimal.valueOf(fixedPrice, SCALE);
    }

    public static BigDecimal calcAmount(long fixedPrice, long qty) {
        return toBigDecimal(fixedPrice).multiply(BigDecimal.valueOf(qty));
    }
}
