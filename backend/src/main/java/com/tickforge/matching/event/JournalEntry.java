package com.tickforge.matching.event;

import com.tickforge.domain.Market;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.Side;

public record JournalEntry(
        long journalSeq,
        CommandType type,
        long orderId,
        String accountId,
        String symbol,
        Side side,
        OrderType orderType,
        long priceFixed,
        long prevCloseFixed,
        long qty,
        boolean bot,
        Market market,
        long timestampMs
) {
}
