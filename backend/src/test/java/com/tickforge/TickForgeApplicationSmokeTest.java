package com.tickforge;

import com.tickforge.matching.MatchingEngineService;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TickForgeApplicationSmokeTest {

    private static Path tempDir;

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) throws IOException {
        tempDir = Files.createTempDirectory("tickforge-spring-smoke");
        registry.add("tickforge.db.path", () -> tempDir.resolve("smoke.db").toString());
        registry.add("tickforge.matching.journal-path", () -> tempDir.resolve("smoke-journal.jsonl").toString());
        registry.add("tickforge.matching.ring-buffer-size", () -> "1024");
    }

    @Autowired
    private MatchingEngineService matchingEngineService;

    @Autowired
    private DataSource dataSource;

    @Test
    void contextLoadsWithMatchingEngineAndSqliteDataSource() {
        assertThat(matchingEngineService).isNotNull();
        assertThat(((HikariDataSource) dataSource).getMaximumPoolSize()).isEqualTo(4);
    }
}
