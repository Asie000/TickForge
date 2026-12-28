package com.tickforge.matching.core;

import com.tickforge.domain.OrderStatus;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.Side;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 单标的限价订单簿（价格-时间优先，O(1) 撤单，非线程安全，仅允许 Disruptor 单线程访问）
 */
public final class OrderBook {

    public record CancelResult(
            long orderId,
            String accountId,
            String symbol,
            Side side,
            long priceFixed,
            long canceledQty,
            boolean bot
    ) {
    }

    private final String symbol;
    private final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
    private final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
    private final Map<Long, OrderNode> orderIndex = new HashMap<>();
    private long lastTradePriceFixed;

    public OrderBook(String symbol) {
        this.symbol = symbol;
    }

    public MatchResult processOrder(OrderNode incoming) {
        if (orderIndex.containsKey(incoming.orderId)) {
            return MatchResult.rejected(incoming.orderId, "DUPLICATE_ORDER_ID");
        }

        TreeMap<Long, PriceLevel> oppositeBook = incoming.side == Side.BUY ? asks : bids;

        if (incoming.orderType == OrderType.FOK && !canFillCompletely(incoming, oppositeBook)) {
            // FOK 对手盘不足整单撤销属于正常业务终态而非拒单（rejectReason 保持 null，success=true）
            incoming.status = OrderStatus.CANCELED;
            long canceledQty = incoming.remainingQty;
            incoming.remainingQty = 0L;
            return new MatchResult(
                    incoming.orderId,
                    OrderStatus.CANCELED,
                    false,
                    canceledQty,
                    List.of(),
                    List.of(),
                    null
            );
        }

        List<ExecutionReport> trades = new ArrayList<>();
        List<Long> filledMakerOrderIds = new ArrayList<>();

        matchAgainstOpposite(incoming, oppositeBook, trades, filledMakerOrderIds);

        boolean resting = false;
        long canceledQty = 0L;

        if (incoming.remainingQty == 0L) {
            incoming.status = OrderStatus.FILLED;
        } else if (incoming.orderType == OrderType.LIMIT) {
            addToBook(incoming);
            resting = true;
            incoming.status = trades.isEmpty() ? OrderStatus.NEW : OrderStatus.PARTIALLY_FILLED;
        } else {
            // IOC / MARKET 未成交尾量直接撤销，不挂单：终态一律为 CANCELED（已成交量看 filledQty）
            canceledQty = incoming.remainingQty;
            incoming.remainingQty = 0L;
            incoming.status = OrderStatus.CANCELED;
        }

        return new MatchResult(
                incoming.orderId,
                incoming.status,
                resting,
                canceledQty,
                trades,
                filledMakerOrderIds,
                null
        );
    }

    public CancelResult cancelOrder(long orderId) {
        OrderNode node = orderIndex.remove(orderId);
        if (node == null) {
            return null;
        }
        PriceLevel level = node.parentLevel;
        long canceledQty = node.remainingQty;
        level.remove(node);
        if (level.isEmpty()) {
            TreeMap<Long, PriceLevel> ownBook = node.side == Side.BUY ? bids : asks;
            ownBook.remove(level.priceFixed);
        }
        node.status = OrderStatus.CANCELED;
        node.remainingQty = 0L;
        return new CancelResult(
                node.orderId,
                node.accountId,
                node.symbol,
                node.side,
                node.priceFixed,
                canceledQty,
                node.bot
        );
    }

    public BookSnapshot snapshot(int depth) {
        List<BookSnapshot.LevelQuote> bidQuotes = collectDepth(bids, depth);
        List<BookSnapshot.LevelQuote> askQuotes = collectDepth(asks, depth);
        return new BookSnapshot(symbol, bidQuotes, askQuotes, lastTradePriceFixed);
    }

    public boolean containsOrder(long orderId) {
        return orderIndex.containsKey(orderId);
    }

    public List<OrderNode> allRestingOrders() {
        return List.copyOf(orderIndex.values());
    }

    /**
     * 按恢复/WAL 重放对齐簿内挂单（非线程安全，仅撮合线程调用）：
     * remainingQty<=0 表示已不在簿中；已存在节点原位调整数量以保持同价 FIFO 顺序。
     */
    public void applyRestoredOrder(OrderNode restored) {
        OrderNode existing = orderIndex.get(restored.orderId);
        if (restored.remainingQty <= 0L) {
            if (existing != null) {
                cancelOrder(restored.orderId);
            }
            return;
        }
        if (existing != null) {
            PriceLevel level = existing.parentLevel;
            level.reduceVolume(existing.remainingQty - restored.remainingQty);
            existing.remainingQty = restored.remainingQty;
            existing.status = restored.status;
            return;
        }
        restored.prev = null;
        restored.next = null;
        restored.parentLevel = null;
        restored.status = restored.status == null ? OrderStatus.NEW : restored.status;
        addToBook(restored);
    }

    public String symbol() {
        return symbol;
    }

    public void restoreLastTradePrice(long priceFixed) {
        this.lastTradePriceFixed = priceFixed;
    }

    private void matchAgainstOpposite(
            OrderNode incoming,
            TreeMap<Long, PriceLevel> oppositeBook,
            List<ExecutionReport> trades,
            List<Long> filledMakerOrderIds
    ) {
        while (incoming.remainingQty > 0L && !oppositeBook.isEmpty()) {
            Map.Entry<Long, PriceLevel> bestEntry = oppositeBook.firstEntry();
            long bestPrice = bestEntry.getKey();
            if (!crosses(incoming.side, incoming.priceFixed, bestPrice, incoming.orderType)) {
                break;
            }

            PriceLevel bestLevel = bestEntry.getValue();
            while (incoming.remainingQty > 0L && !bestLevel.isEmpty()) {
                OrderNode maker = bestLevel.peekFirst();
                long tradeQty = Math.min(incoming.remainingQty, maker.remainingQty);

                incoming.remainingQty -= tradeQty;
                maker.remainingQty -= tradeQty;
                bestLevel.reduceVolume(tradeQty);
                lastTradePriceFixed = bestPrice;

                ExecutionReport report = incoming.side == Side.BUY
                        ? new ExecutionReport(
                                incoming.orderId, maker.orderId,
                                incoming.accountId, maker.accountId,
                                incoming.bot, maker.bot,
                                symbol, bestPrice, tradeQty, maker.orderId)
                        : new ExecutionReport(
                                maker.orderId, incoming.orderId,
                                maker.accountId, incoming.accountId,
                                maker.bot, incoming.bot,
                                symbol, bestPrice, tradeQty, maker.orderId);
                trades.add(report);

                if (maker.remainingQty == 0L) {
                    maker.status = OrderStatus.FILLED;
                    bestLevel.remove(maker); // 此时 remainingQty==0，不会重复扣减 totalVolume
                    orderIndex.remove(maker.orderId);
                    filledMakerOrderIds.add(maker.orderId);
                } else {
                    maker.status = OrderStatus.PARTIALLY_FILLED;
                }
            }

            if (bestLevel.isEmpty()) {
                oppositeBook.remove(bestPrice);
            }
        }
    }

    private boolean canFillCompletely(OrderNode incoming, TreeMap<Long, PriceLevel> oppositeBook) {
        long needed = incoming.remainingQty;
        for (Map.Entry<Long, PriceLevel> entry : oppositeBook.entrySet()) {
            if (!crosses(incoming.side, incoming.priceFixed, entry.getKey(), OrderType.FOK)) {
                break;
            }
            needed -= entry.getValue().totalVolume();
            if (needed <= 0L) {
                return true;
            }
        }
        return false;
    }

    private boolean crosses(Side incomingSide, long incomingPrice, long restingPrice, OrderType type) {
        if (type == OrderType.MARKET) {
            return true;
        }
        return incomingSide == Side.BUY
                ? restingPrice <= incomingPrice
                : restingPrice >= incomingPrice;
    }

    private void addToBook(OrderNode node) {
        TreeMap<Long, PriceLevel> ownBook = node.side == Side.BUY ? bids : asks;
        PriceLevel level = ownBook.computeIfAbsent(node.priceFixed, PriceLevel::new);
        level.addLast(node);
        orderIndex.put(node.orderId, node);
    }

    private List<BookSnapshot.LevelQuote> collectDepth(TreeMap<Long, PriceLevel> book, int depth) {
        List<BookSnapshot.LevelQuote> quotes = new ArrayList<>(depth);
        int count = 0;
        for (PriceLevel level : book.values()) {
            if (count++ >= depth) {
                break;
            }
            quotes.add(new BookSnapshot.LevelQuote(level.priceFixed, level.totalVolume(), level.orderCount()));
        }
        return quotes;
    }
}
