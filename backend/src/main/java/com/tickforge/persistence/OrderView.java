package com.tickforge.persistence;

import java.math.BigDecimal;

public record OrderView(
        long orderId,
        String accountId,
        String symbol,
        String side,
        String orderType,
        BigDecimal price,
        long qty,
        long filledQty,
        BigDecimal avgFillPrice,
        String status,
        String rejectReason,
        int isBot,
        long createdAtMs,
        long updatedAtMs,
        BigDecimal filledAmount
) {
    public OrderView(
            long orderId, String accountId, String symbol, String side, String orderType, BigDecimal price,
            long qty, long filledQty, BigDecimal avgFillPrice, String status, String rejectReason, int isBot,
            long createdAtMs, long updatedAtMs
    ) {
        this(orderId, accountId, symbol, side, orderType, price, qty, filledQty, avgFillPrice, status, rejectReason,
                isBot, createdAtMs, updatedAtMs,
                avgFillPrice != null ? avgFillPrice.multiply(BigDecimal.valueOf(filledQty)) : BigDecimal.ZERO);
    }
}
