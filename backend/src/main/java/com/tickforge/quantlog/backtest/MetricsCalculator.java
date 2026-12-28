package com.tickforge.quantlog.backtest;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

public final class MetricsCalculator {

    private MetricsCalculator() {
    }

    public static BigDecimal maxDrawdownPct(List<BacktestModels.EquityPoint> curve) {
        BigDecimal peak = BigDecimal.ZERO;
        BigDecimal maxDd = BigDecimal.ZERO;
        for (BacktestModels.EquityPoint p : curve) {
            BigDecimal eq = p.equity();
            if (eq.compareTo(peak) > 0) peak = eq;
            if (peak.signum() > 0) {
                BigDecimal dd = peak.subtract(eq).divide(peak, 8, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(100));
                if (dd.compareTo(maxDd) > 0) maxDd = dd;
            }
        }
        return maxDd.setScale(2, RoundingMode.HALF_UP);
    }

    public static BigDecimal annualizedReturnPct(BigDecimal initial, BigDecimal end, long firstTs, long lastTs) {
        if (initial.signum() <= 0 || end.signum() < 0 || lastTs <= firstTs) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        double years = Math.max((lastTs - firstTs) / (365.25 * 86_400_000.0), 1.0 / 365.25);
        double ratio = end.doubleValue() / initial.doubleValue();
        double annual = (Math.pow(ratio, 1.0 / years) - 1.0) * 100.0;
        if (!Double.isFinite(annual)) annual = 0.0;
        return BigDecimal.valueOf(annual).setScale(2, RoundingMode.HALF_UP);
    }

    public static BigDecimal sharpeRatio(List<BacktestModels.EquityPoint> curve, String interval) {
        if (curve.size() < 3) {
            return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        }
        double annualFactor = switch (interval) {
            case "1m" -> Math.sqrt(252.0 * 240.0);
            case "5m" -> Math.sqrt(252.0 * 48.0);
            default -> Math.sqrt(252.0);
        };
        double[] rets = new double[curve.size() - 1];
        for (int i = 1; i < curve.size(); i++) {
            double prev = curve.get(i - 1).equity().doubleValue();
            double cur = curve.get(i).equity().doubleValue();
            rets[i - 1] = prev > 0 ? (cur - prev) / prev : 0.0;
        }
        double mean = 0.0;
        for (double r : rets) mean += r;
        mean /= rets.length;
        double sq = 0.0;
        for (double r : rets) sq += (r - mean) * (r - mean);
        double std = Math.sqrt(sq / Math.max(1, rets.length - 1));
        if (std < 1e-12) {
            return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        }
        return BigDecimal.valueOf((mean / std) * annualFactor).setScale(4, RoundingMode.HALF_UP);
    }

    public static BigDecimal pctOf(BigDecimal part, BigDecimal base) {
        if (base == null || base.signum() == 0) return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        return part.divide(base, 6, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP);
    }
}
