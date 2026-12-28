package com.tickforge.matching.event;

import com.tickforge.matching.core.MatchResult;
import com.tickforge.matching.core.OrderBook;

public record CommandResult(
        boolean success,
        String rejectReason,
        MatchResult matchResult,
        OrderBook.CancelResult cancelResult
) {
    public static CommandResult fromMatch(MatchResult matchResult) {
        boolean ok = matchResult.rejectReason() == null;
        return new CommandResult(ok, matchResult.rejectReason(), matchResult, null);
    }

    public static CommandResult fromCancel(OrderBook.CancelResult cancelResult) {
        return cancelResult != null
                ? new CommandResult(true, null, null, cancelResult)
                : new CommandResult(false, "ORDER_NOT_FOUND", null, null);
    }

    public static CommandResult ok() {
        return new CommandResult(true, null, null, null);
    }

    public static CommandResult rejected(String reason) {
        return new CommandResult(false, reason, null, null);
    }
}
