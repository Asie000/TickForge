package com.tickforge.matching.event;

import com.tickforge.domain.OrderStatus;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.Side;
import com.tickforge.matching.core.BookSnapshot;
import com.tickforge.matching.core.ExecutionReport;
import com.tickforge.matching.core.OrderBook;
import com.tickforge.matching.settlement.TradeSettlement;

import java.util.List;

/**
 * 撮合内核向外发出的不可变事件（由监听器拷贝/入队后立即脱离撮合线程处理）
 */
public record EngineEvent(
        String kind, // ORDER_SUBMIT / ORDER_CANCEL / MM_SYNC
        long timestampMs,
        String symbol,
        long orderId,
        String accountId,
        Side side,
        OrderType orderType,
        long priceFixed,
        long qty,
        OrderStatus orderStatus,
        String rejectReason,
        boolean resting,
        long canceledQty,
        List<ExecutionReport> trades,
        List<TradeSettlement> settlements,
        OrderBook.CancelResult cancelResult,
        BookSnapshot bookSnapshot,
        long walSeq
) {
    public EngineEvent(
            String kind, long timestampMs, String symbol, long orderId, String accountId,
            Side side, OrderType orderType, long priceFixed, long qty, OrderStatus orderStatus,
            String rejectReason, boolean resting, long canceledQty,
            List<ExecutionReport> trades, List<TradeSettlement> settlements,
            OrderBook.CancelResult cancelResult, BookSnapshot bookSnapshot
    ) {
        this(kind, timestampMs, symbol, orderId, accountId, side, orderType, priceFixed, qty, orderStatus,
                rejectReason, resting, canceledQty, trades, settlements, cancelResult, bookSnapshot, 0L);
    }

    public EngineEvent withWalSeq(long seq) {
        return new EngineEvent(kind, timestampMs, symbol, orderId, accountId, side, orderType, priceFixed, qty,
                orderStatus, rejectReason, resting, canceledQty, trades, settlements, cancelResult, bookSnapshot, seq);
    }

    public boolean hasTrades() {
        return trades != null && !trades.isEmpty();
    }
}
