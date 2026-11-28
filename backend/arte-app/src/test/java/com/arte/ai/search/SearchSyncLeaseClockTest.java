package com.arte.ai.search;

import com.arte.ai.pojo.search.SearchSync.Kind;
import com.arte.ai.pojo.search.SearchSync.Lease;
import com.arte.ai.pojo.search.SearchSync.Unit;
import com.arte.ai.pojo.search.SearchSync.Work;
import com.arte.ai.pojo.search.SearchSync.LostLease;
import com.arte.app.platform.ai.R2dbcConversationSearchSyncStore;
import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import com.arte.app.platform.persistence.PlatformJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SearchSyncLeaseClockTest {
    private static final String GENERATION = "clock-test-g01";
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final Duration LEASE_TIME = Duration.ofSeconds(60);
    private SearchSyncFixture fixture;
    private SearchSqlProbe probe;
    private R2dbcConversationSearchSyncStore store;
    private Lease lease;

    @BeforeEach
    void setup() {
        fixture = new SearchSyncFixture();
        probe = new SearchSqlProbe(fixture.database.client().getConnectionFactory());
        var database = AiR2dbcTestDatabase.connect(probe);
        store = new R2dbcConversationSearchSyncStore(database.client(), database.transactions(), new PlatformJson(),
                SearchSyncFixture.properties("clock-test", GENERATION));
        store.register(GENERATION, "v2").block(WAIT);
        lease = store.acquire(GENERATION, "owner", LEASE_TIME).block(WAIT);
        probe.statements.clear();
    }

    @AfterEach
    void cleanup() {
        fixture.close();
    }

    @Test
    void expiredLeaseCannotBeRenewedAfterTheRowIsLocked() {
        long now = store.now().block(WAIT);
        fixture.jdbc.update("UPDATE arte_ai_search_generation SET lease_until=? WHERE generation=?", now - 100, GENERATION);
        probe.statements.clear();
        assertThrows(LostLease.class, () -> store.renew(lease, LEASE_TIME).block(WAIT));
        assertTrue(probe.statements.getFirst().endsWith("FOR UPDATE"));
        assertTrue(clockQuery(probe.statements.get(1)));
        assertTrue(probe.statements.stream().noneMatch(sql -> sql.startsWith("UPDATE")));
        assertEquals(now - 100, fixture.jdbc.queryForObject("SELECT lease_until FROM arte_ai_search_generation WHERE generation=?",
                Long.class, GENERATION));
    }

    @Test
    void guardReadsDatabaseTimeAfterTakingTheLock() {
        assertEquals(4, store.checkpoints(lease).block(WAIT).size());
        assertEquals(3, probe.statements.size());
        assertTrue(probe.statements.getFirst().endsWith("FOR UPDATE"));
        assertTrue(clockQuery(probe.statements.get(1)));
        assertTrue(probe.statements.getLast().contains("FROM arte_ai_search_checkpoint"));
    }

    @Test
    void renewalDeadlineUsesTheWriteClockInsteadOfAnOldReadSample() {
        long before = store.now().block(WAIT);
        probe.prepare = sql -> clockQuery(sql) ? sampledTime(before - 10_000) : sql;
        store.renew(lease, LEASE_TIME).block(WAIT);
        long until = fixture.jdbc.queryForObject("SELECT lease_until FROM arte_ai_search_generation WHERE generation=?", Long.class, GENERATION);
        assertTrue(until >= before + LEASE_TIME.toMillis());
    }

    @Test
    void retryContinueAndSuccessTimesComeFromTheirWriteStatements() {
        var unit = new Unit(Kind.C, "a".repeat(64));
        store.discovered(lease, "C", List.of(unit), unit.key(), false, Duration.ZERO).block(WAIT);
        var work = store.pending(lease, 1).block(WAIT).getFirst();
        long before = store.now().block(WAIT);
        long oldSample = before - 10_000;
        probe.prepare = sql -> clockQuery(sql) ? sampledTime(oldSample) : sql;
        store.fail(lease, work, "TEST_RETRY", Duration.ofSeconds(1)).block(WAIT);
        long retry = fixture.jdbc.queryForObject("SELECT next_at FROM arte_ai_search_work WHERE generation=?", Long.class, GENERATION);
        assertTrue(retry >= before + 1000);
        assertTrue(store.pending(lease, 1).block(WAIT).isEmpty());
        assertEquals(retry, store.schedule(lease).block(WAIT).nextWorkAt());
        store.continueWork(lease, work, Duration.ofSeconds(2)).block(WAIT);
        assertTrue(fixture.jdbc.queryForObject("SELECT next_at FROM arte_ai_search_work WHERE generation=?", Long.class, GENERATION) >= before + 2000);
        store.complete(lease, work, null).block(WAIT);
        assertTrue(fixture.jdbc.queryForObject("SELECT last_success_at FROM arte_ai_search_generation WHERE generation=?", Long.class, GENERATION) >= before);
        assertNull(store.schedule(lease).block(WAIT).nextWorkAt());
    }

    @Test
    void guardRejectsWrongWorkerAndFence() {
        assertThrows(LostLease.class, () -> store.checkpoints(new Lease(GENERATION, "other", lease.fence())).block(WAIT));
        assertThrows(LostLease.class, () -> store.checkpoints(new Lease(GENERATION, lease.worker(), lease.fence() - 1)).block(WAIT));
    }

    @Test
    void leaseExpiringDuringEnqueueRollsBackReconciliationWorkAndCheckpoint() {
        long now = store.now().block(WAIT);
        fixture.jdbc.update("UPDATE arte_ai_search_generation SET lease_until=? WHERE generation=?", now - 100, GENERATION);
        var samples = new AtomicInteger();
        probe.prepare = sql -> clockQuery(sql) ? sampledTime(samples.getAndIncrement() == 0 ? now - 1000 : now) : sql;
        var work = new Work(new Unit(Kind.C, "b".repeat(64)), null, false, 0);
        assertThrows(LostLease.class, () -> store.reconcileDiscovered(lease, List.of(work), work.unit().taskKey(),
                true, Duration.ofSeconds(1)).block(WAIT));
        assertEquals(2, samples.get());
        assertEquals(0L, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_search_work", Long.class));
        assertEquals(0L, fixture.jdbc.queryForObject(
                "SELECT rounds FROM arte_ai_search_checkpoint WHERE generation=? AND lane='E'", Long.class, GENERATION));
    }

    private static boolean clockQuery(String sql) {
        return sql.startsWith("SELECT CAST(CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))") && !sql.contains(" AS database_now");
    }

    private static String sampledTime(long millis) {
        return "SELECT CAST(" + millis + " AS BIGINT)";
    }
}
