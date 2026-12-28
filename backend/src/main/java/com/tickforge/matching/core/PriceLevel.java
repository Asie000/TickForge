package com.tickforge.matching.core;

public final class PriceLevel {
    public final long priceFixed;
    private OrderNode head;
    private OrderNode tail;
    private long totalVolume;
    private int orderCount;

    public PriceLevel(long priceFixed) {
        this.priceFixed = priceFixed;
    }

    public void addLast(OrderNode node) {
        node.parentLevel = this;
        node.prev = tail;
        node.next = null;
        if (tail != null) {
            tail.next = node;
        } else {
            head = node;
        }
        tail = node;
        totalVolume += node.remainingQty;
        orderCount++;
    }

    public void remove(OrderNode node) {
        if (node.parentLevel != this) {
            throw new IllegalStateException("OrderNode does not belong to PriceLevel " + priceFixed);
        }
        if (node.prev != null) {
            node.prev.next = node.next;
        } else {
            head = node.next;
        }
        if (node.next != null) {
            node.next.prev = node.prev;
        } else {
            tail = node.prev;
        }
        node.prev = null;
        node.next = null;
        node.parentLevel = null;
        totalVolume -= node.remainingQty;
        orderCount--;
    }

    public void reduceVolume(long filledQty) {
        totalVolume -= filledQty;
    }

    public OrderNode peekFirst() {
        return head;
    }

    public boolean isEmpty() {
        return head == null;
    }

    public long totalVolume() {
        return totalVolume;
    }

    public int orderCount() {
        return orderCount;
    }
}
