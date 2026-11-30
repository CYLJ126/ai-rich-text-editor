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
 * 新装基线与 S3-03 增量的三张核对表一致，增量不掩盖重复部署或结构漂移。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 10:48 ✾
 */
public class ToolOutcomeMigrationTest {

    @Test
    public void incrementalDdlMatchesBaselineAndUpgradesAnExistingDatabase() throws Exception {
        var baseline = new ClassPathResource("arte-ai-ddl-mysql.sql");
        var migration = new ClassPathResource("arte-ai-tool-outcome-migration.sql");
        String full = baseline.getContentAsString(StandardCharsets.UTF_8), incremental = migration.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(full.substring(full.indexOf("create table arte_ai_tool_outcome_check"), full.indexOf("-- S3-05")).trim(), incremental.substring(incremental.indexOf("create table arte_ai_tool_outcome_check")).trim());
        var ds = new H2ConnectionFactory(H2ConnectionConfiguration.builder()
                .url("mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1").username("sa").build());
        var db = DatabaseClient.create(ds);
        try {
            new ResourceDatabasePopulator(baseline).populate(ds).block();
            for (String table : new String[]{"arte_ai_tool_outcome_review_command", "arte_ai_tool_outcome_review", "arte_ai_tool_outcome_evidence", "arte_ai_tool_outcome_check", "arte_ai_tool_outcome_scan"})
                db.sql("DROP TABLE " + table).then().block();
            new ResourceDatabasePopulator(migration).populate(ds).block();
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_tool_outcome_check").mapValue(Long.class).one().block());
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_tool_outcome_evidence").mapValue(Long.class).one().block());
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_tool_outcome_scan").mapValue(Long.class).one().block());
            assertThrows(org.springframework.r2dbc.connection.init.ScriptException.class, () -> new ResourceDatabasePopulator(migration).populate(ds).block());
        } finally {
            db.sql("DROP ALL OBJECTS").then().block();
        }
    }
}
