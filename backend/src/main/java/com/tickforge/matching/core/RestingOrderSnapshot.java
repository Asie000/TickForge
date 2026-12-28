package com.tickforge.matching.core;

public record RestingOrderSnapshot(
        long orderId,
        String accountId,
        String symbol,
        String side,
        String orderType,
        long priceFixed,
        long originalQty,
        long remainingQty,
        String status,
        boolean bot
) {
}
