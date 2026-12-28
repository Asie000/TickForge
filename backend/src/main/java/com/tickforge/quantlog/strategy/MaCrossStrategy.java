package com.tickforge.quantlog.strategy;

import com.tickforge.quantlog.indicator.TechnicalIndicators;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class MaCrossStrategy implements Strategy {

    @Override
    public String name() {
        return "MA_CROSS";
    }

    @Override
    public String displayName() {
        return "双均线突破 (金叉买/死叉卖)";
    }

    @Override
    public List<StrategyTypes.ParamSpec> paramSpecs() {
        return List.of(
                StrategyTypes.ParamSpec.ofInt("shortPeriod", "快线周期", 5, 2, 60, 1),
                StrategyTypes.ParamSpec.ofInt("longPeriod", "慢线周期", 20, 5, 120, 1),
                StrategyTypes.ParamSpec.ofDouble("positionPct", "买入仓位比例", 0.95, 0.1, 1.0, 0.05)
        );
    }

    @Override
    public Session createSession(Map<String, Object> params) {
        int shortP = Strategy.intParam(params, "shortPeriod", 5);
        int longP = Strategy.intParam(params, "longPeriod", 20);
        double ratio = Strategy.doubleParam(params, "positionPct", 0.95);
        if (shortP >= longP) {
            throw new IllegalArgumentException("快线周期 shortPeriod 必须小于慢线周期 longPeriod");
        }
        return (bars, position) -> {
            if (bars.size() < longP + 1) {
                return StrategyTypes.TradeSignal.hold();
            }
            double[] closes = new double[bars.size()];
            for (int i = 0; i < bars.size(); i++) {
                closes[i] = bars.get(i).closeFixed() / 10_000.0;
            }
            double[] maS = TechnicalIndicators.sma(closes, shortP);
            double[] maL = TechnicalIndicators.sma(closes, longP);
            int cur = closes.length - 1;
            int prev = cur - 1;
            if (maS[prev] <= maL[prev] && maS[cur] > maL[cur]) {
                return StrategyTypes.TradeSignal.buy(ratio, "MA" + shortP + "上穿MA" + longP);
            }
            if (maS[prev] >= maL[prev] && maS[cur] < maL[cur]) {
                return StrategyTypes.TradeSignal.sell(1.0, "MA" + shortP + "下穿MA" + longP);
            }
            return StrategyTypes.TradeSignal.hold();
        };
    }
}
