package com.arte.app.platform.persistence;

import com.arte.ai.application.execution.LocalExecutionEventNotifier;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.config.AiExecutionProperties.DispatchLimits;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.pojo.execution.OutboxMessage;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.persistence.DispatchLimitStore;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService;
import com.arte.app.platform.ai.R2dbcExecutionOutboxStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class R2dbcDispatchLimitStoreTest {
    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final OutboxMessage.Kind DISPATCH = OutboxMessage.Kind.DISPATCH;
    private DatabaseClient database;
    private R2dbcExecutionOutboxStore first;
    private R2dbcExecutionOutboxStore second;

    @BeforeEach
    void setUp() {
        var connections = AiR2dbcTestDatabase.h2("mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("arte-ai-ddl-mysql.sql")).populate(connections).block(WAIT);
        var fixture = AiR2dbcTestDatabase.connect(connections);
        database = fixture.client();
        var settings = new AiExecutionProperties(true, false, 0, null, null, null, null);
        var budgets = new R2dbcBudgetSettlementService(database, fixture.transactions(), new JacksonExecutionRecordCodec(),
                new LocalExecutionEventNotifier());
        first = new R2dbcExecutionOutboxStore(database, fixture.transactions(), budgets, settings);
        second = new R2dbcExecutionOutboxStore(database, fixture.transactions(), budgets, settings);
    }

    @AfterEach
    void cleanUp() {
        if (database != null) database.sql("DROP ALL OBJECTS").then().block(WAIT);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void dispatchConcurrencyIsSharedAcrossWorkers(int dimension) {
        int[] concurrency = {100, 100, 100, 100};
        concurrency[dimension] = 1;
        var messages = pair(dimension);
        var one = messages.getFirst();
        var two = messages.getLast();
        var settings = limits(concurrency, new int[]{100, 100, 100, 100});

        assertTrue(first.acquireDispatchPermit(one, "model", settings).block(WAIT).granted());
        assertFalse(second.acquireDispatchPermit(two, dimension == 3 ? "model" : "other-model", settings).block(WAIT).granted());
        first.releaseDispatchPermit(one).block(WAIT);
        assertTrue(second.acquireDispatchPermit(two, "model", settings).block(WAIT).granted());
        second.releaseDispatchPermit(two).block(WAIT);
    }

    @Test
    void concurrentWorkersCannotExceedSharedGlobalDispatchLimit() {
        for (int i = 0; i < 8; i++) enqueue("parallel-" + i, new ExecutionOwner("tenant-" + i, "workspace", "user-" + i));
        var messages = first.claim(DISPATCH, "parallel-worker", LEASE, 10).block(WAIT);
        var settings = limits(new int[]{2, 100, 100, 100}, new int[]{100, 100, 100, 100});
        var decisions = Flux.fromIterable(messages).flatMap(message -> second.acquireDispatchPermit(message, "model", settings), 8)
                .collectList().block(WAIT);

        assertEquals(8, decisions.size());
        assertEquals(2, decisions.stream().filter(DispatchLimitStore.Decision::granted).count());
        assertEquals(2L, scalar("SELECT COUNT(*) FROM arte_ai_dispatch_permit"));
        assertEquals(8L, scalar("SELECT SUM(requests) FROM arte_ai_dispatch_rate"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void dispatchRateIsSharedAndDeniedRequestsConsumeNoQuota(int dimension) {
        int[] rates = {100, 100, 100, 100};
        rates[dimension] = 1;
        var messages = pair(dimension);
        var one = messages.getFirst();
        var two = messages.getLast();
        var settings = limits(new int[]{100, 100, 100, 100}, rates);

        assertTrue(first.acquireDispatchPermit(one, "model", settings).block(WAIT).granted());
        first.releaseDispatchPermit(one).block(WAIT);
        var rejected = second.acquireDispatchPermit(two, dimension == 3 ? "model" : "other-model", settings).block(WAIT);
        assertFalse(rejected.granted());
        assertTrue(rejected.retryAfter().isPositive());
        assertEquals(4L, scalar("SELECT SUM(requests) FROM arte_ai_dispatch_rate"));
        database.sql("UPDATE arte_ai_dispatch_rate SET starts_at=0").then().block(WAIT);
        assertTrue(second.acquireDispatchPermit(two, "model", settings).block(WAIT).granted());
        second.releaseDispatchPermit(two).block(WAIT);
    }

    @Test
    void expiredPermitsRecoverAndStaleWorkerCannotReleaseNewPermit() {
        enqueue("permit-fencing", new ExecutionOwner("tenant", "workspace", "user"));
        var message = first.claim(DISPATCH, "old-worker", LEASE, 1).block(WAIT).getFirst();
        var settings = limits(new int[]{1, 1, 1, 1}, new int[]{100, 100, 100, 100});
        assertTrue(first.acquireDispatchPermit(message, "model", settings).block(WAIT).granted());
        assertTrue(first.acquireDispatchPermit(message, "model", settings).block(WAIT).granted());
        assertEquals(4L, scalar("SELECT SUM(requests) FROM arte_ai_dispatch_rate"));

        var renewed = first.renewClaim(message, LEASE.multipliedBy(2)).block(WAIT).value();
        assertEquals(renewed.leaseExpiresAt().toEpochMilli(), scalar("SELECT lease_until FROM arte_ai_dispatch_permit"));
        database.sql("UPDATE arte_ai_outbox SET lease_until=0 WHERE kind='DISPATCH'").then()
                .then(database.sql("UPDATE arte_ai_dispatch_permit SET lease_until=0").then()).block(WAIT);
        var current = second.claim(DISPATCH, "new-worker", LEASE, 1).block(WAIT).getFirst();
        assertTrue(second.acquireDispatchPermit(current, "model", settings).block(WAIT).granted());
        first.releaseDispatchPermit(message).block(WAIT);
        assertEquals(current.fencingToken(), scalar("SELECT token FROM arte_ai_dispatch_permit"));
        second.releaseDispatchPermit(current).block(WAIT);
        assertEquals(0L, scalar("SELECT COUNT(*) FROM arte_ai_dispatch_permit"));
    }

    private List<OutboxMessage> pair(int dimension) {
        enqueue("first", new ExecutionOwner("tenant", "workspace-a", "alice"));
        enqueue("second", new ExecutionOwner(dimension == 1 || dimension == 2 ? "tenant" : "other-tenant",
                "workspace-b", dimension == 2 ? "alice" : "bob"));
        var claimed = first.claim(DISPATCH, "scope-worker", LEASE, 10).block(WAIT);
        return List.of(claimed.stream().filter(message -> message.invocationId().equals("first")).findFirst().orElseThrow(),
                claimed.stream().filter(message -> message.invocationId().equals("second")).findFirst().orElseThrow());
    }

    private void enqueue(String execution, ExecutionOwner owner) {
        database.sql("""
                        INSERT INTO arte_ai_outbox (message_key, invocation_key, invocation_id, owner_tenant, owner_workspace,
                            owner_subject, kind, sequence_no, worker_id, token, lease_until, delivered)
                        VALUES (:key, :invocation, :execution, :tenant, :workspace, :subject, 'DISPATCH', 0, NULL, 0, 0, 0)
                        """)
                .bind("key", CanonicalJson.key(execution, DISPATCH.name(), "0")).bind("invocation", CanonicalJson.key(execution))
                .bind("execution", execution).bind("tenant", owner.tenantId()).bind("workspace", owner.workspaceId())
                .bind("subject", owner.subjectId()).then().block(WAIT);
    }

    private long scalar(String sql) {
        return database.sql(sql).mapValue(Long.class).one().block(WAIT);
    }

    private static DispatchLimits limits(int[] concurrency, int[] rates) {
        return new DispatchLimits(true, concurrency[0], concurrency[1], concurrency[2], concurrency[3],
                rates[0], rates[1], rates[2], rates[3], Duration.ofMinutes(1));
    }
}
