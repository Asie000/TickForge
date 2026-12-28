package com.tickforge.config;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.List;

/**
 * 幂等数据库迁移：先为旧库补齐新增列，再执行 schema.sql（含依赖新列的索引），
 * 并清理早期版本误写入 ohlcv_bar 的实时随机游走 K 线（只保留 HISTORY 来源）。
 */
@Component
public class SchemaMigrator {

    private final DataSource dataSource;

    public SchemaMigrator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public void migrate() {
        migrate(dataSource);
    }

    public static synchronized void migrate(DataSource ds) {
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        ensureColumn(jdbc, "ohlcv_bar", "source", "TEXT NOT NULL DEFAULT 'REALTIME'");
        ensureColumn(jdbc, "trade_execution", "exec_key", "TEXT");
        ensureColumn(jdbc, "orders", "filled_amount", "TEXT NOT NULL DEFAULT '0'");

        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);

        // 清理历史版本 periodicSnapshotFlush 写入的 REALTIME 柱，防止 Mock 随机游走污染回测与历史图
        jdbc.update("DELETE FROM ohlcv_bar WHERE source IS NULL OR source <> 'HISTORY'");
    }

    private static void ensureColumn(JdbcTemplate jdbc, String table, String column, String ddlType) {
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?",
                Integer.class, table);
        if (exists == null || exists == 0) {
            return; // 全新表由 schema.sql 直接按最新结构创建
        }
        List<String> cols = jdbc.queryForList("PRAGMA table_info(" + table + ")")
                .stream()
                .map(r -> String.valueOf(r.get("name")))
                .toList();
        if (!cols.contains(column)) {
            jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + ddlType);
        }
    }
}
