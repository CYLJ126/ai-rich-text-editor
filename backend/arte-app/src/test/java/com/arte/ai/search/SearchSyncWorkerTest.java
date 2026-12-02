package com.arte.ai.search;

import com.arte.ai.application.execution.LocalExecutionEventNotifier;
import com.arte.ai.application.search.ConversationSearchSyncWorker;
import com.arte.ai.pojo.search.ConversationSearch;
import com.arte.ai.pojo.search.SearchIndexRecord;
import com.arte.ai.pojo.search.SearchSync.*;
import com.arte.ai.spi.search.ConversationSearchSource;
import com.arte.ai.spi.search.ConversationSearchWriter;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService;
import com.arte.app.platform.ai.R2dbcConversationContentVisibility;
import com.arte.app.platform.ai.R2dbcConversationSearchSource;
import com.arte.app.platform.ai.R2dbcExecutionResultStore;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.binding.BindMarkersFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.arte.ai.search.SearchSyncFixture.OWNER;
import static com.arte.ai.search.SearchSyncFixture.properties;
import static com.arte.ai.serialization.CanonicalJson.key;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

public class SearchSyncWorkerTest {
    private static final Duration WAIT = Duration.ofSeconds(10);
    SearchSyncFixture f;
    MemoryWriter writer;
    ConversationSearchSyncWorker worker;
    static final String G = "search-test-g01";

    @BeforeEach
    public void setup() {
        f = new SearchSyncFixture();
        writer = new MemoryWriter();
        worker = new ConversationSearchSyncWorker(f.source, f.store, writer, properties("search-test", G), Schedulers.immediate());
    }

    @AfterEach
    public void cleanup() {
        f.close();
    }

    void tick(int n) {
        for (int i = 0; i < n; i++) {
            f.due();
            worker.tick(G, Schedulers.immediate()).block(WAIT);
        }
    }

    void history() {
        f.conversation("conv", "old title");
        f.turn("conv", "turn", "用户问题", List.of("first", "second"));
        f.invocation("conv", "turn", "first", "保留部分回答", true, true);
        f.invocation("conv", "turn", "second", "完整新回答", false, true);
    }

    @Test
    public void tickMetricsDistinguishChangedEntriesFromUnchangedReconciliationWrites() {
        f.conversation("metrics", "title");
        var first = worker.tick(G, Schedulers.immediate()).block(WAIT);
        assertTrue(first.acquired());
        assertEquals(1, first.scanned());
        assertEquals(1, first.processed());
        assertEquals(1, first.changed());
        assertEquals(1, first.written());
        int written = 0;
        for (int i = 0; i < 6; i++) {
            f.due();
            var next = worker.tick(G, Schedulers.immediate()).block(WAIT);
            assertEquals(0, next.changed());
            written += next.written();
        }
        assertTrue(written > 0, "Full reconciliation may rewrite unchanged entries without reporting source changes");
    }

    @Test
    public void lifecycleReportsTickCountersAndNextRunWithoutChangingSchedule() {
        f.conversation("report", "title");
        var events = new java.util.concurrent.CopyOnWriteArrayList<org.apache.logging.log4j.core.LogEvent>();
        var logger = (org.apache.logging.log4j.core.Logger) org.apache.logging.log4j.LogManager.getLogger(
                com.arte.ai.config.ConversationSearchScanLifecycle.class);
        var previous = logger.getLevel();
        var appender = new org.apache.logging.log4j.core.appender.AbstractAppender("scan-report-test", null, null, false,
                org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
            @Override
            public void append(org.apache.logging.log4j.core.LogEvent event) {
                events.add(event.toImmutable());
            }
        };
        var lifecycle = new com.arte.ai.config.ConversationSearchScanLifecycle(worker, properties("search-test", G),
                Schedulers.immediate());
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(org.apache.logging.log4j.Level.INFO);
        try {
            lifecycle.start();
            lifecycle.stop();
            var messages = events.stream().map(event -> event.getMessage().getFormattedMessage()).toList();
            assertEquals(1, messages.size());
            String report = messages.getFirst();
            assertTrue(report.contains("ticks=1, leaseSkips=0"), report);
            assertTrue(report.contains("scanned=1, processed=1, changed=1, written=1"), report);
            assertTrue(report.contains("nextDelayMs=100, nextRunAt="), report);
            assertFalse(report.contains("nextRunAt=null"), report);
        } finally {
            lifecycle.stop();
            logger.removeAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }
    }

    @Test
    public void discoveryBatchLargerThanProcessingBudgetStillReachesAQuiescentCheckpoint() {
        var p = properties("search-test", G);
        var limited = new com.arte.ai.config.AiSearchProperties(true, false, true, true, true, p.index(), null, null,
                new com.arte.ai.config.AiSearchProperties.Sync(G, Duration.ofMillis(100), 20, 1, null, Duration.ofSeconds(1), null, null, null));
        worker = new ConversationSearchSyncWorker(f.source, f.store, writer, limited, Schedulers.immediate());
        for (int n = 0; n < 12; n++) f.conversation("batch-" + n, "title " + n);
        boolean ready = false;
        for (int n = 0; n < 120; n++) {
            tick(1);
            if ("READY".equals(f.store.status(G).block(WAIT).state())) {
                ready = true;
                break;
            }
        }
        assertTrue(ready, "Continuous discovery must not permanently replenish the due queue");
        assertEquals(12, writer.docs.size());
        assertTrue(Math.abs(f.store.now().block(WAIT) - System.currentTimeMillis()) < 2500);
    }

    @Test
    public void indexesEveryCandidateAndUserOnceAndNeverTouchesBusinessOutbox() {
        history();
        tick(20);
        assertEquals(4, writer.docs.size());
        assertEquals(1, writer.docs.values().stream().filter(r -> "USER".equals(r.role())).count());
        assertEquals(1, writer.docs.values().stream().filter(SearchIndexRecord::partial).count());
        assertFalse(writer.docs.values().toString().contains("internal must not index"));
        assertEquals("READY", f.store.status(G).block(WAIT).state());
        assertEquals(Long.valueOf(0), f.scalar("SELECT COUNT(*) FROM arte_ai_outbox", Long.class));
        String identities = String.join("", f.column("SELECT identity_json FROM arte_ai_search_entry", String.class));
        assertFalse(identities.contains("用户问题"));
        assertFalse(identities.contains("完整新回答"));
        assertEquals("READY", f.store.status(G, OWNER).block(WAIT).state());
    }

    @Test
    public void realMetadataRenameOverridesUnchangedConversationSnapshot() {
        f.conversation("conv", "old title");
        tick(8);
        f.execute("INSERT INTO arte_ai_conversation_metadata(id_key,owner_key,conversation_id,title,active,metadata_version,pinned,title_manually_edited,auto_title_resolved,preview_sequence,sort_micros,created_micros,statistics_ready) VALUES(?,?,?,'renamed',TRUE,1,FALSE,TRUE,TRUE,0,0,0,TRUE)", key("conv"), key(OWNER.tenantId(), OWNER.workspaceId(), OWNER.subjectId()), "conv");
        tick(10);
        assertEquals("renamed", writer.docs.values().iterator().next().title());
        assertEquals(2, writer.docs.values().iterator().next().sourceRevision());
    }

    @Test
    public void restartKeepsProgressAndAcknowledgementsAndDoesNotInventNewVersions() {
        history();
        tick(1);
        var count = f.scalar("SELECT COUNT(*) FROM arte_ai_search_entry", Long.class);
        var restarted = f.syncStore(f.database.client());
        worker = new ConversationSearchSyncWorker(f.source, restarted, writer, properties("search-test", G), Schedulers.immediate());
        tick(20);
        assertEquals(4, writer.docs.size());
        assertTrue(count > 0);
        assertTrue(writer.docs.values().stream().allMatch(r -> r.sourceRevision() == 1));
    }

    @Test
    public void missingDurableResultIsVisibleAndRetriedRatherThanFakedOrDropped() {
        f.conversation("conv", "title");
        f.turn("conv", "turn", "question", List.of("missing"));
        f.invocation("conv", "turn", "missing", "answer", false, false);
        tick(20);
        assertEquals(2, writer.docs.size());
        assertEquals("ERROR", f.store.status(G).block(WAIT).state());
        assertEquals("ERROR", f.store.status(G, OWNER).block(WAIT).state());
        assertEquals(1, f.store.status(G, OWNER).block(WAIT).missingResults());
        assertTrue(f.scalar("SELECT COUNT(*) FROM arte_ai_search_work WHERE error_code='MISSING_RESULT' AND pending=TRUE", Long.class) > 0);
    }

    @Test
    public void partialBulkOnlyAcknowledgesSuccessfulItemsAndRestartRetriesFailures() {
        history();
        writer.reject = "answer-second";
        tick(15);
        assertEquals(3, writer.docs.size());
        assertTrue(f.store.status(G).block(WAIT).failures() > 0);
        assertEquals(Long.valueOf(1), f.scalar("SELECT COUNT(*) FROM arte_ai_search_entry WHERE acknowledged < revision", Long.class));
        writer.reject = null;
        worker = new ConversationSearchSyncWorker(f.source, f.store, writer, properties("search-test", G), Schedulers.immediate());
        tick(15);
        assertEquals(4, writer.docs.size());
        assertEquals(0, f.store.status(G).block(WAIT).failures());
    }

    @Test
    public void reconciliationRepairsLostIndexAndDeletedAuthoritativeSource() {
        history();
        tick(15);
        writer.docs.clear();
        f.execute("DELETE FROM arte_ai_invocation WHERE id_key=?", key("first"));
        tick(30);
        assertEquals(4, writer.docs.size());
        var tombstone = writer.docs.values().stream().filter(r -> "first".equals(r.invocationId())).findFirst().orElseThrow();
        assertFalse(tombstone.searchable());
        assertNull(tombstone.body());
        assertNull(tombstone.contentHash());
    }

    @Test
    public void archivePhysicallyPurgesAndPeriodicReconciliationCleansLateWritesThenUnarchiveRestores() {
        history();
        tick(15);
        var stale = List.copyOf(writer.docs.values());
        f.archived.add("conv");
        tick(20);
        assertTrue(writer.docs.isEmpty());
        stale.forEach(r -> writer.docs.put(r.entryKey(), r));
        tick(20);
        assertTrue(writer.docs.isEmpty());
        f.archived.clear();
        tick(20);
        assertEquals(4, writer.docs.size());
        assertTrue(writer.docs.values().stream().allMatch(r -> r.sourceRevision() >= 3));
    }

    @Test
    public void rebuildingUsesIndependentGenerationAndDoesNotReviveArchivedSources() {
        history();
        tick(15);
        f.archived.add("conv");
        var other = new MemoryWriter();
        var next = "search-test-g02";
        var w = new ConversationSearchSyncWorker(f.source, f.store, other, properties("search-test", next), Schedulers.immediate());
        assertEquals("NOT_READY", f.store.status(next).block(WAIT).state());
        for (int n = 0; n < 20; n++) {
            f.due();
            w.tick(next, Schedulers.immediate()).block(WAIT);
        }
        assertTrue(other.docs.isEmpty());
        assertEquals("READY", f.store.status(next).block(WAIT).state());
        assertEquals(4, writer.docs.size());
    }

    @Test
    public void readStartedUnderExpiredLeaseCannotAllocateOrAcknowledgeAfterNewWorker() throws Exception {
        f.conversation("conv", "old");
        f.store.register(G, "v1").block(WAIT);
        var a = f.store.acquire(G, "old", Duration.ofSeconds(60)).block(WAIT);
        var unit = new Unit(Kind.C, key("conv"));
        var work = new Work(unit, null, false, 0);
        var readDone = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var future = pool.submit(() -> {
                var read = SearchSyncFixture.read(f.source, unit, null);
                readDone.countDown();
                resume.await();
                var r = read.records().getFirst();
                return f.store.stage(a, work, read.scope(), identity(r), "a".repeat(64), Desired.LIVE).block(WAIT);
            });
            assertTrue(readDone.await(5, TimeUnit.SECONDS));
            f.execute("UPDATE arte_ai_search_generation SET lease_until=0 WHERE generation=?", G);
            var b = f.store.acquire(G, "new", Duration.ofSeconds(60)).block(WAIT);
            assertTrue(b.fence() > a.fence());
            f.rename("conv", "new");
            var current = SearchSyncFixture.read(f.source, unit, null).records().getFirst();
            var entry = f.store.stage(b, work, new Scope(OWNER, "conv"), identity(current), "b".repeat(64), Desired.LIVE).block(WAIT);
            f.store.acknowledge(b, entry).block(WAIT);
            resume.countDown();
            var error = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof LostLease);
            assertThrows(LostLease.class, () -> f.store.acknowledge(a, entry).block(WAIT));
            f.store.release(b).block(WAIT);
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    public void leaseExcludesCompetingWorkersAndRulesCannotChangeInPlace() {
        f.store.register(G, "v1").block(WAIT);
        var a = f.store.acquire(G, "one", Duration.ofSeconds(60)).block(WAIT);
        assertNotNull(a);
        assertNull(f.store.acquire(G, "two", Duration.ofSeconds(60)).block(WAIT));
        assertThrows(IllegalStateException.class, () -> f.store.register(G, "v2").block(WAIT));
        f.store.release(a).block(WAIT);
        assertNotNull(f.store.acquire(G, "two", Duration.ofSeconds(60)).block(WAIT));
    }

    @Test
    public void sourceChangingBetweenExtractionAndSendNeverEmitsOldBody() {
        f.conversation("conv", "old");
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        ConversationSearchSource.Reactive changing = new ConversationSearchSource.Reactive() {
            public reactor.core.publisher.Mono<List<Unit>> scan(Kind kind, String after, int size) {
                return f.source.scan(kind, after, size);
            }

            public reactor.core.publisher.Mono<ConversationSearchSource.ReactiveBatch> batch(List<Work> work) {
                return f.source.batch(work).map(delegate -> new ConversationSearchSource.ReactiveBatch() {
                    public reactor.core.publisher.Mono<Snapshot> read(Unit unit, Scope previous) {
                        if (reads.incrementAndGet() == 2) f.rename("conv", "new");
                        return delegate.read(unit, previous);
                    }

                    public reactor.core.publisher.Mono<Void> refreshEligibility() {
                        return delegate.refreshEligibility();
                    }
                });
            }
        };
        worker = new ConversationSearchSyncWorker(changing, f.store, writer, properties("search-test", G), Schedulers.immediate());
        tick(1);
        assertTrue(writer.docs.isEmpty());
        tick(15);
        assertEquals("new", writer.docs.values().iterator().next().title());
    }

    private com.arte.ai.application.search.ConversationSearchMaintenance maintenance(com.arte.ai.config.AiSearchProperties config) {
        // These H2 cases exercise the activation receipt; MySQL named locks are covered by the infrastructure suite.
        var lock = new com.arte.ai.spi.search.ConversationSearchIndexLock.Reactive() {
            @Override
            public <T> reactor.core.publisher.Mono<T> locked(java.util.function.Supplier<reactor.core.publisher.Mono<T>> action) {
                return reactor.core.publisher.Mono.defer(action);
            }
        };
        return new com.arte.ai.application.search.ConversationSearchMaintenance(writer, null, config,
                Schedulers.immediate(), worker, null, f.store, lock);
    }

    @Test
    public void activationRequiresFreshCompletedPassAndReceiptCannotBeReused() {
        history();
        tick(18);
        var maintenance = maintenance(properties("search-test", G));
        assertThrows(IllegalStateException.class, () -> maintenance.activate(G, 1).block());
        long epoch = maintenance.prepareActivation(G).block();
        assertThrows(IllegalStateException.class, () -> maintenance.activate(G, epoch).block());
        tick(20);
        maintenance.activate(G, epoch).block();
        assertThrows(IllegalStateException.class, () -> maintenance.activate(G, epoch).block());
    }

    @Test
    public void archiveBeforeBackfillPersistsStopFactAndNoTextIdentity() {
        history();
        f.archived.add("conv");
        tick(20);
        assertTrue(writer.docs.isEmpty());
        assertEquals(Long.valueOf(0), f.scalar("SELECT COUNT(*) FROM arte_ai_search_entry", Long.class));
        assertEquals(Long.valueOf(4), f.scalar("SELECT COUNT(*) FROM arte_ai_search_work WHERE source_state='ARCHIVED'", Long.class));
    }

    @Test
    public void newerCandidateArrivingAfterInitialPassIsDiscoveredWithoutConversationActivityChange() {
        f.conversation("conv", "title");
        f.turn("conv", "turn", "question", List.of("answer"));
        tick(15);
        assertEquals(2, writer.docs.size());
        f.invocation("conv", "turn", "answer", "late durable result", false, true);
        tick(15);
        assertEquals(3, writer.docs.size());
    }

    @Test
    public void searchAdaptersConstructWithoutDatabaseAccessOrDdl() {
        ConnectionFactory factory = mock(ConnectionFactory.class, withSettings().mockMaker(MockMakers.PROXY));
        DatabaseClient database = DatabaseClient.builder().connectionFactory(factory)
                .bindMarkers(BindMarkersFactory.named(":", "value", 32)).build();
        assertNotNull(f.syncStore(database));
        R2dbcConversationContentVisibility visibility = new R2dbcConversationContentVisibility(database,
                f.database.transactions(), f.codec, (owner, ids) -> Mono.just(Set.of()));
        R2dbcBudgetSettlementService budgets = new R2dbcBudgetSettlementService(database,
                f.database.transactions(), f.codec, new LocalExecutionEventNotifier());
        R2dbcExecutionResultStore results = new R2dbcExecutionResultStore(database, f.database.transactions(), f.codec, budgets);
        assertNotNull(new R2dbcConversationSearchSource(database, f.database.transactions(), f.codec, visibility, results));
        verify(factory, never()).create();
    }

    @Test
    public void backfillOnlyFinishesOnceAndMaintenanceCanPrepareFreshReconciliation() {
        history();
        var base = properties("search-test", G);
        var cfg = new com.arte.ai.config.AiSearchProperties(true, false, false, true, false, base.index(), base.session(), base.limits(), base.sync());
        worker = new ConversationSearchSyncWorker(f.source, f.store, writer, cfg, Schedulers.immediate());
        tick(18);
        assertEquals("READY", f.store.status(G).block(WAIT).state());
        f.rename("conv", "after backfill");
        tick(12);
        assertEquals("old title", writer.docs.values().stream().filter(r -> r.recordKind() == ConversationSearch.Kind.TITLE).findFirst().orElseThrow().title());
        var admin = maintenance(cfg);
        long epoch = admin.prepareActivation(G).block();
        for (int n = 0; n < 18; n++) admin.advance(G).block();
        assertEquals("READY", admin.status(G).block().state());
        admin.activate(G, epoch).block();
        assertEquals("after backfill", writer.docs.values().stream().filter(r -> r.recordKind() == ConversationSearch.Kind.TITLE).findFirst().orElseThrow().title());
    }

    @Test
    public void archiveEligibilityIsBatchedPerOwnerAndRefreshedBeforeWriting() {
        f.conversation("one", "one");
        f.conversation("two", "two");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var source = f.source((o, ids) -> {
            calls.incrementAndGet();
            assertEquals(Set.of("one", "two"), ids);
            return reactor.core.publisher.Mono.just(Set.copyOf(f.archived));
        });
        var one = new Unit(Kind.C, key("one"));
        var two = new Unit(Kind.C, key("two"));
        var batch = source.batch(List.of(new Work(one, null, false, 0), new Work(two, null, false, 0))).block(WAIT);
        assertEquals(Disposition.LIVE, batch.read(one, null).block(WAIT).disposition());
        assertEquals(Disposition.LIVE, batch.read(two, null).block(WAIT).disposition());
        assertEquals(1, calls.get());
        f.archived.add("one");
        batch.refreshEligibility().block(WAIT);
        assertEquals(Disposition.ARCHIVED, batch.read(one, null).block(WAIT).disposition());
        assertEquals(2, calls.get());
    }

    @Test
    public void archiveAdapterFailureNeverFallsBackToUnarchivedAndPersistsOwnerFailure() {
        f.conversation("conv", "title");
        var failed = f.source((o, ids) -> reactor.core.publisher.Mono.error(new IllegalStateException("test failure")));
        worker = new ConversationSearchSyncWorker(failed, f.store, writer, properties("search-test", G), Schedulers.immediate());
        tick(15);
        assertTrue(writer.docs.isEmpty());
        assertEquals("ERROR", f.store.status(G, OWNER).block(WAIT).state());
        assertTrue(f.scalar("SELECT COUNT(*) FROM arte_ai_search_work WHERE error_code='ARCHIVE_READ_FAILED'", Long.class) > 0);
    }

    @Test
    public void unfinishedArchivePageContinuesWithoutCountingProgressAsFailure() {
        f.conversation("conv", "title");
        f.archived.add("conv");
        var pages = new java.util.concurrent.atomic.AtomicInteger();
        ConversationSearchWriter paged = new ConversationSearchWriter() {
            public List<WriteResult> write(String g, List<Mutation> m, Runnable before) {
                return writer.write(g, m, before);
            }

            public boolean purgeArchived(String g, Scope scope, Runnable before) {
                before.run();
                return pages.incrementAndGet() > 1;
            }

            public void createGeneration(String g) {
            }

            public void activateGeneration(String g) {
            }
        };
        worker = new ConversationSearchSyncWorker(f.source, f.store, paged, properties("search-test", G), Schedulers.immediate());
        tick(1);
        assertEquals(1, f.store.status(G).block(WAIT).pending());
        assertEquals(0, f.store.status(G).block(WAIT).failures());
        tick(15);
        assertEquals("READY", f.store.status(G).block(WAIT).state());
        assertEquals(0, f.store.status(G).block(WAIT).failures());
    }

    static String identity(SearchIndexRecord r) {
        return tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(ConversationSearchSyncWorker.copy(r, 1, false));
    }

    static final class MemoryWriter implements ConversationSearchWriter {
        final Map<String, SearchIndexRecord> docs = new LinkedHashMap<>();
        String reject;

        public List<WriteResult> write(String generation, List<Mutation> batch, Runnable beforeSend) {
            beforeSend.run();
            var results = new ArrayList<WriteResult>();
            for (var m : batch) {
                var r = m.record();
                boolean ok = reject == null || !Objects.equals(reject, r.messageId());
                if (ok) {
                    if (m.desired() == Desired.DELETE) docs.remove(r.entryKey());
                    else docs.put(r.entryKey(), r);
                }
                results.add(new WriteResult(r.entryKey(), ok, ok ? null : "TEST_ITEM_FAILED"));
            }
            return results;
        }

        public boolean purgeArchived(String g, Scope s, Runnable beforeDelete) {
            beforeDelete.run();
            docs.values().removeIf(r -> r.owner().equals(s.owner()) && r.conversationId().equals(s.conversationId()));
            return true;
        }

        public void createGeneration(String g) {
        }

        public void activateGeneration(String g) {
        }
    }
}
