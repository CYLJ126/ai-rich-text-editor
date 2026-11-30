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

public class ToolChatBudgetMigrationTest {

    @Test
    public void incrementalDdlMatchesBaselineAndDoesNotInventFundsForExistingRuns() throws Exception {
        var baseline = new ClassPathResource("arte-ai-ddl-mysql.sql");
        var migration = new ClassPathResource("arte-ai-tool-chat-budget-migration.sql");
        String full = baseline.getContentAsString(StandardCharsets.UTF_8), part = migration.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(schema(full.substring(full.indexOf("-- S4-04"), full.indexOf("-- S5-02"))), schema(part));
        var source = new H2ConnectionFactory(H2ConnectionConfiguration.builder()
                .url("mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1").username("sa").build());
        var db = DatabaseClient.create(source);
        try {
            new ResourceDatabasePopulator(baseline).populate(source).block();
            db.sql("DROP TABLE arte_ai_tool_chat_budget_allocation").then().block();
            db.sql("DROP TABLE arte_ai_tool_chat_budget").then().block();
            db.sql("INSERT INTO arte_ai_tool_chat_run(run_key,owner_key,idempotency_key,submission_digest,input_digest,input_snapshot,state_digest,state_snapshot,version,deadline) VALUES('legacy','owner','key','digest','digest','old-input','digest','old-state',0,9999)").then().block();
            new ResourceDatabasePopulator(migration).populate(source).block();
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_tool_chat_budget").mapValue(Long.class).one().block());
            assertEquals("old-input", db.sql("SELECT input_snapshot FROM arte_ai_tool_chat_run").mapValue(String.class).one().block());
            assertThrows(org.springframework.r2dbc.connection.init.ScriptException.class, () -> new ResourceDatabasePopulator(migration).populate(source).block());
        } finally {
            db.sql("DROP ALL OBJECTS").then().block();
        }
    }

    private static String schema(String sql) {
        return sql.replaceAll("(?m)^--[^\r\n]*", "")
                .replaceAll("(?i)\\s+comment\\s+'(?:''|[^'])*'", "")
                .replaceAll("\\s+", " ").trim();
    }
}
