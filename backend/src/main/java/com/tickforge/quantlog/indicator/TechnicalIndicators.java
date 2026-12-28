package com.tickforge.quantlog.indicator;

/**
 * 自研技术指标库（纯静态无状态，Java 21 兼容，替代高版本 ta4j）：
 * MA / EMA / MACD(12,26,9) / RSI(Wilder) / BOLL(20,2)。前导不足周期位置填充 Double.NaN。
 */
public final class TechnicalIndicators {

    private TechnicalIndicators() {
    }

    public static double[] sma(double[] values, int period) {
        checkPeriod(period);
        double[] out = new double[values.length];
        java.util.Arrays.fill(out, Double.NaN);
        double sum = 0.0;
        for (int i = 0; i < values.length; i++) {
            sum += values[i];
            if (i >= period) {
                sum -= values[i - period];
            }
            if (i >= period - 1) {
                out[i] = sum / period;
            }
        }
        return out;
    }

    public static double[] ema(double[] values, int period) {
        checkPeriod(period);
        double[] out = new double[values.length];
        java.util.Arrays.fill(out, Double.NaN);
        if (values.length < period) {
            return out;
        }
        double alpha = 2.0 / (period + 1.0);
        double sum = 0.0;
        for (int i = 0; i < period; i++) {
            sum += values[i];
        }
        double prev = sum / period; // SMA 种子
        out[period - 1] = prev;
        for (int i = period; i < values.length; i++) {
            prev = alpha * values[i] + (1.0 - alpha) * prev;
            out[i] = prev;
        }
        return out;
    }

    /**
     * MACD 返回 [dif, dea, hist]，其中 hist = 2 * (dif - dea)（国内证券软件惯例）
     */
    public static double[][] macd(double[] close, int fastPeriod, int slowPeriod, int signalPeriod) {
        double[] fast = ema(close, fastPeriod);
        double[] slow = ema(close, slowPeriod);
        double[] dif = new double[close.length];
        double[] dea = new double[close.length];
        double[] hist = new double[close.length];
        java.util.Arrays.fill(dif, Double.NaN);
        java.util.Arrays.fill(dea, Double.NaN);
        java.util.Arrays.fill(hist, Double.NaN);

        boolean deaSeeded = false;
        double prevDea = 0.0;
        double alpha = 2.0 / (signalPeriod + 1.0);
        for (int i = 0; i < close.length; i++) {
            if (Double.isNaN(fast[i]) || Double.isNaN(slow[i])) {
                continue;
            }
            dif[i] = fast[i] - slow[i];
            if (!deaSeeded) {
                prevDea = dif[i];
                deaSeeded = true;
            } else {
                prevDea = alpha * dif[i] + (1.0 - alpha) * prevDea;
            }
            dea[i] = prevDea;
            hist[i] = 2.0 * (dif[i] - dea[i]);
        }
        return new double[][]{dif, dea, hist};
    }

    /**
     * Wilder RSI：基于首个 period 个涨跌的均值初始化，之后按 (prev*(n-1)+cur)/n 平滑
     */
    public static double[] rsi(double[] close, int period) {
        checkPeriod(period);
        double[] out = new double[close.length];
        java.util.Arrays.fill(out, Double.NaN);
        if (close.length <= period) {
            return out;
        }
        double gainSum = 0.0;
        double lossSum = 0.0;
        for (int i = 1; i <= period; i++) {
            double change = close[i] - close[i - 1];
            if (change > 0) gainSum += change;
            else lossSum -= change;
        }
        double avgGain = gainSum / period;
        double avgLoss = lossSum / period;
        out[period] = avgLoss == 0.0 ? 100.0 : 100.0 - 100.0 / (1.0 + avgGain / avgLoss);

        for (int i = period + 1; i < close.length; i++) {
            double change = close[i] - close[i - 1];
            double gain = change > 0 ? change : 0.0;
            double loss = change < 0 ? -change : 0.0;
            avgGain = (avgGain * (period - 1) + gain) / period;
            avgLoss = (avgLoss * (period - 1) + loss) / period;
            out[i] = avgLoss == 0.0 ? 100.0 : 100.0 - 100.0 / (1.0 + avgGain / avgLoss);
        }
        return out;
    }

    /**
     * BOLL 布林带：返回 [mid, upper, lower]，使用总体标准差
     */
    public static double[][] boll(double[] close, int period, double multiplier) {
        checkPeriod(period);
        double[] mid = sma(close, period);
        double[] upper = new double[close.length];
        double[] lower = new double[close.length];
        java.util.Arrays.fill(upper, Double.NaN);
        java.util.Arrays.fill(lower, Double.NaN);
        for (int i = period - 1; i < close.length; i++) {
            double m = mid[i];
            double sq = 0.0;
            for (int j = i - period + 1; j <= i; j++) {
                double d = close[j] - m;
                sq += d * d;
            }
            double std = Math.sqrt(sq / period);
            upper[i] = m + multiplier * std;
            lower[i] = m - multiplier * std;
        }
        return new double[][]{mid, upper, lower};
    }

    private static void checkPeriod(int period) {
        if (period <= 0) {
            throw new IllegalArgumentException("Indicator period must be positive: " + period);
        }
    }
}
