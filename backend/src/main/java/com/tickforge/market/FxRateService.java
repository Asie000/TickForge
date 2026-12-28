package com.tickforge.market;

import com.tickforge.market.feed.HttpQuoteSupport;
import jakarta.annotation.PreDestroy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 汇率快照服务：CNY 折算视图用，启动从 SQLite 读快照，后台定时用腾讯外汇行情刷新（不阻塞启动）。
 */
@Service
public class FxRateService {

    private final JdbcTemplate jdbc;
    private final Map<String, BigDecimal> rates = new ConcurrentHashMap<>();
    private final HttpClient client = HttpQuoteSupport.newHttpClient();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tickforge-fx-refresh");
        t.setDaemon(true);
        return t;
    });

    public FxRateService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        rates.put("CNY_CNY", BigDecimal.ONE);
        rates.put("HKD_CNY", new BigDecimal("0.8520"));
        rates.put("USD_CNY", new BigDecimal("6.6808"));
    }

    public void initFromDatabase() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT pair, rate FROM fx_rate");
            for (Map<String, Object> row : rows) {
                rates.put(String.valueOf(row.get("pair")), new BigDecimal(String.valueOf(row.get("rate"))));
            }
        } catch (Exception ignored) {
        }
        persistDefaults();
        scheduler.scheduleWithFixedDelay(this::refreshFromTencentSafe, 2, 300, TimeUnit.SECONDS);
    }

    public BigDecimal toCnyRate(String currency) {
        if ("CNY".equals(currency)) {
            return BigDecimal.ONE;
        }
        return rates.getOrDefault(currency + "_CNY", BigDecimal.ONE);
    }

    public Map<String, BigDecimal> allRates() {
        return Map.copyOf(rates);
    }

    private void persistDefaults() {
        for (Map.Entry<String, BigDecimal> e : rates.entrySet()) {
            try {
                jdbc.update("INSERT INTO fx_rate(pair, rate, updated_at) VALUES(?,?,datetime('now','localtime')) "
                        + "ON CONFLICT(pair) DO UPDATE SET rate=excluded.rate, updated_at=excluded.updated_at",
                        e.getKey(), e.getValue().toPlainString());
            } catch (Exception ignored) {
            }
        }
    }

    private void refreshFromTencentSafe() {
        try {
            String body = HttpQuoteSupport.getString(client, "https://qt.gtimg.cn/q=whHKDCNY,whUSDCNY",
                    HttpQuoteSupport.GBK, null);
            for (String line : body.split(";")) {
                int eq = line.indexOf("=\"");
                if (eq < 0) {
                    continue;
                }
                String[] p = line.substring(eq + 2).replace("\"", "").split("~");
                if (p.length < 5) {
                    continue;
                }
                String pair = p[2].equals("HKDCNY") ? "HKD_CNY" : p[2].equals("USDCNY") ? "USD_CNY" : null;
                if (pair != null) {
                    BigDecimal rate = new BigDecimal(p[3]);
                    if (rate.signum() > 0) {
                        rates.put(pair, rate);
                    }
                }
            }
            persistDefaults();
        } catch (Exception ignored) {
            // 汇率拉取失败沿用上次快照，不影响交易主链路
        }
    }

    @PreDestroy
    public void close() {
        scheduler.shutdownNow();
    }
}
