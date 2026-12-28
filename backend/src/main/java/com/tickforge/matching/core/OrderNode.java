package com.tickforge.matching.core;

import com.tickforge.domain.OrderStatus;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.Side;

public final class OrderNode {
    public final long orderId;
    public final String accountId;
    public final String symbol;
    public final Side side;
    public final OrderType orderType;
    public final long priceFixed;
    public final long originalQty;
    public final boolean bot;
    public final long sequence;

    public long remainingQty;
    public OrderStatus status;

    // 双向链表指针与所属价位层，用于 O(1) 撤单摘除
    OrderNode prev;
    OrderNode next;
    PriceLevel parentLevel;

    public OrderNode(
            long orderId,
            String accountId,
            String symbol,
            Side side,
            OrderType orderType,
            long priceFixed,
            long qty,
            boolean bot,
            long sequence
    ) {
        this.orderId = orderId;
        this.accountId = accountId;
        this.symbol = symbol;
        this.side = side;
        this.orderType = orderType;
        this.priceFixed = priceFixed;
        this.originalQty = qty;
        this.remainingQty = qty;
        this.bot = bot;
        this.sequence = sequence;
        this.status = OrderStatus.PENDING_NEW;
    }
}
