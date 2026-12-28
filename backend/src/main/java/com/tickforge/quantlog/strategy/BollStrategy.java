package com.tickforge.quantlog.strategy;

import com.tickforge.quantlog.indicator.TechnicalIndicators;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class BollStrategy implements Strategy {

    @Override
    public String name() {
        return "BOLL";
    }

    @Override
    public String displayName() {
        return "布林带策略 (突破/回归)";
    }

    @Override
    public List<StrategyTypes.ParamSpec> paramSpecs() {
        return List.of(
                StrategyTypes.ParamSpec.ofInt("period", "布林带周期", 20, 5, 120, 1),
                StrategyTypes.ParamSpec.ofDouble("multiplier", "标准差倍数", 2.0, 0.5, 4.0, 0.1),
                StrategyTypes.ParamSpec.ofSelect("mode", "模式", "BREAKOUT", List.of("BREAKOUT", "REVERT")),
                StrategyTypes.ParamSpec.ofDouble("positionPct", "买入仓位比例", 0.95, 0.1, 1.0, 0.05)
        );
    }

    @Override
    public Session createSession(Map<String, Object> params) {
        int period = Strategy.intParam(params, "period", 20);
        double mult = Strategy.doubleParam(params, "multiplier", 2.0);
        String mode = String.valueOf(params.getOrDefault("mode", "BREAKOUT")).toUpperCase(java.util.Locale.ROOT);
        double ratio = Strategy.doubleParam(params, "positionPct", 0.95);
        return (bars, position) -> {
            if (bars.size() < period) {
                return StrategyTypes.TradeSignal.hold();
            }
            double[] closes = new double[bars.size()];
            for (int i = 0; i < bars.size(); i++) {
                closes[i] = bars.get(i).closeFixed() / 10_000.0;
            }
            double[][] b = TechnicalIndicators.boll(closes, period, mult);
            int cur = closes.length - 1;
            double c = closes[cur];
            if ("REVERT".equals(mode)) {
                if (c < b[2][cur]) {
                    return StrategyTypes.TradeSignal.buy(ratio, "跌破布林下轨回归");
                }
                if (c > b[1][cur]) {
                    return StrategyTypes.TradeSignal.sell(1.0, "突破布林上轨回归卖出");
                }
            } else {
                if (c > b[1][cur]) {
                    return StrategyTypes.TradeSignal.buy(ratio, "放量突破布林上轨");
                }
                if (c < b[0][cur]) {
                    return StrategyTypes.TradeSignal.sell(1.0, "跌破布林中轨止损");
                }
            }
            return StrategyTypes.TradeSignal.hold();
        };
    }
}
