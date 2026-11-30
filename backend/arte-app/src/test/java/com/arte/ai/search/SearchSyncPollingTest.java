package com.arte.ai.search;

import com.arte.ai.application.search.ConversationSearchSyncWorker;
import com.arte.ai.pojo.search.SearchSync.Checkpoint;
import com.arte.ai.pojo.search.SearchSync.Kind;
import com.arte.ai.pojo.search.SearchSync.LostLease;
import com.arte.ai.pojo.search.SearchSync.Unit;
import com.arte.ai.spi.search.ConversationSearchSyncStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.scheduler.Schedulers;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.arte.ai.search.SearchSyncFixture.properties;
import static org.junit.jupiter.api.Assertions.*;

public class SearchSyncPollingTest {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String G = "search-test-g01";
    private SearchSyncFixture f;
    private StoreProbe probe;

    @BeforeEach
    public void setup() {
        f = new SearchSyncFixture();
        probe = new StoreProbe();
    }

    @AfterEach
    public void cleanup() {
        f.close();
    }

    private ConversationSearchSyncWorker worker(ConversationSearchSyncStore.Reactive store) {
        return new ConversationSearchSyncWorker(f.source, store, new SearchSyncWorkerTest.MemoryWriter(), properties("search-test", G), Schedulers.immediate());
    }

    @Test
    public void registersOnceAndReadsFreshCheckpointsOncePerTick() {
        var worker = worker(probe.store);
        worker.tick(G, Schedulers.immediate()).block(WAIT);
        f.execute("UPDATE arte_ai_search_checkpoint SET rounds=41,next_at=? WHERE generation=? AND lane='C'", Long.MAX_VALUE, G);
        worker.tick(G, Schedulers.immediate()).block(WAIT);
        assertEquals(1, probe.calls("register"));
        assertEquals(2, probe.calls("acquire"));
        assertEquals(2, probe.calls("checkpoints"));
        assertEquals(0, probe.calls("checkpoint"));
        assertEquals(41, probe.lastCheckpoints.get("C").rounds());
    }

    @Test
    public void failedInitializationIsRetriedAndRestartRevalidatesWithoutResettingProgress() {
        var worker = worker(probe.store);
        probe.registrationFailures.set(1);
        assertThrows(IllegalStateException.class, () -> worker.tick(G, Schedulers.immediate()).block(WAIT));
        assertEquals(0, probe.calls("acquire"));
        worker.tick(G, Schedulers.immediate()).block(WAIT);
        worker.tick(G, Schedulers.immediate()).block(WAIT);
        assertEquals(2, probe.calls("register"));
        f.execute("UPDATE arte_ai_search_checkpoint SET rounds=9,next_at=? WHERE generation=?", Long.MAX_VALUE, G);
        worker(probe.store).tick(G, Schedulers.immediate()).block(WAIT);
        assertEquals(3, probe.calls("register"));
        assertTrue(probe.lastCheckpoints.values().stream().allMatch(cp -> cp.rounds() == 9));
    }

    @Test
    public void changingGenerationRevalidatesAndKeepsProgressIsolated() {
        var worker = worker(probe.store);
        worker.tick(G, Schedulers.immediate()).block(WAIT);
        f.execute("UPDATE arte_ai_search_checkpoint SET rounds=7,next_at=? WHERE generation=?", Long.MAX_VALUE, G);
        worker.tick("search-test-g02", Schedulers.immediate()).block(WAIT);
        worker.tick("search-test-g02", Schedulers.immediate()).block(WAIT);
        assertEquals(2, probe.calls("register"));
        worker.tick(G, Schedulers.immediate()).block(WAIT);
        assertEquals(3, probe.calls("register"));
        assertTrue(probe.lastCheckpoints.values().stream().allMatch(cp -> cp.rounds() == 7));
    }

    @Test
    public void competingInstanceCannotUseCachedInitializationAsLeaseOwnership() {
        var worker = worker(probe.store);
        worker.tick(G, Schedulers.immediate()).block(WAIT);
        var other = f.store.acquire(G, "other-instance", Duration.ofSeconds(60)).block(WAIT);
        assertNotNull(other);
        var skipped = worker.tick(G, Schedulers.immediate()).block(WAIT);
        assertFalse(skipped.acquired());
        assertEquals(1, probe.calls("register"));
        assertEquals(1, probe.calls("checkpoints"));
        f.store.release(other).block(WAIT);
        assertTrue(worker.tick(G, Schedulers.immediate()).block(WAIT).acquired());
        assertEquals(2, probe.calls("checkpoints"));
    }

    @Test
    public void checkpointSnapshotRejectsStaleLeaseAndMissingLane() {
        f.store.register(G, "v2").block(WAIT);
        var old = f.store.acquire(G, "old", Duration.ofSeconds(60)).block(WAIT);
        f.execute("UPDATE arte_ai_search_generation SET lease_until=0 WHERE generation=?", G);
        var current = f.store.acquire(G, "current", Duration.ofSeconds(60)).block(WAIT);
        assertThrows(LostLease.class, () -> f.store.checkpoints(old).block(WAIT));
        assertEquals(4, f.store.checkpoints(current).block(WAIT).size());
        f.execute("DELETE FROM arte_ai_search_checkpoint WHERE generation=? AND lane='I'", G);
        assertThrows(IllegalStateException.class, () -> f.store.checkpoints(current).block(WAIT));
        f.store.release(current).block(WAIT);
    }

    @Test
    public void concurrentInitializationLeavesOneGenerationAndReusesTheRegistration() throws Exception {
        var worker = worker(probe.store);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var results = List.of(pool.submit(() -> {
                        start.await();
                        return worker.tick(G, Schedulers.immediate()).block(WAIT);
                    }),
                    pool.submit(() -> {
                        start.await();
                        return worker.tick(G, Schedulers.immediate()).block(WAIT);
                    }));
            start.countDown();
            for (var result : results) result.get(5, TimeUnit.SECONDS);
            assertEquals(2, probe.calls("acquire"));
            assertEquals(1L, f.scalar("SELECT COUNT(*) FROM arte_ai_search_generation WHERE generation=?", Long.class, G));
            assertEquals(4L, f.scalar("SELECT COUNT(*) FROM arte_ai_search_checkpoint WHERE generation=?", Long.class, G));
            int registrations = probe.calls("register");
            worker.tick(G, Schedulers.immediate()).block(WAIT);
            assertEquals(registrations, probe.calls("register"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void steadyIdleTickIncludesQueueDeadlineReadWithOneCheckpointReadAndNoRegistration() {
        var queries = new SearchSqlProbe(f.database.client().getConnectionFactory());
        var database = com.arte.app.platform.persistence.AiR2dbcTestDatabase.connect(queries);
        var store = new com.arte.app.platform.ai.R2dbcConversationSearchSyncStore(database.client(), database.transactions(),
                new com.arte.app.platform.persistence.PlatformJson(), properties("search-test", G));
        var worker = worker(store);
        worker.tick(G, Schedulers.immediate()).block(WAIT);
        f.execute("UPDATE arte_ai_search_checkpoint SET rounds=1,next_at=? WHERE generation=?", Long.MAX_VALUE, G);
        queries.statements.clear();
        worker.tick(G, Schedulers.immediate()).block(WAIT);
        assertEquals(19, queries.statements.size(), queries.statements.toString());
        assertEquals(1, queries.statements.stream().filter(sql -> sql.contains("lane IN ('C','T','I','E')")).count());
        assertTrue(queries.statements.stream().noneMatch(sql -> sql.startsWith("INSERT IGNORE")));
    }

    @Test
    public void retryDeadlineIncludesFutureWorkAndIgnoresCompletedTasks() {
        f.store.register(G, "v2").block(WAIT);
        var lease = f.store.acquire(G, "deadline", Duration.ofSeconds(60)).block(WAIT);
        assertNull(f.store.schedule(lease).mapNotNull(schedule -> schedule.nextWorkAt()).block(WAIT));
        var units = List.of(new Unit(Kind.C, "a".repeat(64)), new Unit(Kind.C, "b".repeat(64)));
        f.store.discovered(lease, "C", units, units.getLast().key(), false, Duration.ZERO).block(WAIT);
        var pending = f.store.pending(lease, 2).block(WAIT);
        f.store.fail(lease, pending.getFirst(), "TEST_RETRY", Duration.ofSeconds(10)).block(WAIT);
        f.store.fail(lease, pending.getLast(), "TEST_RETRY", Duration.ofSeconds(20)).block(WAIT);
        assertTrue(f.store.pending(lease, 2).block(WAIT).isEmpty());
        long first = f.store.schedule(lease).mapNotNull(schedule -> schedule.nextWorkAt()).block(WAIT);
        assertTrue(first > f.store.now().block(WAIT));
        f.store.complete(lease, pending.getFirst(), null).block(WAIT);
        assertTrue(f.store.schedule(lease).mapNotNull(schedule -> schedule.nextWorkAt()).block(WAIT) > first);
        f.store.release(lease).block(WAIT);
        assertThrows(LostLease.class, () -> f.store.schedule(lease).mapNotNull(schedule -> schedule.nextWorkAt()).block(WAIT));
    }

    @Test
    public void lifecycleUsesTheLongerDelayOnlyAfterACompleteQuietRound() {
        var clock = reactor.test.scheduler.VirtualTimeScheduler.getOrSet();
        var lifecycle = new com.arte.ai.config.ConversationSearchScanLifecycle(worker(probe.store), properties("search-test", G),
                Schedulers.immediate());
        try {
            lifecycle.start();
            assertEquals(1, probe.calls("acquire"));
            clock.advanceTimeBy(Duration.ofMillis(100));
            assertEquals(2, probe.calls("acquire"));
            clock.advanceTimeBy(Duration.ofMillis(100));
            assertEquals(3, probe.calls("acquire"));
            clock.advanceTimeBy(Duration.ofMillis(199));
            assertEquals(3, probe.calls("acquire"));
            f.conversation("after-idle", "new title");
            f.due();
            clock.advanceTimeBy(Duration.ofMillis(1));
            assertEquals(4, probe.calls("acquire"));
            assertEquals(Long.valueOf(1), f.scalar("SELECT COUNT(*) FROM arte_ai_search_entry", Long.class));
            clock.advanceTimeBy(Duration.ofMillis(99));
            assertEquals(4, probe.calls("acquire"));
            clock.advanceTimeBy(Duration.ofMillis(1));
            assertEquals(5, probe.calls("acquire"));
            lifecycle.stop();
            clock.advanceTimeBy(Duration.ofSeconds(10));
            assertEquals(5, probe.calls("acquire"));
        } finally {
            lifecycle.stop();
            reactor.test.scheduler.VirtualTimeScheduler.reset();
        }
    }

    @Test
    public void lifecycleBacksOffFailedTicksAndResumesAtActiveIntervalAfterRecovery() {
        var clock = reactor.test.scheduler.VirtualTimeScheduler.getOrSet();
        probe.registrationFailures.set(2);
        var lifecycle = new com.arte.ai.config.ConversationSearchScanLifecycle(worker(probe.store), properties("search-test", G),
                Schedulers.immediate());
        try {
            lifecycle.start();
            assertEquals(1, probe.calls("register"));
            clock.advanceTimeBy(Duration.ofMillis(99));
            assertEquals(1, probe.calls("register"));
            clock.advanceTimeBy(Duration.ofMillis(1));
            assertEquals(2, probe.calls("register"));
            clock.advanceTimeBy(Duration.ofMillis(199));
            assertEquals(2, probe.calls("register"));
            clock.advanceTimeBy(Duration.ofMillis(1));
            assertEquals(3, probe.calls("register"));
            assertEquals(1, probe.calls("acquire"));
            clock.advanceTimeBy(Duration.ofMillis(100));
            assertEquals(2, probe.calls("acquire"));
            assertEquals(3, probe.calls("register"));
        } finally {
            lifecycle.stop();
            reactor.test.scheduler.VirtualTimeScheduler.reset();
        }
    }

    @Test
    public void backfillOnlyLifecycleStopsWhenAllCheckpointsAndWorkAreComplete() {
        var clock = reactor.test.scheduler.VirtualTimeScheduler.getOrSet();
        var base = properties("search-test", G);
        var config = new com.arte.ai.config.AiSearchProperties(true, false, false, true, false, base.index(), null, null, base.sync());
        var worker = new ConversationSearchSyncWorker(f.source, probe.store, new SearchSyncWorkerTest.MemoryWriter(), config, Schedulers.immediate());
        var lifecycle = new com.arte.ai.config.ConversationSearchScanLifecycle(worker, config, Schedulers.immediate());
        try {
            lifecycle.start();
            clock.advanceTimeBy(Duration.ofSeconds(5));
            int ticks = probe.calls("acquire");
            assertTrue(ticks >= 4);
            assertEquals("READY", f.store.status(G).block(WAIT).state());
            clock.advanceTimeBy(Duration.ofSeconds(10));
            assertEquals(ticks, probe.calls("acquire"));
        } finally {
            lifecycle.stop();
            reactor.test.scheduler.VirtualTimeScheduler.reset();
        }
    }

    private final class StoreProbe {
        final Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
        final AtomicInteger registrationFailures = new AtomicInteger();
        volatile Map<String, Checkpoint> lastCheckpoints;
        final ConversationSearchSyncStore.Reactive store = (ConversationSearchSyncStore.Reactive) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{ConversationSearchSyncStore.Reactive.class}, (proxy, method, args) -> {
                    return reactor.core.publisher.Mono.defer(() -> {
                    counts.computeIfAbsent(method.getName(), name -> new AtomicInteger()).incrementAndGet();
                    if (method.getName().equals("register") && registrationFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0)
                        return reactor.core.publisher.Mono.error(new IllegalStateException("Injected initialization failure"));
                    try {
                        var result = (reactor.core.publisher.Mono<?>) method.invoke(f.store, args);
                        return method.getName().equals("checkpoints") ? result.doOnNext(value -> {
                            @SuppressWarnings("unchecked") var checkpoints = (Map<String, Checkpoint>) value;
                            lastCheckpoints = checkpoints;
                        }) : result;
                    } catch (InvocationTargetException error) {
                        return reactor.core.publisher.Mono.error(error.getCause());
                    } catch (IllegalAccessException error) {
                        return reactor.core.publisher.Mono.error(error);
                    }
                    });
                });

        int calls(String name) {
            return counts.getOrDefault(name, new AtomicInteger()).get();
        }
    }
}
