package com.tickforge.quantlog.backtest;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.PriceScale;
import com.tickforge.domain.Side;
import com.tickforge.market.rule.MarketRule;
import com.tickforge.market.rule.OrderCheckResult;
import com.tickforge.matching.core.MatchResult;
import com.tickforge.matching.core.OrderBook;
import com.tickforge.matching.core.OrderNode;
import com.tickforge.matching.settlement.AccountBalance;
import com.tickforge.matching.settlement.LedgerService;
import com.tickforge.matching.settlement.Position;
import com.tickforge.matching.settlement.TradeSettlement;
import com.tickforge.quantlog.strategy.Strategy;
import com.tickforge.quantlog.strategy.StrategyTypes;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * QuantLog 回测引擎：无状态组件，每次 run 内部创建全新账本与订单簿（天然支持虚拟线程并发）。
 * 严格规则：
 * 1. 策略在 T 根收盘后只能看到 indices <= T 的不可变 K 线切片，产生的信号在 T+1 根开盘价撮合；
 * 2. 直接复用 LedgerService（资金冻结/手续费累计差额/T+1 可用持仓）与 OrderBook（与模拟盘同一撮合路径）；
 * 3. 通过挂单合成对手方在 T+1 开盘价提供流动性，成交价格精确等于 T+1 开盘价（可加配置滑点）。
 */
@Component
public class BacktestEngine {

    private static final String ACCOUNT_ID = "BACKTEST";
    private static final BigDecimal DEFAULT_CAPITAL = new BigDecimal("1000000");

    public BacktestModels.Result run(
            Instrument instrument,
            MarketRule rule,
            Strategy strategy,
            List<BacktestModels.Bar> inputBars,
            BacktestModels.BacktestRequest request
    ) {
        if (inputBars == null || inputBars.isEmpty()) {
            throw new IllegalArgumentException("回测区间内无历史 K 线数据");
        }
        List<BacktestModels.Bar> bars = new ArrayList<>(inputBars);
        bars.sort(Comparator.comparingLong(BacktestModels.Bar::timestampMs));

        BigDecimal initialCapital = request.initialCapital() != null && request.initialCapital().signum() > 0
                ? request.initialCapital() : DEFAULT_CAPITAL;
        String interval = request.interval() == null ? "1d" : request.interval();
        boolean strictLimit = request.strictLimitFill() == null || request.strictLimitFill();
        int slippageTicks = request.slippageTicks() == null ? 0 : Math.max(0, request.slippageTicks());

        Map<String, Object> params = new HashMap<>();
        for (StrategyTypes.ParamSpec spec : strategy.paramSpecs()) {
            params.put(spec.key(), spec.defaultValue());
        }
        if (request.params() != null) {
            params.putAll(request.params());
        }

        // 每次运行独立实例，线程隔离
        LedgerService ledger = new LedgerService();
        ledger.seedBalance(ACCOUNT_ID, instrument.currency(), initialCapital, BigDecimal.ZERO);
        OrderBook book = new OrderBook(instrument.symbol());
        Strategy.Session session = strategy.createSession(params);

        List<Strategy.BarView> views = new ArrayList<>(bars.size());
        for (BacktestModels.Bar b : bars) {
            views.add(new Strategy.BarView(b.barTime(), b.openFixed(), b.highFixed(), b.lowFixed(), b.closeFixed(), b.volume()));
        }

        List<BacktestModels.TradePoint> trades = new ArrayList<>();
        List<BacktestModels.EquityPoint> equityCurve = new ArrayList<>();
        BigDecimal initialBenchClose = PriceScale.toBigDecimal(bars.get(0).closeFixed());
        BigDecimal peakEquity = initialCapital;

        long userOrderSeq = 0L;
        long botOrderSeq = 0L;
        String currentDay = null;
        StrategyTypes.TradeSignal pending = null;
        int rejectedOrders = 0;
        int strategyErrors = 0;

        for (int i = 0; i < bars.size(); i++) {
            BacktestModels.Bar bar = bars.get(i);
            String day = bar.barTime().substring(0, Math.min(10, bar.barTime().length()));
            if (currentDay != null && !currentDay.equals(day)) {
                ledger.settleDayEnd(instrument.market(), List.of(instrument));
            }
            currentDay = day;

            // 1. T 信号在 T 根（这里 i 根）开盘价撮合
            if (pending != null && pending.action() != StrategyTypes.Action.HOLD && i > 0) {
                long prevCloseFixed = bars.get(i - 1).closeFixed();
                ExecutionOutcome outcome = executeAtOpen(
                        ledger, book, rule, instrument, bar, prevCloseFixed, pending, strictLimit, slippageTicks,
                        ++userOrderSeq, -(++botOrderSeq)
                );
                if (outcome.trade() != null) {
                    trades.add(outcome.trade());
                }
                if (outcome.rejected()) {
                    rejectedOrders++;
                }
            }
            pending = null;

            // 2. 按 T 根收盘价记录净值与基准曲线
            AccountBalance bal = ledger.getBalance(ACCOUNT_ID, instrument.currency());
            Position pos = ledger.getPosition(ACCOUNT_ID, instrument.symbol());
            BigDecimal cash = bal.available().add(bal.frozen());
            BigDecimal closeBd = PriceScale.toBigDecimal(bar.closeFixed());
            BigDecimal equity = cash.add(closeBd.multiply(BigDecimal.valueOf(pos.totalQty())))
                    .setScale(2, RoundingMode.HALF_UP);
            if (equity.compareTo(peakEquity) > 0) peakEquity = equity;
            BigDecimal drawdown = peakEquity.signum() > 0
                    ? peakEquity.subtract(equity).divide(peakEquity, 6, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(100))
                    .setScale(4, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;

            BigDecimal benchmark = initialBenchClose.signum() > 0
                    ? initialCapital.multiply(closeBd).divide(initialBenchClose, 4, RoundingMode.HALF_UP)
                    .setScale(2, RoundingMode.HALF_UP)
                    : initialCapital;
            equityCurve.add(new BacktestModels.EquityPoint(bar.barTime(), bar.timestampMs(), equity, benchmark, drawdown));

            // 3. 收盘后生成信号：只传 indices 0..i 的不可变切片，策略无法看到未来 K 线
            List<Strategy.BarView> slice = List.copyOf(views.subList(0, i + 1));
            final long totalQ = pos.totalQty();
            final long availQ = pos.availableQty();
            Strategy.Session.PositionSnapshot posSnap = new Strategy.Session.PositionSnapshot() {
                @Override
                public long totalQty() {
                    return totalQ;
                }

                @Override
                public long availableQty() {
                    return availQ;
                }
            };
            try {
                StrategyTypes.TradeSignal sig = session.onBar(slice, posSnap);
                if (sig != null) {
                    pending = sig;
                }
            } catch (Exception ex) {
                strategyErrors++;
                if (strategyErrors <= 5 || strategyErrors % 50 == 0) {
                    org.slf4j.LoggerFactory.getLogger(BacktestEngine.class).warn(
                            "Strategy {} onBar failed at {} (count={}): {}",
                            strategy.name(), bar.barTime(), strategyErrors, ex.toString());
                }
                pending = StrategyTypes.TradeSignal.hold();
            }
        }

        List<BigDecimal> closedPnls = new ArrayList<>();
        for (BacktestModels.TradePoint t : trades) {
            if ("SELL".equals(t.side()) && t.realizedPnl() != null) {
                closedPnls.add(t.realizedPnl());
            }
        }
        long winCount = closedPnls.stream().filter(p -> p.signum() > 0).count();
        BigDecimal winSum = closedPnls.stream().filter(p -> p.signum() > 0).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal lossSum = closedPnls.stream().filter(p -> p.signum() < 0).reduce(BigDecimal.ZERO, BigDecimal::add).negate();

        BigDecimal finalEquity = equityCurve.get(equityCurve.size() - 1).equity();
        BigDecimal lastBenchmark = equityCurve.get(equityCurve.size() - 1).benchmark();
        BigDecimal totalReturnPct = MetricsCalculator.pctOf(finalEquity.subtract(initialCapital), initialCapital);
        BigDecimal benchReturnPct = MetricsCalculator.pctOf(lastBenchmark.subtract(initialCapital), initialCapital);

        BigDecimal winRate = closedPnls.isEmpty() ? null
                : BigDecimal.valueOf(winCount * 100.0 / closedPnls.size()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal profitLoss = null;
        if (winCount > 0 && lossSum.signum() > 0) {
            BigDecimal avgWin = winSum.divide(BigDecimal.valueOf(winCount), 6, RoundingMode.HALF_UP);
            BigDecimal avgLoss = lossSum.divide(BigDecimal.valueOf(closedPnls.size() - winCount), 6, RoundingMode.HALF_UP);
            profitLoss = avgWin.divide(avgLoss, 4, RoundingMode.HALF_UP).setScale(2, RoundingMode.HALF_UP);
        }

        if (strategyErrors > 0) {
            org.slf4j.LoggerFactory.getLogger(BacktestEngine.class).warn(
                    "Backtest {} {} finished with {} strategy errors (treated as HOLD)", strategy.name(), instrument.symbol(), strategyErrors);
        }
        BacktestModels.Summary summary = new BacktestModels.Summary(
                strategy.name(),
                strategy.displayName(),
                instrument.symbol(),
                interval,
                instrument.currency(),
                bars.get(0).barTime(),
                bars.get(bars.size() - 1).barTime(),
                initialCapital.setScale(2, RoundingMode.HALF_UP),
                finalEquity,
                totalReturnPct,
                benchReturnPct,
                totalReturnPct.subtract(benchReturnPct).setScale(2, RoundingMode.HALF_UP),
                MetricsCalculator.annualizedReturnPct(initialCapital, finalEquity,
                        bars.get(0).timestampMs(), bars.get(bars.size() - 1).timestampMs()),
                MetricsCalculator.maxDrawdownPct(equityCurve),
                MetricsCalculator.sharpeRatio(equityCurve, interval),
                winRate,
                profitLoss,
                trades.size(),
                closedPnls.size(),
                rejectedOrders,
                bars.size()
        );

        List<BacktestModels.BarOut> barOuts = new ArrayList<>(bars.size());
        for (BacktestModels.Bar b : bars) {
            barOuts.add(new BacktestModels.BarOut(
                    b.barTime(), b.timestampMs(),
                    PriceScale.toBigDecimal(b.openFixed()).stripTrailingZeros(),
                    PriceScale.toBigDecimal(b.highFixed()).stripTrailingZeros(),
                    PriceScale.toBigDecimal(b.lowFixed()).stripTrailingZeros(),
                    PriceScale.toBigDecimal(b.closeFixed()).stripTrailingZeros(),
                    b.volume()
            ));
        }

        return new BacktestModels.Result(null, summary, params, equityCurve, trades, barOuts);
    }

    private record ExecutionOutcome(BacktestModels.TradePoint trade, boolean rejected) {
    }

    private ExecutionOutcome executeAtOpen(
            LedgerService ledger,
            OrderBook book,
            MarketRule rule,
            Instrument ins,
            BacktestModels.Bar bar,
            long prevCloseFixed,
            StrategyTypes.TradeSignal signal,
            boolean strictLimit,
            int slippageTicks,
            long userOrderId,
            long botOrderId
    ) {
        Side side = signal.action() == StrategyTypes.Action.BUY ? Side.BUY : Side.SELL;
        long tick = rule.tickSizeFixed(bar.openFixed());
        long baseOpen = Math.max(tick, Math.round(bar.openFixed() / (double) tick) * tick);
        long execPrice = side == Side.BUY
                ? baseOpen + slippageTicks * tick
                : Math.max(tick, baseOpen - slippageTicks * tick);

        // 一字涨停买不进 / 一字跌停卖不出（可配置关闭）
        if (strictLimit && bar.highFixed() == bar.lowFixed()) {
            long upper = rule.upperLimitFixed(ins, prevCloseFixed);
            long lower = rule.lowerLimitFixed(ins, prevCloseFixed);
            if ((side == Side.BUY && upper > 0 && execPrice >= upper)
                    || (side == Side.SELL && lower > 0 && execPrice <= lower)) {
                return new ExecutionOutcome(null, true);
            }
        }

        Position pos = ledger.getPosition(ACCOUNT_ID, ins.symbol());
        AccountBalance bal = ledger.getBalance(ACCOUNT_ID, ins.currency());

        if (side == Side.BUY) {
            long lot = Math.max(1L, ins.lotSize());
            long qty;
            if (signal.fixedLots() > 0) {
                qty = signal.fixedLots() * lot;
            } else {
                BigDecimal budget = bal.available().multiply(BigDecimal.valueOf(signal.positionRatio()));
                long rawShares = budget.divide(PriceScale.toBigDecimal(execPrice), 0, RoundingMode.FLOOR).longValue();
                qty = (rawShares / lot) * lot;
            }
            // 超预算时按手递减直到冻结成功
            while (qty > 0) {
                OrderCheckResult ruleCheck = rule.validateOrder(ins, Side.BUY, OrderType.LIMIT, execPrice, qty, prevCloseFixed);
                if (!ruleCheck.allowed()) {
                    return new ExecutionOutcome(null, true);
                }
                OrderCheckResult freeze = ledger.freezeForOrder(userOrderId, ACCOUNT_ID, ins, Side.BUY, execPrice, qty, rule);
                if (freeze.allowed()) {
                    return doFill(ledger, book, rule, ins, side, execPrice, qty, userOrderId, botOrderId, signal.reason(), bar);
                }
                if (!"INSUFFICIENT_FUNDS".equals(freeze.reason())) {
                    return new ExecutionOutcome(null, true);
                }
                qty -= lot;
            }
            return new ExecutionOutcome(null, true);
        } else {
            long avail = pos.availableQty();
            if (avail <= 0) {
                return new ExecutionOutcome(null, true); // 无持仓或 T+1 当日买入仍锁定
            }
            long qty;
            if (signal.fixedLots() > 0) {
                qty = Math.min(avail, signal.fixedLots() * Math.max(1L, ins.lotSize()));
            } else if (signal.positionRatio() >= 0.999) {
                qty = avail;
            } else {
                long lot = Math.max(1L, ins.lotSize());
                qty = ((long) (avail * signal.positionRatio()) / lot) * lot;
            }
            if (qty <= 0) {
                return new ExecutionOutcome(null, false);
            }
            OrderCheckResult ruleCheck = rule.validateOrder(ins, Side.SELL, OrderType.LIMIT, execPrice, qty, prevCloseFixed);
            if (!ruleCheck.allowed()) {
                return new ExecutionOutcome(null, true);
            }
            OrderCheckResult freeze = ledger.freezeForOrder(userOrderId, ACCOUNT_ID, ins, Side.SELL, execPrice, qty, rule);
            if (!freeze.allowed()) {
                return new ExecutionOutcome(null, true);
            }
            return doFill(ledger, book, rule, ins, side, execPrice, qty, userOrderId, botOrderId, signal.reason(), bar);
        }
    }

    private ExecutionOutcome doFill(
            LedgerService ledger,
            OrderBook book,
            MarketRule rule,
            Instrument ins,
            Side side,
            long execPrice,
            long qty,
            long userOrderId,
            long botOrderId,
            String reason,
            BacktestModels.Bar bar
    ) {
        Side counterSide = side == Side.BUY ? Side.SELL : Side.BUY;
        OrderNode counterNode = new OrderNode(botOrderId, "BT_LIQ", ins.symbol(), counterSide,
                OrderType.LIMIT, execPrice, qty, true, botOrderId);
        book.processOrder(counterNode);

        Position beforePos = ledger.getPosition(ACCOUNT_ID, ins.symbol());
        BigDecimal realizedBefore = beforePos.realizedPnl();

        OrderNode userNode = new OrderNode(userOrderId, ACCOUNT_ID, ins.symbol(), side,
                OrderType.LIMIT, execPrice, qty, false, userOrderId);
        MatchResult mr = book.processOrder(userNode);
        List<TradeSettlement> settlements = ledger.applyMatchResult(mr, rule, ins, userOrderId, false);

        // 清理未成交的对手方余量（正常同量挂出后应为空）
        if (book.containsOrder(botOrderId)) {
            book.cancelOrder(botOrderId);
        }

        long filled = 0L;
        BigDecimal amount = BigDecimal.ZERO;
        for (var tr : mr.trades()) {
            if (tr.buyOrderId() == userOrderId || tr.sellOrderId() == userOrderId) {
                filled += tr.qty();
                amount = amount.add(PriceScale.calcAmount(tr.priceFixed(), tr.qty()));
            }
        }
        if (filled == 0L) {
            ledger.releaseReservation(userOrderId);
            return new ExecutionOutcome(null, true);
        }
        BigDecimal fee = BigDecimal.ZERO;
        for (TradeSettlement st : settlements) {
            fee = fee.add(side == Side.BUY ? st.buyerFeeDelta() : st.sellerFeeDelta());
        }
        BigDecimal avgPrice = amount.divide(BigDecimal.valueOf(filled), PriceScale.SCALE, RoundingMode.HALF_UP)
                .stripTrailingZeros();
        BigDecimal realizedDelta = null;
        if (side == Side.SELL) {
            realizedDelta = ledger.getPosition(ACCOUNT_ID, ins.symbol()).realizedPnl().subtract(realizedBefore)
                    .setScale(2, RoundingMode.HALF_UP);
        }

        BacktestModels.TradePoint point = new BacktestModels.TradePoint(
                bar.barTime(), bar.timestampMs(), side.name(), avgPrice, filled,
                fee.setScale(2, RoundingMode.HALF_UP), realizedDelta, reason);
        return new ExecutionOutcome(point, false);
    }
}
