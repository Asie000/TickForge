package com.tickforge.market.rule;

public record OrderCheckResult(boolean allowed, String reason) {
    private static final OrderCheckResult OK = new OrderCheckResult(true, null);

    public static OrderCheckResult ok() {
        return OK;
    }

    public static OrderCheckResult reject(String reason) {
        return new OrderCheckResult(false, reason);
    }
}
