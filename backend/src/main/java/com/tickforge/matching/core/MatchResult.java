package com.tickforge.matching.core;

import com.tickforge.domain.OrderStatus;

import java.util.List;

public record MatchResult(
        long orderId,
        OrderStatus finalStatus,
        boolean resting,
        long canceledQty,
        List<ExecutionReport> trades,
        List<Long> filledMakerOrderIds,
        String rejectReason
) {
    public static MatchResult rejected(long orderId, String reason) {
        return new MatchResult(orderId, OrderStatus.REJECTED, false, 0L, List.of(), List.of(), reason);
    }
}
