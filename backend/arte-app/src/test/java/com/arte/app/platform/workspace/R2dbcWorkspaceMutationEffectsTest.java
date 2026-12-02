package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import com.arte.app.platform.persistence.R2dbcPublicOutboxStore;
import com.arte.core.pojo.platform.AuditEntry;
import com.arte.core.pojo.platform.CommandScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.FetchSpec;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class R2dbcWorkspaceMutationEffectsTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final Instant OBSERVED = Instant.parse("2026-10-10T10:00:00.123456Z");
    private static final String ACTION = "workspace:changed";
    private AiR2dbcTestDatabase db;

    @BeforeEach
    void setup() {
        db = AiR2dbcTestDatabase.connect(AiR2dbcTestDatabase.h2("mem:workspace_effects_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        db.execute("""
                CREATE TABLE arte_platform_audit (
                    id VARCHAR(256) PRIMARY KEY, actor_subject_id VARCHAR(256) NOT NULL, tenant_id VARCHAR(256),
                    workspace_id VARCHAR(256), action VARCHAR(128) NOT NULL, operation_id VARCHAR(256) NOT NULL, reason VARCHAR(1024) NOT NULL,
                    occurred_sec BIGINT NOT NULL, occurred_nano INT NOT NULL)
                """);
        db.execute("""
                CREATE TABLE arte_platform_outbox (
                    id VARCHAR(256) PRIMARY KEY, event_type VARCHAR(128), event VARCHAR, occurred_sec BIGINT,
                    occurred_nano INT, state INT, attempts BIGINT, available_at TIMESTAMP(6))
                """);
        db.execute("CREATE TABLE business_write (id INTEGER PRIMARY KEY)");
    }

    @AfterEach
    void cleanup() {
        db.execute("DROP ALL OBJECTS");
    }

    @Test
    void auditAndEventRequireAnActiveTransactionAndPreserveNullableScopeAndTimePrecision() {
        var effects = effects(db.client(), "outbox-global", "audit-global", "outbox-tenant", "audit-tenant", "outbox-space", "audit-space");
        var scopes = List.of(new CommandScope(null, null), new CommandScope("tenant", null), new CommandScope("tenant", "space"));
        assertThrows(IllegalStateException.class, () -> append(effects, scopes.getFirst()).block(WAIT));
        assertEquals(0L, count("arte_platform_audit"));
        assertEquals(0L, count("arte_platform_outbox"));

        db.transactions().required(() -> Flux.fromIterable(scopes).concatMap(scope -> append(effects, scope)).then()).block(WAIT);
        assertEquals(3L, count("arte_platform_outbox"));
        var rows = db.sql("SELECT * FROM arte_platform_audit ORDER BY id")
                .map((row, metadata) -> new AuditEntry(row.get("id", String.class), row.get("actor_subject_id", String.class),
                        new CommandScope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                        row.get("action", String.class), row.get("operation_id", String.class), row.get("reason", String.class),
                        Instant.ofEpochSecond(row.get("occurred_sec", Long.class), row.get("occurred_nano", Integer.class))))
                .all().collectList().block(WAIT);
        assertEquals(List.of(
                new AuditEntry("audit-global", "actor", scopes.get(0), ACTION, "operation", "", OBSERVED),
                new AuditEntry("audit-space", "actor", scopes.get(2), ACTION, "operation", "", OBSERVED),
                new AuditEntry("audit-tenant", "actor", scopes.get(1), ACTION, "operation", "", OBSERVED)), rows);
    }

    @Test
    void caughtDuplicateAuditRollsBackBusinessWriteAndBothOutboxEvents() {
        var scope = new CommandScope("tenant", "space");
        var effects = effects(db.client(), "saved-event", "saved-audit", "new-event", "new-audit", "conflict-event", "saved-audit");
        db.transactions().required(() -> append(effects, scope)).block(WAIT);
        var rollback = assertThrows(IllegalStateException.class, () -> db.transactions().required(() ->
                        db.sql("INSERT INTO business_write VALUES (1)").then()
                                .then(append(effects, scope))
                                .then(append(effects, scope).onErrorResume(DuplicateKeyException.class, ignored -> Mono.empty())))
                .block(WAIT));
        assertEquals("App R2DBC transaction is marked rollback-only", rollback.getMessage());
        assertEquals(0L, count("business_write"));
        assertEquals(List.of("saved-audit"), db.sql("SELECT id FROM arte_platform_audit").mapValue(String.class).all().collectList().block(WAIT));
        assertEquals(List.of("saved-event"), db.sql("SELECT id FROM arte_platform_outbox").mapValue(String.class).all().collectList().block(WAIT));
    }

    @Test
    @SuppressWarnings("unchecked")
    void zeroAuditRowsRollBackBusinessAndOutboxEvenWhenTheCallerHandlesTheError() {
        DatabaseClient auditDatabase = mock(DatabaseClient.class, withSettings().mockMaker(MockMakers.PROXY));
        DatabaseClient.GenericExecuteSpec auditInsert = mock(DatabaseClient.GenericExecuteSpec.class,
                withSettings().mockMaker(MockMakers.PROXY));
        FetchSpec<Map<String, Object>> result = mock(FetchSpec.class, withSettings().mockMaker(MockMakers.PROXY));
        when(auditDatabase.sql(anyString())).thenReturn(auditInsert);
        when(auditInsert.bind(anyString(), any())).thenReturn(auditInsert);
        when(auditInsert.fetch()).thenReturn(result);
        when(result.rowsUpdated()).thenReturn(Mono.just(0L));
        var effects = effects(auditDatabase, "zero-event", "zero-audit");
        var rollback = assertThrows(IllegalStateException.class, () -> db.transactions().required(() ->
                db.sql("INSERT INTO business_write VALUES (1)").then()
                        .then(append(effects, new CommandScope("tenant", "space"))
                                .onErrorResume(IllegalStateException.class, failure -> {
                                    assertEquals("Mandatory audit entry was not persisted", failure.getMessage());
                                    return Mono.empty();
                                }))).block(WAIT));
        assertEquals("App R2DBC transaction is marked rollback-only", rollback.getMessage());
        assertEquals(0L, count("business_write"));
        assertEquals(0L, count("arte_platform_audit"));
        assertEquals(0L, count("arte_platform_outbox"));
    }

    private R2dbcWorkspaceMutationEffects effects(DatabaseClient auditDatabase, String... ids) {
        var pendingIds = new ArrayDeque<>(List.of(ids));
        return new R2dbcWorkspaceMutationEffects(auditDatabase, db.transactions(),
                new R2dbcPublicOutboxStore(db.client(), db.transactions()), pendingIds::removeFirst,
                Clock.fixed(OBSERVED, ZoneOffset.UTC));
    }

    private static Mono<Void> append(R2dbcWorkspaceMutationEffects effects, CommandScope scope) {
        return effects.append("actor", scope, ACTION, "operation", 4, Map.of("state", "ACTIVE"));
    }

    private long count(String table) {
        return db.scalar("SELECT COUNT(*) FROM " + table, Long.class);
    }
}
