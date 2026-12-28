package com.tickforge.quantlog.strategy;

import com.tickforge.quantlog.indicator.TechnicalIndicators;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class RsiStrategy implements Strategy {

    @Override
    public String name() {
        return "RSI_REVERSAL";
    }

    @Override
    public String displayName() {
        return "RSI 超卖反弹 (低买高卖)";
    }

    @Override
    public List<StrategyTypes.ParamSpec> paramSpecs() {
        return List.of(
                StrategyTypes.ParamSpec.ofInt("period", "RSI 周期", 14, 2, 60, 1),
                StrategyTypes.ParamSpec.ofDouble("oversold", "超卖阈值", 30, 5, 49, 1),
                StrategyTypes.ParamSpec.ofDouble("overbought", "超买阈值", 70, 51, 95, 1),
                StrategyTypes.ParamSpec.ofDouble("positionPct", "买入仓位比例", 0.95, 0.1, 1.0, 0.05)
        );
    }

    @Override
    public Session createSession(Map<String, Object> params) {
        int period = Strategy.intParam(params, "period", 14);
        double oversold = Strategy.doubleParam(params, "oversold", 30);
        double overbought = Strategy.doubleParam(params, "overbought", 70);
        double ratio = Strategy.doubleParam(params, "positionPct", 0.95);
        return (bars, position) -> {
            if (bars.size() <= period) {
                return StrategyTypes.TradeSignal.hold();
            }
            double[] closes = new double[bars.size()];
            for (int i = 0; i < bars.size(); i++) {
                closes[i] = bars.get(i).closeFixed() / 10_000.0;
            }
            double[] rsi = TechnicalIndicators.rsi(closes, period);
            double cur = rsi[rsi.length - 1];
            if (cur < oversold) {
                return StrategyTypes.TradeSignal.buy(ratio, "RSI=" + String.format("%.1f", cur) + " 超卖");
            }
            if (cur > overbought) {
                return StrategyTypes.TradeSignal.sell(1.0, "RSI=" + String.format("%.1f", cur) + " 超买");
            }
            return StrategyTypes.TradeSignal.hold();
        };
    }
}
