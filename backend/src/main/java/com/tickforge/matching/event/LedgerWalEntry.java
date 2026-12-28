package com.tickforge.matching.event;

import java.math.BigDecimal;
import java.util.List;

/**
 * 撮合结果状态增量日志（确定性重放，不依赖行情源与规则重算）：
 * 记录一条命令执行后账本余额/持仓差额、订单冻结预约表变化、订单簿挂单变化以及成交明细。
 */
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
public record LedgerWalEntry(
        long seq,
        long timestampMs,
        String commandKind,
        long orderId,
        String accountId,
        String symbol,
        String side,
        String orderType,
        long priceFixed,
        long qty,
        String orderStatus,
        String rejectReason,
        boolean resting,
        long canceledQty,
        List<TradeItem> trades,
        List<BalanceDelta> balanceDeltas,
        List<PositionDelta> positionDeltas,
        List<ReservationState> reservationUpserts,
        List<Long> reservationDeletes,
        List<RestingOrderState> restingUpserts,
        List<Long> restingRemovals
) {
    public record TradeItem(
            long buyOrderId,
            long sellOrderId,
            String buyAccountId,
            String sellAccountId,
            boolean buyerBot,
            boolean sellerBot,
            String symbol,
            long priceFixed,
            long qty,
            BigDecimal buyerFee,
            BigDecimal sellerFee
    ) {
    }

    public record BalanceDelta(
            String accountId,
            String currency,
            BigDecimal availableDelta,
            BigDecimal frozenDelta
    ) {
    }

    public record PositionDelta(
            String accountId,
            String symbol,
            long totalQtyDelta,
            long availableQtyDelta,
            long frozenQtyDelta,
            BigDecimal avgCostAfter,
            BigDecimal realizedPnlDelta
    ) {
    }

    public record ReservationState(
            long orderId,
            String accountId,
            String currency,
            String symbol,
            String side,
            BigDecimal remainingFrozenCash,
            long remainingFrozenQty,
            BigDecimal cumFilledAmount,
            long cumFilledQty,
            BigDecimal cumFeeCharged
    ) {
    }

    public record RestingOrderState(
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

    public LedgerWalEntry {
        trades = trades == null ? List.of() : trades;
        balanceDeltas = balanceDeltas == null ? List.of() : balanceDeltas;
        positionDeltas = positionDeltas == null ? List.of() : positionDeltas;
        reservationUpserts = reservationUpserts == null ? List.of() : reservationUpserts;
        reservationDeletes = reservationDeletes == null ? List.of() : reservationDeletes;
        restingUpserts = restingUpserts == null ? List.of() : restingUpserts;
        restingRemovals = restingRemovals == null ? List.of() : restingRemovals;
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isEmpty() {
        return trades.isEmpty()
                && balanceDeltas.isEmpty()
                && positionDeltas.isEmpty()
                && reservationUpserts.isEmpty()
                && reservationDeletes.isEmpty()
                && restingUpserts.isEmpty()
                && restingRemovals.isEmpty();
    }
}
