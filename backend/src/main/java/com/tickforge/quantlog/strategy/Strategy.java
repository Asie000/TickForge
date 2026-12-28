package com.tickforge.quantlog.strategy;

import java.util.List;
import java.util.Map;

public interface Strategy {

    String name();

    String displayName();

    List<StrategyTypes.ParamSpec> paramSpecs();

    /**
     * 每次回测运行创建独立会话，内部可变状态绝不跨线程共享（支持虚拟线程并发回测）
     */
    Session createSession(Map<String, Object> params);

    interface Session {
        /**
         * 信号评估：bars 仅包含 <= 当前 T 根的历史切片（不可修改列表，也拿不到任何未来数据），
         * 返回信号将在 T+1 根开盘价撮合。
         */
        StrategyTypes.TradeSignal onBar(List<BarView> bars, PositionSnapshot position);

        interface PositionSnapshot {
            long totalQty();

            long availableQty();
        }
    }

    /**
     * 回测切片内的只读单根 K 线视图
     */
    record BarView(String barTime, long openFixed, long highFixed, long lowFixed, long closeFixed, long volume) {
    }

    static int intParam(Map<String, Object> params, String key, int def) {
        Object v = params.get(key);
        if (v == null) return def;
        return (int) Math.round(Double.parseDouble(String.valueOf(v)));
    }

    static double doubleParam(Map<String, Object> params, String key, double def) {
        Object v = params.get(key);
        if (v == null) return def;
        return Double.parseDouble(String.valueOf(v));
    }
}
