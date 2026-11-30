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

public class ToolChatHistoryMigrationTest {

    @Test
    public void existingInvocationGateIsPreservedAndNewBaselineEqualsIncrementalDdl() throws Exception {
        var baseline = new ClassPathResource("arte-ai-ddl-mysql.sql");
        var migration = new ClassPathResource("arte-ai-tool-chat-history-migration.sql");
        String full = baseline.getContentAsString(StandardCharsets.UTF_8), part = migration.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(full.substring(full.indexOf("-- S4-03"), full.indexOf("-- S4-04")).trim(), part.trim());
        var source = new H2ConnectionFactory(H2ConnectionConfiguration.builder()
                .url("mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1").username("sa").build());
        var db = DatabaseClient.create(source);
        try {
            new ResourceDatabasePopulator(baseline).populate(source).block();
            db.sql("DROP TABLE arte_ai_tool_chat_run_event").then().block();
            db.sql("DROP TABLE arte_ai_tool_chat_link").then().block();
            db.sql("ALTER TABLE arte_ai_conversation DROP COLUMN active_kind").then().block();
            db.sql("INSERT INTO arte_ai_conversation(id_key,owner_key,version_no,active_invocation,workspace_snapshot) VALUES('conv','owner',4,'old-invocation','old-snapshot')").then().block();
            new ResourceDatabasePopulator(migration).populate(source).block();
            assertEquals("INVOCATION", db.sql("SELECT active_kind FROM arte_ai_conversation").mapValue(String.class).one().block());
            assertEquals("old-invocation", db.sql("SELECT active_invocation FROM arte_ai_conversation").mapValue(String.class).one().block());
            assertEquals("old-snapshot", db.sql("SELECT workspace_snapshot FROM arte_ai_conversation").mapValue(String.class).one().block());
        } finally {
            db.sql("DROP ALL OBJECTS").then().block();
        }
    }
}
