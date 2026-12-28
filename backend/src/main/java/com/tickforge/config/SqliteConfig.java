package com.tickforge.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@Configuration
public class SqliteConfig {

    @Bean
    public DataSource dataSource(
            @Value("${tickforge.db.path:./data/tickforge.db}") String dbPath,
            @Value("${tickforge.db.pool-size:4}") int poolSize
    ) throws IOException {
        Path path = Path.of(dbPath).toAbsolutePath();
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }

        SQLiteConfig sqliteConfig = new SQLiteConfig();
        sqliteConfig.setJournalMode(SQLiteConfig.JournalMode.WAL);
        sqliteConfig.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        sqliteConfig.setBusyTimeout(5000);
        sqliteConfig.enforceForeignKeys(true);

        SQLiteDataSource sqliteDataSource = new SQLiteDataSource(sqliteConfig);
        sqliteDataSource.setUrl("jdbc:sqlite:" + path);

        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("tickforge-sqlite-pool");
        hikari.setDataSource(sqliteDataSource);
        // 写库统一走独立异步单写线程；WAL 模式允许读连接与写事务并发，连接池给读接口留余量
        hikari.setMaximumPoolSize(poolSize);
        hikari.setMinimumIdle(1);
        HikariDataSource ds = new HikariDataSource(hikari);
        SchemaMigrator.migrate(ds);
        return ds;
    }
}
