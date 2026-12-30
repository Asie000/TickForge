package com.tickforge.quantlog.backtest;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 回测历史持久化：独立单写线程执行 INSERT（不与撮合或 WS 线程共享写库），详情存 JSON 便于一键回放曲线与买卖点
 */
@Repository
public class BacktestHistoryRepository {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tickforge-backtest-db");
        t.setDaemon(true);
        return t;
    });

    private final org.springframework.transaction.support.TransactionTemplate txTemplate;

    public BacktestHistoryRepository(DataSource dataSource, ObjectMapper objectMapper) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.objectMapper = objectMapper;
        this.txTemplate = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        com.tickforge.config.SchemaMigrator.migrate(dataSource);
    }

    public long save(BacktestModels.Result result, Map<String, Object> params) {
        Future<Long> future = writer.submit(() -> {
            String runJson;
            String paramsJson;
            String equityJson;
            String tradesJson;
            String barsJson;
            try {
                runJson = objectMapper.writeValueAsString(result.summary());
                paramsJson = objectMapper.writeValueAsString(params);
                equityJson = objectMapper.writeValueAsString(result.equityCurve());
                tradesJson = objectMapper.writeValueAsString(result.trades());
                barsJson = objectMapper.writeValueAsString(result.bars());
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("序列化回测结果失败", e);
            }
            return txTemplate.execute(status -> {
            BacktestModels.Summary s = result.summary();
            org.springframework.jdbc.support.GeneratedKeyHolder kh = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.update(conn -> {
                java.sql.PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO backtest_run(strategy_name, symbol, interval, start_date, end_date, params_json,
                            initial_capital, final_equity, total_return_pct, max_drawdown_pct, sharpe_ratio, win_rate_pct)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                        """, java.sql.Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, s.strategy());
                ps.setString(2, s.symbol());
                ps.setString(3, s.interval());
                ps.setString(4, s.startDate());
                ps.setString(5, s.endDate());
                ps.setString(6, paramsJson);
                ps.setString(7, s.initialCapital().toPlainString());
                ps.setString(8, s.finalEquity().toPlainString());
                ps.setString(9, s.totalReturnPct().toPlainString());
                ps.setString(10, s.maxDrawdownPct().toPlainString());
                ps.setString(11, s.sharpeRatio() != null ? s.sharpeRatio().toPlainString() : null);
                ps.setString(12, s.winRatePct() != null ? s.winRatePct().toPlainString() : null);
                return ps;
            }, kh);
            long id = kh.getKey().longValue();
            jdbc.update("""
                    INSERT INTO backtest_result_detail(run_id, summary_json, equity_json, trades_json, bars_json)
                    VALUES (?,?,?,?,?)
                    ON CONFLICT(run_id) DO UPDATE SET summary_json=excluded.summary_json, equity_json=excluded.equity_json,
                        trades_json=excluded.trades_json, bars_json=excluded.bars_json
                    """, id, runJson, equityJson, tradesJson, barsJson);
            return id;
            });
        });
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("保存回测结果失败: " + e.getMessage(), e);
        }
    }

    public List<Map<String, Object>> listRecent(int limit) {
        return jdbc.queryForList("""
                SELECT id, strategy_name, symbol, interval, start_date, end_date, initial_capital, final_equity,
                       total_return_pct, max_drawdown_pct, sharpe_ratio, win_rate_pct, created_at
                FROM backtest_run ORDER BY id DESC LIMIT ?
                """, limit);
    }

    public BacktestModels.Result findById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM backtest_result_detail WHERE run_id=?", id);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> row = rows.getFirst();
        try {
            BacktestModels.Summary summary = objectMapper.readValue(
                    String.valueOf(row.get("summary_json")), BacktestModels.Summary.class);
            List<BacktestModels.EquityPoint> equity = objectMapper.readValue(
                    String.valueOf(row.get("equity_json")), new TypeReference<>() {});
            List<BacktestModels.TradePoint> trades = objectMapper.readValue(
                    String.valueOf(row.get("trades_json")), new TypeReference<>() {});
            List<BacktestModels.BarOut> bars = objectMapper.readValue(
                    String.valueOf(row.get("bars_json")), new TypeReference<>() {});
            Map<String, Object> params = jdbc.queryForList("SELECT params_json FROM backtest_run WHERE id=?", id)
                    .stream().findFirst()
                    .map(r -> r.get("params_json"))
                    .map(String::valueOf)
                    .map(this::readMap)
                    .orElse(Map.of());
            return new BacktestModels.Result(id, summary, params, equity, trades, bars);
        } catch (Exception e) {
            throw new IllegalStateException("读取回测详情失败: " + e.getMessage(), e);
        }
    }

    public boolean deleteById(long id) {
        Future<Integer> future = writer.submit(() ->
                txTemplate.execute(status -> {
                    jdbc.update("DELETE FROM backtest_result_detail WHERE run_id=?", id);
                    return jdbc.update("DELETE FROM backtest_run WHERE id=?", id);
                })
        );
        try {
            Integer deleted = future.get(10, TimeUnit.SECONDS);
            return deleted != null && deleted > 0;
        } catch (Exception e) {
            throw new IllegalStateException("删除回测记录失败: " + e.getMessage(), e);
        }
    }

    private Map<String, Object> readMap(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    @PreDestroy
    public void close() {
        writer.shutdownNow();
    }
}
