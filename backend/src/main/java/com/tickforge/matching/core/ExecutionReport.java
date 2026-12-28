package com.tickforge.matching.core;

public record ExecutionReport(
        long buyOrderId,
        long sellOrderId,
        String buyAccountId,
        String sellAccountId,
        boolean buyerBot,
        boolean sellerBot,
        String symbol,
        long priceFixed,
        long qty,
        long makerOrderId
) {
}
