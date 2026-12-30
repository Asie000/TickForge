package com.tickforge.quantlog.backtest;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.PriceScale;
import com.tickforge.market.InstrumentCatalog;
import com.tickforge.market.bar.KlineHistoryService;
import com.tickforge.market.bar.RealTimeBarAggregator;
import com.tickforge.market.rule.MarketRule;
import com.tickforge.persistence.TradingRuntimeService;
import com.tickforge.quantlog.strategy.Strategy;
import com.tickforge.quantlog.strategy.StrategyTypes;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Service
public class BacktestService {

    private static final Logger log = LoggerFactory.getLogger(BacktestService.class);
    private static final int MAX_OPT_COMBINATIONS = 64;
    /** 全局最多同时运行的参数寻优请求数，防止多次并发调参压满 CPU/内存 */
    private static final int MAX_CONCURRENT_OPTIMIZE_RUNS = 2;
    private static final long OPT_QUEUE_TIMEOUT_SECONDS = 30L;

    private final ExecutorService backtestExecutor;
    private final Semaphore optimizeSlots = new Semaphore(MAX_CONCURRENT_OPTIMIZE_RUNS, true);

    private final JdbcTemplate jdbc;
    private final InstrumentCatalog catalog;
    private final TradingRuntimeService runtime;
    private final KlineHistoryService klineHistoryService;
    private final BacktestEngine engine;
    private final BacktestHistoryRepository repository;
    private final Map<Market, MarketRule> ruleMap = new HashMap<>();
    private final Map<String, Strategy> strategyMap = new HashMap<>();

    public BacktestService(
            DataSource dataSource,
            InstrumentCatalog catalog,
            TradingRuntimeService runtime,
            KlineHistoryService klineHistoryService,
            BacktestEngine engine,
            BacktestHistoryRepository repository,
            List<MarketRule> rules,
            List<Strategy> strategies
    ) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.catalog = catalog;
        this.runtime = runtime;
        this.klineHistoryService = klineHistoryService;
        this.engine = engine;
        this.repository = repository;
        for (MarketRule r : rules) ruleMap.put(r.market(), r);
        for (Strategy s : strategies) strategyMap.put(s.name(), s);
        int workers = Math.min(8, Math.max(2, Runtime.getRuntime().availableProcessors() / 2));
        this.backtestExecutor = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "tickforge-opt-worker");
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    public void shutdown() {
        backtestExecutor.shutdownNow();
    }

    public List<Map<String, Object>> strategiesMetadata() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Strategy s : strategyMap.values()) {
            Map<String, Object> m = new HashMap<>();
            m.put("name", s.name());
            m.put("label", s.displayName());
            m.put("paramSpecs", s.paramSpecs());
            out.add(m);
        }
        out.sort((a, b) -> String.valueOf(a.get("name")).compareTo(String.valueOf(b.get("name"))));
        return out;
    }

    public BacktestModels.Result runBacktest(BacktestModels.BacktestRequest req) {
        Instrument ins = resolveInstrument(req.symbol());
        String interval = normalizeInterval(req.interval());
        MarketRule rule = requireRule(ins.market());
        Strategy strategy = requireStrategy(req.strategy());
        List<BacktestModels.Bar> bars = loadBars(ins, interval, req.startDate(), req.endDate());
        if (bars.size() < 2) {
            throw new IllegalArgumentException("可用历史 K 线不足（仅 " + bars.size() + " 根），请放宽起止日期或先预灌数据");
        }

        BacktestModels.BacktestRequest fullReq = new BacktestModels.BacktestRequest(
                ins.symbol(), interval, strategy.name(), req.params(), req.startDate(), req.endDate(),
                req.initialCapital(), req.strictLimitFill(), req.slippageTicks());
        BacktestModels.Result result = engine.run(ins, rule, strategy, bars, fullReq);
        long runId = repository.save(result, result.params());
        return new BacktestModels.Result(runId, result.summary(), result.params(),
                result.equityCurve(), result.trades(), result.bars());
    }

    public List<BacktestModels.OptimizeItem> optimize(BacktestModels.OptimizeRequest req) {
        long totalCombinations = countCombinations(req.grid());
        if (totalCombinations > MAX_OPT_COMBINATIONS) {
            throw new IllegalArgumentException("参数组合总数 " + totalCombinations + " 超过单次寻优上限 "
                    + MAX_OPT_COMBINATIONS + "，请缩小参数网格范围后重试");
        }

        Instrument ins = resolveInstrument(req.symbol());
        String interval = normalizeInterval(req.interval());
        MarketRule rule = requireRule(ins.market());
        Strategy strategy = requireStrategy(req.strategy());
        List<BacktestModels.Bar> bars = loadBars(ins, interval, req.startDate(), req.endDate());
        if (bars.size() < 10) {
            throw new IllegalArgumentException("参数寻优至少需要 10 根历史 K 线");
        }
        List<Map<String, Object>> combos = cartesianParams(req.baseParams(), req.grid());

        boolean acquired = false;
        try {
            try {
                acquired = optimizeSlots.tryAcquire(OPT_QUEUE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("参数寻优排队被中断", e);
            }
            if (!acquired) {
                throw new IllegalArgumentException("当前并发寻优任务已满（上限 " + MAX_CONCURRENT_OPTIMIZE_RUNS
                        + " 个寻优批次），请稍后重试");
            }

            // 共享有界守护线程池并发执行（引擎每次运行内部状态完全隔离），不随请求无限新建执行器
            List<BacktestModels.OptimizeItem> items = new ArrayList<>();
            try {
                List<java.util.concurrent.Callable<BacktestModels.OptimizeItem>> tasks = new ArrayList<>();
                for (Map<String, Object> combo : combos) {
                    tasks.add(() -> {
                        try {
                            BacktestModels.BacktestRequest sub = new BacktestModels.BacktestRequest(
                                    ins.symbol(), interval, strategy.name(), combo, req.startDate(), req.endDate(),
                                    req.initialCapital(), true, 0);
                            BacktestModels.Result r = engine.run(ins, rule, strategy, bars, sub);
                            return new BacktestModels.OptimizeItem(combo, r.summary());
                        } catch (IllegalArgumentException e) {
                            return null; // 参数组合非法（如快线周期>=慢线周期）自动跳过
                        }
                    });
                }
                List<Future<BacktestModels.OptimizeItem>> futures = backtestExecutor.invokeAll(tasks);
                for (Future<BacktestModels.OptimizeItem> f : futures) {
                    try {
                        BacktestModels.OptimizeItem item = f.get();
                        if (item != null) items.add(item);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("参数寻优结果被中断", e);
                    } catch (java.util.concurrent.ExecutionException e) {
                        Throwable cause = e.getCause() != null ? e.getCause() : e;
                        log.warn("参数寻优子任务异常跳过: {}", cause.getMessage());
                    }
                }

                items.sort((a, b) -> {
                    BigDecimal sa = a.summary().sharpeRatio();
                    BigDecimal sb = b.summary().sharpeRatio();
                    if (sa == null && sb == null) return 0;
                    if (sa == null) return 1;
                    if (sb == null) return -1;
                    return sb.compareTo(sa);
                });
                return items;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("参数寻优被中断", e);
            }
        } finally {
            if (acquired) optimizeSlots.release();
        }
    }

    private long countCombinations(Map<String, List<Object>> grid) {
        if (grid == null || grid.isEmpty()) return 1L;
        long total = 1L;
        for (List<Object> values : grid.values()) {
            if (values == null || values.isEmpty()) continue;
            long size = values.size();
            if (total > Long.MAX_VALUE / size) {
                return Long.MAX_VALUE; // 饱和，避免溢出成负数绕过校验
            }
            total *= size;
        }
        return total;
    }

    private List<Map<String, Object>> cartesianParams(Map<String, Object> baseParams, Map<String, List<Object>> grid) {
        List<Map<String, Object>> result = new ArrayList<>();
        Map<String, Object> base = baseParams == null ? new HashMap<>() : new HashMap<>(baseParams);
        if (grid == null || grid.isEmpty()) {
            result.add(base);
            return result;
        }
        List<Map.Entry<String, List<Object>>> entries = new ArrayList<>(grid.entrySet());
        entries.removeIf(e -> e.getValue() == null || e.getValue().isEmpty());
        buildCombinations(entries, 0, base, result);
        return result.stream().limit(MAX_OPT_COMBINATIONS).toList();
    }

    private void buildCombinations(List<Map.Entry<String, List<Object>>> entries, int idx,
                                   Map<String, Object> current, List<Map<String, Object>> out) {
        if (out.size() >= MAX_OPT_COMBINATIONS) return;
        if (idx >= entries.size()) {
            out.add(new HashMap<>(current));
            return;
        }
        var e = entries.get(idx);
        for (Object val : e.getValue()) {
            current.put(e.getKey(), val);
            buildCombinations(entries, idx + 1, current, out);
            if (out.size() >= MAX_OPT_COMBINATIONS) break;
        }
    }

    public Map<String, Object> dataRange(String symbol, String interval) {
        String sym = symbol.toUpperCase(java.util.Locale.ROOT);
        String iv = normalizeInterval(interval);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT MIN(bar_time) AS min_t, MAX(bar_time) AS max_t, COUNT(*) AS cnt
                FROM ohlcv_bar WHERE symbol=? AND interval=? AND source='HISTORY'
                """, sym, iv);
        Map<String, Object> out = new HashMap<>(rows.getFirst());
        out.put("symbol", sym);
        out.put("interval", iv);
        return out;
    }

    public List<Map<String, Object>> recentRuns(int limit) {
        return repository.listRecent(Math.min(100, Math.max(1, limit)));
    }

    public BacktestModels.Result runDetail(long id) {
        BacktestModels.Result r = repository.findById(id);
        if (r == null) {
            throw new IllegalArgumentException("回测记录不存在: " + id);
        }
        return r;
    }

    public Map<String, Object> deleteRun(long id) {
        if (!repository.deleteById(id)) {
            throw new IllegalArgumentException("回测记录不存在: " + id);
        }
        return Map.of("ok", true, "id", id);
    }

    /**
     * 历史 K 线加载：优先读本地 SQLite 缓存；覆盖不足时自动从腾讯/东财拉取并写入缓存，绝不触碰模拟盘实时图。
     */
    public List<BacktestModels.Bar> loadBars(Instrument ins, String interval, String startDate, String endDate) {
        Map<String, BacktestModels.Bar> merged = new TreeMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT bar_time, open_price, high_price, low_price, close_price, volume FROM ohlcv_bar "
                        + "WHERE symbol=? AND interval=? AND source='HISTORY' ORDER BY bar_time ASC", ins.symbol(), interval)) {
            String bt = String.valueOf(row.get("bar_time"));
            merged.put(bt, new BacktestModels.Bar(
                    bt,
                    barTimeToMs(bt, ins.market()),
                    PriceScale.toFixed(new BigDecimal(String.valueOf(row.get("open_price")))),
                    PriceScale.toFixed(new BigDecimal(String.valueOf(row.get("high_price")))),
                    PriceScale.toFixed(new BigDecimal(String.valueOf(row.get("low_price")))),
                    PriceScale.toFixed(new BigDecimal(String.valueOf(row.get("close_price")))),
                    ((Number) row.get("volume")).longValue()
            ));
        }

        List<BacktestModels.Bar> localFiltered = filterRange(merged.values(), startDate, endDate);
        String minLocal = localFiltered.isEmpty() ? null : localFiltered.get(0).barTime().substring(0, 10);
        String sDate = startDate != null && !startDate.isBlank() ? startDate.substring(0, 10) : null;
        boolean rangeStartsBeforeLocal = sDate != null && minLocal != null
                && LocalDate.parse(sDate).isBefore(LocalDate.parse(minLocal).plusDays(7));

        if (localFiltered.size() < 20 || (rangeStartsBeforeLocal && "1d".equals(interval))) {
            List<RealTimeBarAggregator.BarPoint> fetched = klineHistoryService.fetchForBacktest(
                    ins, interval, startDate, endDate, 1000);
            if (!fetched.isEmpty()) {
                // 写入历史缓存表（走异步单写线程），不修改实时图表
                runtime.enqueueBarPersistence(fetched);
                for (RealTimeBarAggregator.BarPoint p : fetched) {
                    merged.put(p.barTime(), new BacktestModels.Bar(
                            p.barTime(),
                            barTimeToMs(p.barTime(), ins.market()),
                            PriceScale.toFixed(p.open()),
                            PriceScale.toFixed(p.high()),
                            PriceScale.toFixed(p.low()),
                            PriceScale.toFixed(p.close()),
                            p.volume()
                    ));
                }
            }
        }
        return filterRange(merged.values(), startDate, endDate);
    }

    private List<BacktestModels.Bar> filterRange(Iterable<BacktestModels.Bar> bars, String startDate, String endDate) {
        String s = startDate == null || startDate.isBlank() ? null : startDate.substring(0, 10);
        String e = endDate == null || endDate.isBlank() ? null : endDate.substring(0, 10);
        List<BacktestModels.Bar> out = new ArrayList<>();
        for (BacktestModels.Bar b : bars) {
            String day = b.barTime().substring(0, 10);
            if (s != null && day.compareTo(s) < 0) continue;
            if (e != null && day.compareTo(e) > 0) continue;
            out.add(b);
        }
        out.sort(Comparator.comparingLong(BacktestModels.Bar::timestampMs));
        return out;
    }

    private long barTimeToMs(String barTime, Market market) {
        ZoneId zone = market == Market.US ? ZoneId.of("America/New_York")
                : market == Market.HK ? ZoneId.of("Asia/Hong_Kong") : ZoneId.of("Asia/Shanghai");
        if (barTime.length() == 10) {
            return LocalDate.parse(barTime).atStartOfDay(zone).toInstant().toEpochMilli();
        }
        LocalDateTime dt = LocalDateTime.parse(barTime, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm[:ss]"));
        return dt.atZone(zone).toInstant().toEpochMilli();
    }

    private Instrument resolveInstrument(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("symbol 不能为空");
        }
        return runtime.ensureInstrumentRegistered(symbol.toUpperCase(java.util.Locale.ROOT));
    }

    private MarketRule requireRule(Market market) {
        MarketRule r = ruleMap.get(market);
        if (r == null) throw new IllegalArgumentException("未配置市场规则: " + market);
        return r;
    }

    private Strategy requireStrategy(String name) {
        Strategy s = strategyMap.get(name);
        if (s == null) throw new IllegalArgumentException("未知策略: " + name + "，可选 " + strategyMap.keySet());
        return s;
    }

    private String normalizeInterval(String interval) {
        if (interval == null || interval.isBlank()) return "1d";
        return switch (interval) {
            case "1m", "5m", "1d" -> interval;
            default -> throw new IllegalArgumentException("回测周期仅支持 1d / 5m / 1m");
        };
    }
}
