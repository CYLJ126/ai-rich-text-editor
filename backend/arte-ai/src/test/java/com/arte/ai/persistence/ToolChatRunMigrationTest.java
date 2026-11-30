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

public class ToolChatRunMigrationTest {

    @Test
    public void incrementalDdlMatchesBaselineAndCanBeAppliedToAnExistingDatabase() throws Exception {
        var baseline = new ClassPathResource("arte-ai-ddl-mysql.sql");
        var migration = new ClassPathResource("arte-ai-tool-chat-run-migration.sql");
        String full = baseline.getContentAsString(StandardCharsets.UTF_8), part = migration.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(full.substring(full.indexOf("-- S4-02"), full.indexOf("-- S4-03")).trim(), part.trim());
        var source = new H2ConnectionFactory(H2ConnectionConfiguration.builder()
                .url("mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1").username("sa").build());
        var db = DatabaseClient.create(source);
        try {
            new ResourceDatabasePopulator(baseline).populate(source).block();
            for (String table : new String[]{"arte_ai_tool_chat_budget_allocation", "arte_ai_tool_chat_budget", "arte_ai_tool_chat_link", "arte_ai_tool_chat_run_event", "arte_ai_tool_chat_run_command", "arte_ai_tool_chat_run_step", "arte_ai_tool_chat_run_work", "arte_ai_tool_chat_run"})
                db.sql("DROP TABLE " + table).then().block();
            new ResourceDatabasePopulator(migration).populate(source).block();
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_tool_chat_run").mapValue(Long.class).one().block());
            assertThrows(org.springframework.r2dbc.connection.init.ScriptException.class, () -> new ResourceDatabasePopulator(migration).populate(source).block());
        } finally {
            db.sql("DROP ALL OBJECTS").then().block();
        }
    }
}
