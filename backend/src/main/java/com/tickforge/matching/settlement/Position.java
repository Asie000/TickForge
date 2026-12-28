package com.tickforge.matching.settlement;

import java.math.BigDecimal;

public record Position(
        String accountId,
        String symbol,
        long totalQty,
        long availableQty,
        long frozenQty,
        BigDecimal avgCost,
        BigDecimal realizedPnl
) {
}
