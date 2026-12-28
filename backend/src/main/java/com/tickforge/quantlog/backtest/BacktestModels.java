package com.tickforge.quantlog.backtest;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

public final class BacktestModels {

    private BacktestModels() {
    }

    public record Bar(
            String barTime,
            long timestampMs,
            long openFixed,
            long highFixed,
            long lowFixed,
            long closeFixed,
            long volume
    ) {
    }

    public record BacktestRequest(
            String symbol,
            String interval,
            String strategy,
            Map<String, Object> params,
            String startDate,
            String endDate,
            BigDecimal initialCapital,
            Boolean strictLimitFill,
            Integer slippageTicks
    ) {
    }

    public record TradePoint(
            String barTime,
            long timestampMs,
            String side,
            BigDecimal price,
            long qty,
            BigDecimal fee,
            BigDecimal realizedPnl,
            String reason
    ) {
    }

    public record EquityPoint(
            String barTime,
            long timestampMs,
            BigDecimal equity,
            BigDecimal benchmark,
            BigDecimal drawdownPct
    ) {
    }

    public record BarOut(
            String barTime,
            long timestampMs,
            BigDecimal open,
            BigDecimal high,
            BigDecimal low,
            BigDecimal close,
            long volume
    ) {
    }

    public record Summary(
            String strategy,
            String strategyLabel,
            String symbol,
            String interval,
            String currency,
            String startDate,
            String endDate,
            BigDecimal initialCapital,
            BigDecimal finalEquity,
            BigDecimal totalReturnPct,
            BigDecimal benchmarkReturnPct,
            BigDecimal excessReturnPct,
            BigDecimal annualizedReturnPct,
            BigDecimal maxDrawdownPct,
            BigDecimal sharpeRatio,
            BigDecimal winRatePct,
            BigDecimal profitLossRatio,
            int tradeCount,
            int closedTrades,
            int rejectedOrders,
            int barsCount
    ) {
    }

    public record Result(
            Long runId,
            Summary summary,
            Map<String, Object> params,
            List<EquityPoint> equityCurve,
            List<TradePoint> trades,
            List<BarOut> bars
    ) {
    }

    public record OptimizeRequest(
            String symbol,
            String interval,
            String strategy,
            String startDate,
            String endDate,
            BigDecimal initialCapital,
            Map<String, Object> baseParams,
            Map<String, List<Object>> grid
    ) {
    }

    public record OptimizeItem(
            Map<String, Object> params,
            Summary summary
    ) {
    }
}
