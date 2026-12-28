package com.tickforge.quantlog.strategy;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class GridStrategy implements Strategy {

    @Override
    public String name() {
        return "GRID";
    }

    @Override
    public String displayName() {
        return "等比网格交易 (低买高卖)";
    }

    @Override
    public List<StrategyTypes.ParamSpec> paramSpecs() {
        return List.of(
                StrategyTypes.ParamSpec.ofDouble("gridStepPct", "网格间距(%)", 3.0, 0.5, 20.0, 0.5),
                StrategyTypes.ParamSpec.ofInt("gridLots", "每格交易手数", 2, 1, 100, 1),
                StrategyTypes.ParamSpec.ofInt("baseLookback", "基准锚定周期", 0, 0, 120, 1)
        );
    }

    @Override
    public Session createSession(Map<String, Object> params) {
        double stepPct = Strategy.doubleParam(params, "gridStepPct", 3.0) / 100.0;
        int gridLots = Strategy.intParam(params, "gridLots", 2);
        int baseLookback = Strategy.intParam(params, "baseLookback", 0);
        if (stepPct <= 0) {
            throw new IllegalArgumentException("网格间距必须大于 0");
        }
        return new Session() {
            private long lastGridLevel = 0L;
            private double anchorPrice = 0.0;

            @Override
            public StrategyTypes.TradeSignal onBar(List<BarView> bars, PositionSnapshot position) {
                if (bars.isEmpty()) return StrategyTypes.TradeSignal.hold();
                double close = bars.get(bars.size() - 1).closeFixed() / 10_000.0;
                if (anchorPrice == 0.0) {
                    anchorPrice = close;
                }
                // 当前价格相对锚点的网格层号：跌一层为 -1，涨一层为 +1
                long gridLevel = (long) Math.floor(Math.log(close / anchorPrice) / Math.log(1.0 + stepPct));
                long diff = gridLevel - lastGridLevel;
                if (diff <= -1) {
                    long dropGrids = Math.min(-diff, gridLots * 5L); // 单次回补上限防过度买入
                    lastGridLevel = gridLevel;
                    return StrategyTypes.TradeSignal.buyLots(dropGrids * gridLots, "下跌 " + (-diff) + " 格买入");
                } else if (diff >= 1) {
                    long riseGrids = Math.min(diff, gridLots * 5L);
                    lastGridLevel = gridLevel;
                    return StrategyTypes.TradeSignal.sellLots(riseGrids * gridLots, "上涨 " + diff + " 格卖出");
                }
                return StrategyTypes.TradeSignal.hold();
            }
        };
    }
}
