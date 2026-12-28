package com.tickforge.persistence;

import com.tickforge.domain.PriceScale;
import com.tickforge.matching.core.ExecutionReport;
import com.tickforge.matching.event.EngineEvent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户委托状态跟踪器：写操作在异步持久化消费者单线程（或启动恢复阶段）执行。
 * 支持从 SQLite 预载历史订单，内部 Map 有容量上限防长期运行内存无限增长。
 */
public class UserOrderTracker {

    public static final int MAX_TRACKED_ORDERS = 5000;

    private final Map<Long, OrderView> internal = new HashMap<>();
    private final Map<Long, BigDecimal> cumFillAmount = new HashMap<>();
    private final Map<Long, Long> cumFilledQty = new HashMap<>();
    private final Map<Long, OrderView> publicView = new ConcurrentHashMap<>();

    public synchronized void loadFromDatabase(Collection<OrderView> existing, Map<Long, BigDecimal> amountsByOrderId) {
        internal.clear();
        cumFillAmount.clear();
        cumFilledQty.clear();
        publicView.clear();
        for (OrderView v : existing) {
            internal.put(v.orderId(), v);
            cumFilledQty.put(v.orderId(), v.filledQty());
            BigDecimal amt = amountsByOrderId != null ? amountsByOrderId.get(v.orderId()) : null;
            if (amt == null) amt = v.filledAmount() != null ? v.filledAmount()
                    : v.avgFillPrice().multiply(BigDecimal.valueOf(v.filledQty()));
            cumFillAmount.put(v.orderId(), amt);
            publicView.put(v.orderId(), v);
        }
        evictIfOverLimit();
    }

    public List<OrderView> apply(EngineEvent e) {
        Map<Long, OrderView> changed = new LinkedHashMap<>();
        if ("ORDER_SUBMIT".equals(e.kind())) {
            if (e.orderStatus() == null || e.side() == null) return List.of();
            BigDecimal amount = BigDecimal.ZERO;
            long filled = 0L;
            if (e.trades() != null) {
                for (ExecutionReport tr : e.trades()) {
                    if (tr.buyOrderId() == e.orderId() || tr.sellOrderId() == e.orderId()) {
                        filled += tr.qty();
                        amount = amount.add(PriceScale.calcAmount(tr.priceFixed(), tr.qty()));
                    }
                }
            }
            BigDecimal avg = filled > 0
                    ? amount.divide(BigDecimal.valueOf(filled), PriceScale.SCALE, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO.setScale(PriceScale.SCALE, RoundingMode.HALF_UP);
            OrderView view = new OrderView(
                    e.orderId(), e.accountId(), e.symbol(), e.side().name(), e.orderType().name(),
                    PriceScale.toBigDecimal(e.priceFixed()).stripTrailingZeros(), e.qty(), filled, avg,
                    e.orderStatus().name(), e.rejectReason(), 0, e.timestampMs(), e.timestampMs(), amount);
            internal.put(view.orderId(), view);
            cumFillAmount.put(view.orderId(), amount);
            cumFilledQty.put(view.orderId(), filled);
            publicView.put(view.orderId(), view);
            changed.put(view.orderId(), view);

            updateMakersFromTrades(e, e.orderId(), changed);
        } else if ("ORDER_CANCEL".equals(e.kind()) && e.cancelResult() != null) {
            long id = e.cancelResult().orderId();
            OrderView old = internal.get(id);
            if (old != null) {
                OrderView updated = new OrderView(old.orderId(), old.accountId(), old.symbol(), old.side(), old.orderType(),
                        old.price(), old.qty(), old.filledQty(), old.avgFillPrice(), "CANCELED", null, 0,
                        old.createdAtMs(), e.timestampMs(), cumFillAmount.getOrDefault(id, old.filledAmount()));
                put(updated, changed);
            }
        } else if ("MM_SYNC".equals(e.kind())) {
            updateMakersFromTrades(e, -1L, changed);
        }
        evictIfOverLimit();
        return new ArrayList<>(changed.values());
    }

    public List<OrderView> query(String symbol, String status, int limit) {
        return publicView.values().stream()
                .filter(o -> symbol == null || symbol.isBlank() || o.symbol().equalsIgnoreCase(symbol))
                .filter(o -> status == null || status.isBlank() || o.status().equalsIgnoreCase(status))
                .sorted(Comparator.comparingLong(OrderView::updatedAtMs).reversed()
                        .thenComparing(Comparator.comparingLong(OrderView::orderId).reversed()))
                .limit(limit)
                .toList();
    }

    public OrderView get(long orderId) {
        return publicView.get(orderId);
    }

    private void updateMakersFromTrades(EngineEvent e, long excludeIncomingOrderId, Map<Long, OrderView> changed) {
        if (e.trades() == null) {
            return;
        }
        for (ExecutionReport tr : e.trades()) {
            if (!tr.buyerBot() && tr.buyOrderId() != excludeIncomingOrderId) {
                accumulateFill(tr.buyOrderId(), tr.qty(), PriceScale.calcAmount(tr.priceFixed(), tr.qty()),
                        e.timestampMs(), changed);
            }
            if (!tr.sellerBot() && tr.sellOrderId() != excludeIncomingOrderId) {
                accumulateFill(tr.sellOrderId(), tr.qty(), PriceScale.calcAmount(tr.priceFixed(), tr.qty()),
                        e.timestampMs(), changed);
            }
        }
    }

    private void accumulateFill(long orderId, long qty, BigDecimal amount, long now, Map<Long, OrderView> changed) {
        OrderView old = internal.get(orderId);
        if (old == null || "REJECTED".equals(old.status()) || "CANCELED".equals(old.status())) {
            return;
        }
        long newFilledQty = cumFilledQty.getOrDefault(orderId, old.filledQty()) + qty;
        BigDecimal newAmount = cumFillAmount.getOrDefault(orderId, BigDecimal.ZERO).add(amount);
        BigDecimal avg = newAmount.divide(BigDecimal.valueOf(Math.max(1L, newFilledQty)),
                PriceScale.SCALE, RoundingMode.HALF_UP);
        String status = newFilledQty >= old.qty() ? "FILLED" : "PARTIALLY_FILLED";
        OrderView updated = new OrderView(old.orderId(), old.accountId(), old.symbol(), old.side(), old.orderType(),
                old.price(), old.qty(), newFilledQty, avg, status, null, 0, old.createdAtMs(), now, newAmount);
        put(updated, changed);
    }

    private void put(OrderView view, Map<Long, OrderView> changed) {
        internal.put(view.orderId(), view);
        cumFilledQty.put(view.orderId(), view.filledQty());
        cumFillAmount.put(view.orderId(), view.filledAmount());
        publicView.put(view.orderId(), view);
        changed.put(view.orderId(), view);
    }

    private void evictIfOverLimit() {
        if (publicView.size() <= MAX_TRACKED_ORDERS) return;
        List<OrderView> terminal = publicView.values().stream()
                .filter(o -> !"NEW".equals(o.status()) && !"PARTIALLY_FILLED".equals(o.status())
                        && !"PENDING_NEW".equals(o.status()))
                .sorted(Comparator.comparingLong(OrderView::updatedAtMs))
                .toList();
        int toRemove = publicView.size() - MAX_TRACKED_ORDERS;
        for (int i = 0; i < Math.min(toRemove, terminal.size()); i++) {
            long id = terminal.get(i).orderId();
            publicView.remove(id);
            internal.remove(id);
            cumFilledQty.remove(id);
            cumFillAmount.remove(id);
        }
    }
}
