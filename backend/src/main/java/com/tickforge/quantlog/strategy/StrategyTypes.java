package com.tickforge.quantlog.strategy;

import java.util.List;

public final class StrategyTypes {

    private StrategyTypes() {
    }

    public record ParamSpec(
            String key,
            String label,
            String type, // int / double / select
            Object defaultValue,
            double min,
            double max,
            double step,
            List<String> options
    ) {
        public static ParamSpec ofInt(String key, String label, int def, int min, int max, int step) {
            return new ParamSpec(key, label, "int", def, min, max, step, null);
        }

        public static ParamSpec ofDouble(String key, String label, double def, double min, double max, double step) {
            return new ParamSpec(key, label, "double", def, min, max, step, null);
        }

        public static ParamSpec ofSelect(String key, String label, String def, List<String> options) {
            return new ParamSpec(key, label, "select", def, 0, 0, 0, options);
        }
    }

    public enum Action {BUY, SELL, HOLD}

    public record TradeSignal(Action action, double positionRatio, long fixedLots, String reason) {
        public static TradeSignal hold() {
            return new TradeSignal(Action.HOLD, 0.0, 0L, "");
        }

        public static TradeSignal buy(double ratio, String reason) {
            return new TradeSignal(Action.BUY, ratio, 0L, reason);
        }

        public static TradeSignal sell(double ratio, String reason) {
            return new TradeSignal(Action.SELL, ratio, 0L, reason);
        }

        public static TradeSignal buyLots(long lots, String reason) {
            return new TradeSignal(Action.BUY, 0.0, lots, reason);
        }

        public static TradeSignal sellLots(long lots, String reason) {
            return new TradeSignal(Action.SELL, 0.0, lots, reason);
        }
    }
}
