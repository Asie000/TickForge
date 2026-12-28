package com.tickforge.matching.event;

import com.tickforge.domain.Market;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.Side;
import com.tickforge.market.feed.MarketTick;
import com.tickforge.matching.core.BookSnapshot;
import com.tickforge.matching.settlement.LedgerSnapshot;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Disruptor RingBuffer 预分配复用事件，每次发布前必须调用 clear() 避免残留字段污染
 */
public final class MatchingCommandEvent {
    public CommandType type;
    public long orderId;
    public String accountId;
    public String symbol;
    public Side side;
    public OrderType orderType;
    public long priceFixed;
    public long prevCloseFixed;
    public long qty;
    public boolean bot;
    public Market market;
    public long timestampMs;
    public boolean skipJournal;
    public int mmDepthLevels;
    public MarketTick externalTick;
    public LedgerSnapshot snapshot;
    public long baseWalSeq;
    public CompletableFuture<Integer> intFuture;
    public CompletableFuture<List<EngineEvent>> replayEventsFuture;
    public CompletableFuture<LedgerSnapshot> ledgerFuture;
    public CompletableFuture<CommandResult> future;
    public CompletableFuture<BookSnapshot> snapshotFuture;

    public void clear() {
        this.type = null;
        this.orderId = 0L;
        this.accountId = null;
        this.symbol = null;
        this.side = null;
        this.orderType = null;
        this.priceFixed = 0L;
        this.prevCloseFixed = 0L;
        this.qty = 0L;
        this.bot = false;
        this.market = null;
        this.timestampMs = 0L;
        this.skipJournal = false;
        this.mmDepthLevels = 0;
        this.externalTick = null;
        this.snapshot = null;
        this.baseWalSeq = 0L;
        this.intFuture = null;
        this.replayEventsFuture = null;
        this.ledgerFuture = null;
        this.future = null;
        this.snapshotFuture = null;
    }
}
