package com.arte.ai.persistence;

import io.r2dbc.h2.H2ConnectionConfiguration;
import io.r2dbc.h2.H2ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.r2dbc.core.DatabaseClient;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 人工核对增量、基线与原 S3-04 数据兼容；部署 SQL 不进入运行时。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 12:28 ✾
 */
public class ToolReviewMigrationTest {

    @Test
    public void incrementalSchemaMatchesBaselineAndPreservesOriginalTables() throws Exception {
        var baseline = new ClassPathResource("arte-ai-ddl-mysql.sql");
        var migration = new ClassPathResource("arte-ai-tool-review-migration.sql");
        String full = baseline.getContentAsString(StandardCharsets.UTF_8), part = migration.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(full.substring(full.indexOf("-- S3-05"), full.indexOf("-- S4-02")).trim(), part.trim());
        var ds = new H2ConnectionFactory(H2ConnectionConfiguration.builder()
                .url("mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1").username("sa").build());
        var db = DatabaseClient.create(ds);
        try {
            new ResourceDatabasePopulator(baseline).populate(ds).block();
            db.sql("DROP TABLE arte_ai_tool_outcome_review_command").then().block();
            db.sql("DROP TABLE arte_ai_tool_outcome_review").then().block();
            db.sql("DROP INDEX ix_tool_outcome_scope").then().block();
            new ResourceDatabasePopulator(migration).populate(ds).block();
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_tool_outcome_review_command").mapValue(Long.class).one().block());
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_tool_outcome_check").mapValue(Long.class).one().block());
            assertThrows(org.springframework.r2dbc.connection.init.ScriptException.class, () -> new ResourceDatabasePopulator(migration).populate(ds).block());
        } finally {
            db.sql("DROP ALL OBJECTS").then().block();
        }
    }
}
