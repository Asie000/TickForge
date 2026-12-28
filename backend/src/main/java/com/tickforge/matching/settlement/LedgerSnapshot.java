package com.tickforge.matching.settlement;

import com.tickforge.matching.core.RestingOrderSnapshot;
import com.tickforge.matching.event.LedgerWalEntry;

import java.util.List;
import java.util.Map;

public record LedgerSnapshot(
        List<AccountBalance> balances,
        List<Position> positions,
        long timestampMs,
        long appliedWalSeq,
        List<LedgerWalEntry.ReservationState> reservations,
        List<RestingOrderSnapshot> restingOrders,
        Map<String, Long> lastTradePriceBySymbol
) {
    public LedgerSnapshot(List<AccountBalance> balances, List<Position> positions, long timestampMs,
                          long appliedWalSeq, List<LedgerWalEntry.ReservationState> reservations,
                          List<RestingOrderSnapshot> restingOrders) {
        this(balances, positions, timestampMs, appliedWalSeq, reservations, restingOrders, Map.of());
    }
}
