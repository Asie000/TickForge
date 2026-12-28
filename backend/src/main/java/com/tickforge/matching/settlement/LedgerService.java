package com.tickforge.matching.settlement;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.PriceScale;
import com.tickforge.domain.Side;
import com.tickforge.market.rule.MarketRule;
import com.tickforge.market.rule.OrderCheckResult;
import com.tickforge.matching.core.ExecutionReport;
import com.tickforge.matching.core.MatchResult;
import com.tickforge.matching.core.OrderBook;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 内存多币种账本：写操作只由 Disruptor 单线程调用，保证无锁、确定性结算。
 * 查询需在命令 join 之后进行，或通过引擎读屏障查询。
 * 部分成交采用委托级累计手续费差额扣款，避免多笔成交重复触及最低佣金超出冻结总额。
 */
@Service
public class LedgerService {

    private static final BigDecimal ZERO_MONEY = new BigDecimal("0.00");
    private static final BigDecimal ZERO_PRICE = new BigDecimal("0.0000");

    private static final class MutableBalance {
        BigDecimal available;
        BigDecimal frozen;

        MutableBalance(BigDecimal available, BigDecimal frozen) {
            this.available = available;
            this.frozen = frozen;
        }
    }

    private static final class MutablePosition {
        long totalQty;
        long availableQty;
        long frozenQty;
        BigDecimal avgCost;
        BigDecimal realizedPnl;

        MutablePosition(long totalQty, long availableQty, long frozenQty, BigDecimal avgCost, BigDecimal realizedPnl) {
            this.totalQty = totalQty;
            this.availableQty = availableQty;
            this.frozenQty = frozenQty;
            this.avgCost = avgCost;
            this.realizedPnl = realizedPnl;
        }
    }

    private static final class OrderReservation {
        final String accountId;
        final String currency;
        final String symbol;
        final Side side;
        BigDecimal remainingFrozenCash;
        long remainingFrozenQty;
        BigDecimal cumFilledAmount = BigDecimal.ZERO;
        long cumFilledQty = 0L;
        BigDecimal cumFeeCharged = BigDecimal.ZERO;

        OrderReservation(
                String accountId,
                String currency,
                String symbol,
                Side side,
                BigDecimal frozenCash,
                long frozenQty
        ) {
            this.accountId = accountId;
            this.currency = currency;
            this.symbol = symbol;
            this.side = side;
            this.remainingFrozenCash = frozenCash;
            this.remainingFrozenQty = frozenQty;
        }
    }

    private final Map<AccountKey, MutableBalance> balances = new HashMap<>();
    private final Map<PositionKey, MutablePosition> positions = new HashMap<>();
    private final Map<Long, OrderReservation> reservations = new HashMap<>();
    private final java.util.Set<Long> dirtyReservations = new java.util.HashSet<>();

    public java.util.Set<Long> drainDirtyReservations() {
        java.util.Set<Long> copy = new java.util.HashSet<>(dirtyReservations);
        dirtyReservations.clear();
        return copy;
    }

    public com.tickforge.matching.event.LedgerWalEntry.ReservationState exportReservation(long orderId) {
        OrderReservation r = reservations.get(orderId);
        if (r == null) return null;
        return new com.tickforge.matching.event.LedgerWalEntry.ReservationState(
                orderId, r.accountId, r.currency, r.symbol, r.side.name(),
                r.remainingFrozenCash, r.remainingFrozenQty, r.cumFilledAmount, r.cumFilledQty, r.cumFeeCharged);
    }

    public java.util.List<com.tickforge.matching.event.LedgerWalEntry.ReservationState> exportAllReservations() {
        java.util.List<com.tickforge.matching.event.LedgerWalEntry.ReservationState> out = new java.util.ArrayList<>();
        for (Long id : reservations.keySet()) {
            out.add(exportReservation(id));
        }
        return out;
    }

    public void upsertReservation(com.tickforge.matching.event.LedgerWalEntry.ReservationState s) {
        OrderReservation r = new OrderReservation(
                s.accountId(), s.currency(), s.symbol(), Side.valueOf(s.side()),
                s.remainingFrozenCash(), s.remainingFrozenQty());
        r.cumFilledAmount = s.cumFilledAmount();
        r.cumFilledQty = s.cumFilledQty();
        r.cumFeeCharged = s.cumFeeCharged();
        reservations.put(s.orderId(), r);
    }

    public void removeReservation(long orderId) {
        reservations.remove(orderId);
    }

    /**
     * 应用确定性 WAL 增量：重放时纯加法叠加账本差额，不重新计算费用，不重跑撮合。
     */
    public void seedFullState(java.util.List<AccountBalance> bals, java.util.List<Position> poss,
                              java.util.List<com.tickforge.matching.event.LedgerWalEntry.ReservationState> resList) {
        balances.clear();
        positions.clear();
        reservations.clear();
        dirtyReservations.clear();
        for (AccountBalance b : bals) {
            balances.put(new AccountKey(b.accountId(), b.currency()),
                    new MutableBalance(b.available().setScale(2, RoundingMode.HALF_UP),
                            b.frozen().setScale(2, RoundingMode.HALF_UP)));
        }
        for (Position p : poss) {
            positions.put(new PositionKey(p.accountId(), p.symbol()),
                    new MutablePosition(p.totalQty(), p.availableQty(), p.frozenQty(),
                            p.avgCost().setScale(PriceScale.SCALE, RoundingMode.HALF_UP),
                            p.realizedPnl().setScale(2, RoundingMode.HALF_UP)));
        }
        if (resList != null) {
            for (var s : resList) upsertReservation(s);
        }
    }

    public void applyWalDeltas(List<com.tickforge.matching.event.LedgerWalEntry.BalanceDelta> balanceDeltas,
                               List<com.tickforge.matching.event.LedgerWalEntry.PositionDelta> positionDeltas) {
        for (var d : balanceDeltas) {
            MutableBalance bal = balances.computeIfAbsent(new AccountKey(d.accountId(), d.currency()),
                    k -> new MutableBalance(ZERO_MONEY, ZERO_MONEY));
            bal.available = bal.available.add(d.availableDelta());
            bal.frozen = bal.frozen.add(d.frozenDelta());
            if (bal.frozen.signum() < 0 && bal.frozen.compareTo(new BigDecimal("-0.02")) >= 0) {
                bal.frozen = ZERO_MONEY;
            }
        }
        for (var d : positionDeltas) {
            MutablePosition pos = positions.computeIfAbsent(new PositionKey(d.accountId(), d.symbol()),
                    k -> new MutablePosition(0L, 0L, 0L, ZERO_PRICE, ZERO_MONEY));
            pos.totalQty += d.totalQtyDelta();
            pos.availableQty += d.availableQtyDelta();
            pos.frozenQty += d.frozenQtyDelta();
            if (d.avgCostAfter() != null) {
                pos.avgCost = d.avgCostAfter();
            }
            pos.realizedPnl = pos.realizedPnl.add(d.realizedPnlDelta());
            if (pos.totalQty == 0L) {
                pos.avgCost = ZERO_PRICE;
            }
        }
    }

    public void seedBalance(String accountId, String currency, BigDecimal available) {
        seedBalance(accountId, currency, available, ZERO_MONEY);
    }

    public void seedBalance(String accountId, String currency, BigDecimal available, BigDecimal frozen) {
        balances.put(
                new AccountKey(accountId, currency),
                new MutableBalance(available.setScale(2, RoundingMode.HALF_UP), frozen.setScale(2, RoundingMode.HALF_UP))
        );
    }

    public void seedPosition(String accountId, String symbol, long totalQty, long availableQty, BigDecimal avgCost) {
        seedPosition(accountId, symbol, totalQty, availableQty, avgCost, ZERO_MONEY);
    }

    public void seedPosition(String accountId, String symbol, long totalQty, long availableQty,
                             BigDecimal avgCost, BigDecimal realizedPnl) {
        positions.put(
                new PositionKey(accountId, symbol),
                new MutablePosition(totalQty, availableQty, 0L, avgCost.setScale(PriceScale.SCALE, RoundingMode.HALF_UP),
                        realizedPnl.setScale(2, RoundingMode.HALF_UP))
        );
    }

    public java.util.List<AccountBalance> getAllBalances() {
        return balances.entrySet().stream()
                .map(e -> new AccountBalance(e.getKey().accountId(), e.getKey().currency(),
                        e.getValue().available, e.getValue().frozen))
                .toList();
    }

    public java.util.List<Position> getAllPositions() {
        return positions.entrySet().stream()
                .map(e -> new Position(e.getKey().accountId(), e.getKey().symbol(), e.getValue().totalQty,
                        e.getValue().availableQty, e.getValue().frozenQty, e.getValue().avgCost, e.getValue().realizedPnl))
                .toList();
    }

    public AccountBalance getBalance(String accountId, String currency) {
        MutableBalance b = balances.get(new AccountKey(accountId, currency));
        if (b == null) {
            return new AccountBalance(accountId, currency, ZERO_MONEY, ZERO_MONEY);
        }
        return new AccountBalance(accountId, currency, b.available, b.frozen);
    }

    public Position getPosition(String accountId, String symbol) {
        MutablePosition p = positions.get(new PositionKey(accountId, symbol));
        if (p == null) {
            return new Position(accountId, symbol, 0L, 0L, 0L, ZERO_PRICE, ZERO_MONEY);
        }
        return new Position(accountId, symbol, p.totalQty, p.availableQty, p.frozenQty, p.avgCost, p.realizedPnl);
    }

    public OrderCheckResult freezeForOrder(
            long orderId,
            String accountId,
            Instrument instrument,
            Side side,
            long freezePriceFixed,
            long qty,
            MarketRule rule
    ) {
        if (side == Side.BUY) {
            if (freezePriceFixed <= 0) {
                return OrderCheckResult.reject("INVALID_FREEZE_PRICE");
            }
            BigDecimal gross = PriceScale.calcAmount(freezePriceFixed, qty);
            BigDecimal maxFee = rule.calculateFee(Side.BUY, gross, qty);
            BigDecimal totalFreeze = gross.add(maxFee);

            AccountKey key = new AccountKey(accountId, instrument.currency());
            MutableBalance bal = balances.get(key);
            if (bal == null || bal.available.compareTo(totalFreeze) < 0) {
                return OrderCheckResult.reject("INSUFFICIENT_FUNDS");
            }
            bal.available = bal.available.subtract(totalFreeze);
            bal.frozen = bal.frozen.add(totalFreeze);
            reservations.put(orderId, new OrderReservation(
                    accountId, instrument.currency(), instrument.symbol(), Side.BUY, totalFreeze, 0L));
            dirtyReservations.add(orderId);
            return OrderCheckResult.ok();
        } else {
            PositionKey key = new PositionKey(accountId, instrument.symbol());
            MutablePosition pos = positions.get(key);
            if (pos == null || pos.availableQty < qty) {
                return OrderCheckResult.reject("INSUFFICIENT_AVAILABLE_POSITION");
            }
            pos.availableQty -= qty;
            pos.frozenQty += qty;
            reservations.put(orderId, new OrderReservation(
                    accountId, instrument.currency(), instrument.symbol(), Side.SELL, BigDecimal.ZERO, qty));
            dirtyReservations.add(orderId);
            return OrderCheckResult.ok();
        }
    }

    public java.util.List<TradeSettlement> applyMatchResult(
            MatchResult result,
            MarketRule rule,
            Instrument instrument,
            long incomingOrderId,
            boolean incomingBot
    ) {
        java.util.List<TradeSettlement> settlements = new java.util.ArrayList<>();
        for (ExecutionReport trade : result.trades()) {
            BigDecimal buyerFee = BigDecimal.ZERO;
            BigDecimal sellerFee = BigDecimal.ZERO;
            if (!trade.buyerBot()) {
                buyerFee = settleBuyFill(trade.buyOrderId(), trade.priceFixed(), trade.qty(), instrument, rule);
            }
            if (!trade.sellerBot()) {
                sellerFee = settleSellFill(trade.sellOrderId(), trade.priceFixed(), trade.qty(), instrument, rule);
            }
            settlements.add(new TradeSettlement(
                    trade.buyOrderId(), trade.sellOrderId(), trade.priceFixed(), trade.qty(), buyerFee, sellerFee));
        }
        // 已完全成交的挂单（Maker）释放可能存在的价格/手续费尾差
        for (Long makerId : result.filledMakerOrderIds()) {
            releaseReservation(makerId);
        }
        // 非挂单终态的吃单（FILLED / CANCELED / IOC 尾撤 / FOK 未成交撤）释放剩余冻结
        if (!incomingBot && !result.resting()) {
            releaseReservation(incomingOrderId);
        }
        return settlements;
    }

    public void releaseOnCancel(OrderBook.CancelResult cancelResult) {
        if (cancelResult == null || cancelResult.bot()) {
            return;
        }
        releaseReservation(cancelResult.orderId());
    }

    /**
     * 日终清算：为指定市场解锁 T+1 当日买入持仓
     */
    public void settleDayEnd(Market market, Collection<Instrument> instruments) {
        for (Instrument instrument : instruments) {
            if (instrument.market() != market || instrument.tPlus() == 0) {
                continue;
            }
            for (Map.Entry<PositionKey, MutablePosition> entry : positions.entrySet()) {
                if (entry.getKey().symbol().equals(instrument.symbol())) {
                    MutablePosition pos = entry.getValue();
                    pos.availableQty = pos.totalQty - pos.frozenQty;
                }
            }
        }
    }

    private BigDecimal settleBuyFill(long orderId, long execPriceFixed, long qty, Instrument instrument, MarketRule rule) {
        OrderReservation res = reservations.get(orderId);
        if (res == null) {
            throw new IllegalStateException("Missing buy reservation for order " + orderId);
        }
        BigDecimal tradeAmt = PriceScale.calcAmount(execPriceFixed, qty);
        res.cumFilledAmount = res.cumFilledAmount.add(tradeAmt);
        res.cumFilledQty += qty;
        BigDecimal newCumFee = rule.calculateFee(Side.BUY, res.cumFilledAmount, res.cumFilledQty);
        BigDecimal deltaFee = newCumFee.subtract(res.cumFeeCharged);
        res.cumFeeCharged = newCumFee;

        BigDecimal actualDebit = tradeAmt.add(deltaFee);
        MutableBalance bal = balances.get(new AccountKey(res.accountId, res.currency));
        // 常规限价成交只会消耗冻结资金；极端价格穿透导致超出冻结的部分由可用余额兜底，杜绝 frozen 变负
        BigDecimal fromFrozen = res.remainingFrozenCash.min(actualDebit);
        BigDecimal fromAvailable = actualDebit.subtract(fromFrozen);
        if (bal.available.compareTo(fromAvailable) < 0) {
            throw new IllegalStateException("Frozen + available cash insufficient to settle buy order " + orderId);
        }
        bal.frozen = bal.frozen.subtract(fromFrozen);
        bal.available = bal.available.subtract(fromAvailable);
        res.remainingFrozenCash = res.remainingFrozenCash.subtract(fromFrozen);

        PositionKey posKey = new PositionKey(res.accountId, instrument.symbol());
        MutablePosition pos = positions.computeIfAbsent(posKey,
                k -> new MutablePosition(0L, 0L, 0L, ZERO_PRICE, ZERO_MONEY));
        BigDecimal oldCost = pos.avgCost.multiply(BigDecimal.valueOf(pos.totalQty));
        long newTotalQty = pos.totalQty + qty;
        pos.avgCost = oldCost.add(actualDebit)
                .divide(BigDecimal.valueOf(newTotalQty), PriceScale.SCALE, RoundingMode.HALF_UP);
        pos.totalQty = newTotalQty;
        if (instrument.tPlus() == 0) {
            pos.availableQty += qty;
        }
        dirtyReservations.add(orderId);
        return deltaFee;
    }

    private BigDecimal settleSellFill(long orderId, long execPriceFixed, long qty, Instrument instrument, MarketRule rule) {
        OrderReservation res = reservations.get(orderId);
        if (res == null) {
            throw new IllegalStateException("Missing sell reservation for order " + orderId);
        }
        BigDecimal tradeAmt = PriceScale.calcAmount(execPriceFixed, qty);
        res.cumFilledAmount = res.cumFilledAmount.add(tradeAmt);
        res.cumFilledQty += qty;
        BigDecimal newCumFee = rule.calculateFee(Side.SELL, res.cumFilledAmount, res.cumFilledQty);
        BigDecimal deltaFee = newCumFee.subtract(res.cumFeeCharged);
        res.cumFeeCharged = newCumFee;

        BigDecimal proceeds = tradeAmt.subtract(deltaFee);
        MutablePosition pos = positions.get(new PositionKey(res.accountId, instrument.symbol()));
        BigDecimal costBasis = pos.avgCost.multiply(BigDecimal.valueOf(qty));
        pos.frozenQty -= qty;
        pos.totalQty -= qty;
        pos.realizedPnl = pos.realizedPnl.add(proceeds.subtract(costBasis).setScale(2, RoundingMode.HALF_UP));
        if (pos.totalQty == 0L) {
            pos.avgCost = ZERO_PRICE;
        }

        MutableBalance bal = balances.computeIfAbsent(new AccountKey(res.accountId, res.currency),
                k -> new MutableBalance(ZERO_MONEY, ZERO_MONEY));
        bal.available = bal.available.add(proceeds);
        res.remainingFrozenQty -= qty;
        dirtyReservations.add(orderId);
        return deltaFee;
    }

    public void releaseReservation(long orderId) {
        OrderReservation res = reservations.remove(orderId);
        dirtyReservations.add(orderId);
        if (res == null) {
            return;
        }
        if (res.side == Side.BUY && res.remainingFrozenCash.signum() > 0) {
            MutableBalance bal = balances.get(new AccountKey(res.accountId, res.currency));
            bal.frozen = bal.frozen.subtract(res.remainingFrozenCash);
            bal.available = bal.available.add(res.remainingFrozenCash);
        } else if (res.side == Side.SELL && res.remainingFrozenQty > 0) {
            MutablePosition pos = positions.get(new PositionKey(res.accountId, res.symbol));
            pos.frozenQty -= res.remainingFrozenQty;
            pos.availableQty += res.remainingFrozenQty;
        }
    }
}
