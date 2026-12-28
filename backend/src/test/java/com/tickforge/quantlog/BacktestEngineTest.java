package com.tickforge.quantlog;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.PriceScale;
import com.tickforge.market.rule.CnAShareRule;
import com.tickforge.quantlog.backtest.BacktestEngine;
import com.tickforge.quantlog.backtest.BacktestModels;
import com.tickforge.quantlog.strategy.BollStrategy;
import com.tickforge.quantlog.strategy.GridStrategy;
import com.tickforge.quantlog.strategy.MaCrossStrategy;
import com.tickforge.quantlog.strategy.RsiStrategy;
import com.tickforge.quantlog.strategy.Strategy;
import com.tickforge.quantlog.strategy.StrategyTypes;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class BacktestEngineTest {

    private static final Instrument MAIN_BOARD =
            new Instrument("600519.SH", "测试标的", Market.CN_A, "CNY", 100, 4, 1);

    private static long px(String s) {
        return PriceScale.toFixed(new BigDecimal(s));
    }

    private BacktestModels.Bar dailyBar(String date, String open, String close) {
        long ts = LocalDate.parse(date).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        long o = px(open);
        long c = px(close);
        return new BacktestModels.Bar(date, ts, o, Math.max(o, c), Math.min(o, c), c, 100_000L);
    }

    private BacktestModels.Bar minuteBar(String dt, String open, String close) {
        LocalDateTime ldt = LocalDateTime.parse(dt, java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        long ts = ldt.atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        long o = px(open);
        long c = px(close);
        return new BacktestModels.Bar(dt + ":00", ts, o, Math.max(o, c), Math.min(o, c), c, 10_000L);
    }

    private Strategy scriptedStrategy(Map<Integer, StrategyTypes.TradeSignal> bySliceSize) {
        return new Strategy() {
            @Override public String name() { return "SCRIPTED"; }
            @Override public String displayName() { return "脚本策略"; }
            @Override public List<StrategyTypes.ParamSpec> paramSpecs() { return List.of(); }
            @Override public Session createSession(Map<String, Object> params) {
                return (bars, position) -> bySliceSize.getOrDefault(bars.size(), StrategyTypes.TradeSignal.hold());
            }
        };
    }

    private BacktestModels.BacktestRequest req(String interval) {
        return new BacktestModels.BacktestRequest("600519.SH", interval, "SCRIPTED", Map.of(), null, null,
                new BigDecimal("1000000"), true, 0);
    }

    @Test
    void tSignalExecutesAtNextBarOpenNeverAtCurrentClose() {
        BacktestEngine engine = new BacktestEngine();
        List<BacktestModels.Bar> bars = List.of(
                dailyBar("2026-01-05", "10.00", "10.00"),
                dailyBar("2026-01-06", "10.00", "10.00"),
                dailyBar("2026-01-07", "10.00", "10.50"), // idx=2 收盘后产生买入信号（T=7 日收盘 10.50）
                dailyBar("2026-01-08", "11.23", "11.60")  // idx=3 T+1 开盘价 = 11.23（注意非 tick 0.01 问题这里 11.23 本身是 0.01 整数倍）
        );
        Strategy script = scriptedStrategy(Map.of(3, StrategyTypes.TradeSignal.buy(0.95, "T信号")));

        BacktestModels.Result result = engine.run(MAIN_BOARD, new CnAShareRule(), script, bars, req("1d"));

        assertThat(result.trades()).hasSize(1);
        BacktestModels.TradePoint t = result.trades().getFirst();
        assertThat(t.side()).isEqualTo("BUY");
        assertThat(t.barTime()).isEqualTo("2026-01-08"); // 绝不能是 01-07
        assertThat(t.price()).isEqualByComparingTo("11.23"); // 必须等于 T+1 开盘价 11.23，而非 T 收盘 10.50
        assertThat(t.qty() % 100).isZero();
        assertThat(t.fee().signum()).isPositive();
    }

    @Test
    void signalOnVeryLastBarIsNotExecutedBecauseNoTPlusOneExists() {
        BacktestEngine engine = new BacktestEngine();
        List<BacktestModels.Bar> bars = List.of(
                dailyBar("2026-01-05", "10.00", "10.00"),
                dailyBar("2026-01-06", "10.00", "10.10"),
                dailyBar("2026-01-07", "10.10", "10.20")
        );
        // 最后一根（size=3）给出 BUY 信号，没有 T+1 K 线 -> 绝不能成交
        Strategy script = scriptedStrategy(Map.of(3, StrategyTypes.TradeSignal.buy(0.95, "末根信号")));

        BacktestModels.Result result = engine.run(MAIN_BOARD, new CnAShareRule(), script, bars, req("1d"));
        assertThat(result.trades()).isEmpty();
        assertThat(result.summary().finalEquity()).isEqualByComparingTo(result.summary().initialCapital());
    }

    @Test
    void intradayBuyCannotSellSameDayUnderTPlusOne() {
        BacktestEngine engine = new BacktestEngine();
        List<BacktestModels.Bar> bars = List.of(
                minuteBar("2026-01-05 09:30", "10.00", "10.00"), // idx0 size=1 收盘产生 BUY
                minuteBar("2026-01-05 09:31", "10.00", "10.01"), // 09:31 开盘买入成交；size=2 收盘产生 SELL
                minuteBar("2026-01-05 09:32", "10.02", "10.03"), // 09:32 开盘 SELL 尝试执行：同日 T+1 锁仓，必须被拒绝
                minuteBar("2026-01-06 09:30", "10.05", "10.06")
        );
        Strategy script = scriptedStrategy(Map.of(
                1, StrategyTypes.TradeSignal.buy(0.5, "早盘买入"),
                2, StrategyTypes.TradeSignal.sell(1.0, "当日卖出尝试")
        ));

        BacktestModels.Result result = engine.run(MAIN_BOARD, new CnAShareRule(), script, bars, req("1m"));
        // 只有 1 笔买入成交，同日卖出因 T+1 被拒
        assertThat(result.trades()).hasSize(1);
        assertThat(result.trades().getFirst().side()).isEqualTo("BUY");
        assertThat(result.summary().rejectedOrders()).isEqualTo(1);
        assertThat(result.summary().endDate()).isEqualTo("2026-01-06 09:30:00");
    }

    @Test
    void builtInStrategiesRunAndConcurrentExecutionIsDeterministic() throws Exception {
        BacktestEngine engine = new BacktestEngine();
        CnAShareRule rule = new CnAShareRule();
        List<BacktestModels.Bar> bars = new ArrayList<>();
        double p = 10.0;
        LocalDate d = LocalDate.parse("2025-01-01");
        for (int i = 0; i < 180; i++) {
            // 正弦+趋势构造明确的多轮牛熊与超买卖波动，确保策略会触发交易
            p = 10.0 + 2.5 * Math.sin(i / 5.0) + (i % 17) * 0.03;
            String s = String.format("%.2f", p);
            bars.add(dailyBar(d.toString(), s, s));
            d = d.plusDays(1);
        }

        List<Strategy> strategies = List.of(
                new MaCrossStrategy(),
                new RsiStrategy(),
                new BollStrategy(),
                new GridStrategy()
        );
        for (Strategy s : strategies) {
            BacktestModels.BacktestRequest r = new BacktestModels.BacktestRequest(
                    s.name(), "1d", s.name(), s.paramSpecs().stream().collect(
                            java.util.stream.Collectors.toMap(StrategyTypes.ParamSpec::key, StrategyTypes.ParamSpec::defaultValue)),
                    null, null, new BigDecimal("500000"), true, 0);
            BacktestModels.Result result = engine.run(MAIN_BOARD, rule, s, bars, r);
            assertThat(result.equityCurve()).hasSize(180);
            assertThat(result.bars()).hasSize(180);
            assertThat(result.summary().barsCount()).isEqualTo(180);
            assertThat(result.summary().maxDrawdownPct().signum()).isGreaterThanOrEqualTo(0);
        }

        // 虚拟线程并发跑同一策略同一参数 20 次，结果必须完全一致（无共享可变状态泄漏）
        MaCrossStrategy ma = new MaCrossStrategy();
        Map<String, Object> params = Map.of("shortPeriod", 5, "longPeriod", 20, "positionPct", 0.95);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Callable<BigDecimal>> tasks = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                tasks.add(() -> engine.run(MAIN_BOARD, rule, ma, bars,
                        new BacktestModels.BacktestRequest("600519.SH", "1d", "MA_CROSS", params, null, null,
                                new BigDecimal("500000"), true, 0)).summary().finalEquity());
            }
            var results = executor.invokeAll(tasks).stream().map(f -> {
                try { return f.get(); } catch (Exception e) { throw new RuntimeException(e); }
            }).distinct().toList();
            assertThat(results).hasSize(1);
        } finally {
            executor.shutdown();
        }
    }
}
