package com.arte.ainew.application.search;

import com.arte.ainew.config.NewAiSearchProperties;
import com.arte.ainew.pojo.search.SearchIndexRecord;
import com.arte.ainew.pojo.search.SearchSync.*;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.search.ConversationSearchSource;
import com.arte.ainew.spi.search.ConversationSearchSyncStore;
import com.arte.ainew.spi.search.ConversationSearchWriter;
import tools.jackson.databind.json.JsonMapper;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import java.util.function.Supplier;

import java.time.Duration;
import java.util.*;

/**
 * 会话搜索后台同步执行器
 * <p>
 * 协调源数据扫描、差异比对和 ES 写入，处理回填、校准、归档清理及失败重试。
 * 同代际通过租约串行处理；领取后读取源数据，失去租约后不能分配同步版本或确认进度。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
public final class ConversationSearchSyncWorker {

    private final ConversationSearchSource source;
    private final ConversationSearchSyncStore store;
    private final ConversationSearchWriter writer;
    private final ConversationSearchSource.Reactive reactiveSource;
    private final ConversationSearchSyncStore.Reactive reactiveStore;
    private final Scheduler io;
    private final NewAiSearchProperties config;
    private final JsonMapper json = JsonMapper.builder().build();
    private final String worker = UUID.randomUUID().toString();
    private final java.util.concurrent.atomic.AtomicInteger lane = new java.util.concurrent.atomic.AtomicInteger();
    private volatile String initializedGeneration;

    /**
     * 只缓存最近一个成功登记的代际；不缓存租约，切代际或重建 Worker 时重新校验。
     */
    private synchronized void ensureRegistered(String generation) {
        if (initializedGeneration != null && initializedGeneration.equals(generation)) return;
        store.register(generation, config.index().rulesVersion());
        initializedGeneration = generation;
    }

    /**
     * 单轮内存观测；changed 为持久同步版本变化数，written 为已写入并确认的 bulk 条目数。
     */
    public record TickResult(long elapsedMs, boolean acquired, int scanned, int processed, int changed, int written,
                             Polling polling) {
    }

    /**
     * 完成通道位图只含本轮确实扫描到尾部的 C/T/I；等待时间以本轮结束时的数据库时钟计算。
     */
    public record Polling(int completedLanes, int failed, Long nextWorkDelayMs, Long nextScanDelayMs) {
    }

    private static final class TickMetrics {
        final long started = System.nanoTime();
        int scanned, processed, changed, written;
        int completedLanes, failed;
        Polling polling;

        TickResult result(boolean acquired) {
            return new TickResult((System.nanoTime() - started) / 1_000_000, acquired, scanned, processed, changed, written, polling);
        }
    }

    public Status status(String generation) {
        return store.status(generation);
    }

    public ConversationSearchSyncWorker(ConversationSearchSource source, ConversationSearchSyncStore store, ConversationSearchWriter writer, NewAiSearchProperties config) {
        this.source = Objects.requireNonNull(source);
        this.store = Objects.requireNonNull(store);
        this.writer = Objects.requireNonNull(writer);
        this.config = Objects.requireNonNull(config);
        this.reactiveSource = null;
        this.reactiveStore = null;
        this.io = null;
    }

    public ConversationSearchSyncWorker(ConversationSearchSource.Reactive source, ConversationSearchSyncStore.Reactive store,
                                        ConversationSearchWriter writer, NewAiSearchProperties config, Scheduler io) {
        this.source = null;
        this.store = null;
        this.reactiveSource = Objects.requireNonNull(source);
        this.reactiveStore = Objects.requireNonNull(store);
        this.writer = Objects.requireNonNull(writer);
        this.config = Objects.requireNonNull(config);
        this.io = Objects.requireNonNull(io);
    }

    public Mono<Status> status(String generation, Scheduler legacyScheduler) {
        return reactiveStore == null ? Mono.fromCallable(() -> status(generation)).subscribeOn(legacyScheduler)
                : reactiveStore.status(generation);
    }

    public Mono<TickResult> tick(String generation, Scheduler legacyScheduler) {
        if (reactiveStore == null) return Mono.fromCallable(() -> tick(generation)).subscribeOn(legacyScheduler);
        return Mono.defer(() -> {
            var metrics = new TickMetrics();
            if (!(config.scanEnabled() || config.backfillEnabled() || config.reconcileEnabled())) return Mono.just(metrics.result(false));
            var registration = generation.equals(initializedGeneration) ? Mono.<Void>empty()
                    : reactiveStore.register(generation, config.index().rulesVersion()).doOnSuccess(ignored -> initializedGeneration = generation);
            return registration.then(Mono.usingWhen(reactiveStore.acquire(generation, worker, config.sync().lease()),
                            lease -> tick(lease, metrics).then(Mono.fromSupplier(() -> metrics.result(true))),
                            this::release, (lease, failure) -> release(lease), this::release))
                    .switchIfEmpty(Mono.fromSupplier(() -> metrics.result(false)));
        });
    }

    private Mono<Void> release(Lease lease) {
        return reactiveStore.release(lease).onErrorResume(LostLease.class, ignored -> Mono.empty());
    }

    private Mono<Void> tick(Lease lease, TickMetrics metrics) {
        long started = System.nanoTime();
        return reactiveStore.now().flatMap(now -> reactiveStore.checkpoints(lease).flatMap(checkpoints -> {
            boolean initialDone = Arrays.stream(Kind.values()).allMatch(kind -> checkpoints.get(kind.name()).rounds() > 0);
            return reactiveStore.pending(lease, 1).flatMap(pending -> pending.isEmpty() ? discover(lease, now, checkpoints, initialDone, metrics)
                            : Mono.empty())
                    .then(reactiveStore.pending(lease, config.sync().workPerTick()))
                    .flatMap(pending -> reactiveSource.batch(pending).flatMapMany(batch -> Flux.fromIterable(pending)
                            .concatMap(work -> System.nanoTime() - started >= config.sync().tickBudget().toNanos()
                                    ? Mono.empty() : execute(lease, work, batch, metrics), 1)).then())
                    .then(reactiveStore.schedule(lease)).doOnNext(schedule -> polling(schedule, checkpoints, initialDone, metrics)).then();
        }));
    }

    private Mono<Void> discover(Lease lease, long now, Map<String, Checkpoint> checkpoints, boolean initialDone, TickMetrics metrics) {
        var kind = Kind.values()[Math.floorMod(lane.getAndIncrement(), Kind.values().length)];
        var checkpoint = checkpoints.get(kind.name());
        var continuous = config.scanEnabled() || config.reconcileEnabled();
        Mono<Void> discovery = Mono.empty();
        if ((checkpoint.rounds() == 0 || continuous) && checkpoint.nextAt() <= now) {
            discovery = reactiveSource.scan(kind, checkpoint.cursor(), config.sync().batchSize()).flatMap(units -> {
                metrics.scanned += units.size();
                boolean end = units.size() < config.sync().batchSize();
                if (end) metrics.completedLanes |= 1 << kind.ordinal();
                var pause = config.scanEnabled() ? config.sync().tick() : config.sync().reconcileInterval();
                return reactiveStore.discovered(lease, kind.name(), units, units.isEmpty() ? checkpoint.cursor() : units.getLast().key(), end, pause);
            });
        }
        var sweep = checkpoints.get("E");
        if (!initialDone || sweep.rounds() != 0 && !config.reconcileEnabled() || sweep.nextAt() > now) return discovery;
        return discovery.then(reactiveStore.known(lease, sweep.cursor(), config.sync().batchSize()).flatMap(known -> {
            metrics.scanned += known.size();
            return reactiveStore.reconcileDiscovered(lease, known, known.isEmpty() ? sweep.cursor() : known.getLast().unit().taskKey(),
                    known.size() < config.sync().batchSize(), config.sync().reconcileInterval());
        }));
    }

    private void polling(Schedule schedule, Map<String, Checkpoint> checkpoints, boolean initialDone, TickMetrics metrics) {
        Long nextScan = null;
        for (var kind : Kind.values()) {
            var marker = checkpoints.get(kind.name());
            if (marker.rounds() == 0 || config.scanEnabled() || config.reconcileEnabled())
                nextScan = nextScan == null ? marker.nextAt() : Math.min(nextScan, marker.nextAt());
        }
        var sweep = checkpoints.get("E");
        if (initialDone && (sweep.rounds() == 0 || config.reconcileEnabled()))
            nextScan = nextScan == null ? sweep.nextAt() : Math.min(nextScan, sweep.nextAt());
        metrics.polling = new Polling(metrics.completedLanes, metrics.failed,
                schedule.nextWorkAt() == null ? null : Math.max(0, schedule.nextWorkAt() - schedule.databaseNow()),
                nextScan == null ? null : Math.max(0, nextScan - schedule.databaseNow()));
    }

    private Mono<Void> execute(Lease lease, Work work, ConversationSearchSource.ReactiveBatch batch, TickMetrics metrics) {
        return reactiveStore.renew(lease, config.sync().lease()).then(Mono.defer(() -> {
            metrics.processed++;
            return batch.read(work.unit(), work.scope()).flatMap(snapshot ->
                            reactiveStore.observe(lease, work, snapshot.scope(), snapshot.disposition())
                                    .then(reactiveStore.entries(lease, work.unit()))
                                    .flatMap(previous -> process(lease, work, snapshot, previous, batch, metrics)))
                    .onErrorResume(Exception.class, failure -> recordFailure(lease, work, failure, metrics));
        }));
    }

    private Mono<Void> recordFailure(Lease lease, Work work, Throwable failure, TickMetrics metrics) {
        if (failure instanceof LostLease) return Mono.error(failure);
        metrics.failed++;
        long multiplier = 1L << Math.min(work.failures(), 20);
        long delay = Math.min(config.sync().retryMax().toMillis(), config.sync().retryInitial().toMillis() * multiplier);
        String code = failure instanceof MissingResult ? "MISSING_RESULT" : failure instanceof EligibilityUnavailable
                ? "ARCHIVE_READ_FAILED" : failure instanceof Retry retry ? retry.code : "SYNC_FAILED";
        Mono<Void> observed = switch (failure) {
            case MissingResult missing -> reactiveStore.observe(lease, work, missing.scope(), null);
            case EligibilityUnavailable unavailable -> reactiveStore.observe(lease, work, unavailable.scope(), null);
            default -> Mono.empty();
        };
        return observed.then(reactiveStore.fail(lease, work, code, Duration.ofMillis(delay)));
    }

    private Mono<Void> process(Lease lease, Work work, Snapshot snapshot, List<Entry> entries,
                               ConversationSearchSource.ReactiveBatch batch, TickMetrics metrics) {
        var previous = new LinkedHashMap<String, Entry>();
        entries.forEach(entry -> previous.put(entry.entryKey(), entry));
        var scope = snapshot.scope() != null ? snapshot.scope() : entries.isEmpty() ? work.scope() : entries.getFirst().scope();
        var desired = new LinkedHashMap<String, Mutation>();
        for (var record : snapshot.records())
            if (desired.put(record.entryKey(), new Mutation(record, Desired.LIVE)) != null)
                throw new IllegalStateException("Duplicate extracted identity");
        for (var entry : entries)
            if (!desired.containsKey(entry.entryKey()))
                desired.put(entry.entryKey(), new Mutation(json.readValue(entry.identity(), SearchIndexRecord.class),
                        snapshot.disposition() == Disposition.ARCHIVED ? Desired.DELETE : Desired.TOMBSTONE));
        var staged = new HashMap<String, Entry>();
        Supplier<Mono<Void>> proof = () -> reactiveStore.renew(lease, config.sync().lease()).then(batch.refreshEligibility())
                .then(batch.read(work.unit(), scope)).flatMap(current -> reactiveStore.renew(lease, config.sync().lease())
                        .then(Mono.fromRunnable(() -> requireSame(snapshot, current))));
        return Flux.fromIterable(desired.values()).concatMap(mutation -> stage(lease, work, mutation, previous, staged, metrics), 1)
                .collectList().flatMapMany(pending -> batch.read(work.unit(), scope)
                        .doOnNext(current -> requireSame(snapshot, current))
                        .thenMany(Flux.fromIterable(pending).buffer(100)))
                .concatMap(mutations -> reactiveStore.renew(lease, config.sync().lease())
                        .then(writer.write(lease.generation(), mutations, proof, io))
                        .flatMap(written -> acknowledge(lease, mutations, written, staged, metrics)), 1).then()
                .then(Mono.defer(() -> {
                    if (snapshot.disposition() != Disposition.ARCHIVED || scope == null) return reactiveStore.complete(lease, work, scope);
                    return reactiveStore.renew(lease, config.sync().lease())
                            .then(writer.purgeArchived(lease.generation(), scope, proof, io))
                            .flatMap(purged -> purged ? reactiveStore.complete(lease, work, scope)
                                    : reactiveStore.continueWork(lease, work, config.sync().tick()));
                }));
    }

    private Mono<Mutation> stage(Lease lease, Work work, Mutation mutation, Map<String, Entry> previous, Map<String, Entry> staged,
                                 TickMetrics metrics) {
        var record = mutation.record();
        var desired = mutation.desired();
        var scope = new Scope(record.owner(), record.conversationId());
        var identity = json.writeValueAsString(copy(record, 1, false));
        var fingerprint = CanonicalJson.sha256(CanonicalJson.encode(Map.of("desired", desired.name(), "source", record.source())));
        return reactiveStore.stage(lease, work, scope, identity, fingerprint, desired).doOnNext(entry -> {
                    var old = previous.get(entry.entryKey());
                    if (old == null || entry.revision() != old.revision()) metrics.changed++;
                    staged.put(entry.entryKey(), entry);
                }).filter(entry -> work.forceWrite() || desired == Desired.DELETE || entry.acknowledged() != entry.revision())
                .map(entry -> new Mutation(copy(record, entry.revision(), desired == Desired.LIVE), desired));
    }

    private Mono<Void> acknowledge(Lease lease, List<Mutation> requested, List<WriteResult> results,
                                   Map<String, Entry> staged, TickMetrics metrics) {
        if (results.size() != requested.size()) return Mono.error(new Retry("INCOMPLETE_BULK"));
        return Flux.range(0, results.size()).concatMap(index -> {
            var result = results.get(index);
            if (!result.entryKey().equals(requested.get(index).record().entryKey())) return Mono.error(new Retry("INCOMPLETE_BULK"));
            return result.success() ? reactiveStore.acknowledge(lease, staged.get(result.entryKey()))
                    .doOnSuccess(ignored -> metrics.written++) : Mono.empty();
        }, 1).then(Mono.defer(() -> results.stream().allMatch(WriteResult::success) ? Mono.empty() : Mono.error(new Retry("ES_ITEM_FAILED"))));
    }

    private void requireSame(Snapshot expected, Snapshot current) {
        if (!snapshotFingerprint(expected).equals(snapshotFingerprint(current))) throw new Retry("SOURCE_CHANGED");
    }

    /**
     * 一次有界推进；只由后台调度器或显式运维调用。
     */
    public TickResult tick(String generation) {
        var metrics = new TickMetrics();
        if (!(config.scanEnabled() || config.backfillEnabled() || config.reconcileEnabled())) return metrics.result(false);
        ensureRegistered(generation);
        var lease = store.acquire(generation, worker, config.sync().lease());
        if (lease == null) return metrics.result(false);
        long started = System.nanoTime();
        try {
            long databaseNow = store.now();
            // 单轮只读一次；下一轮重新领取租约并读取，不能跨轮复用进度。
            var checkpoints = store.checkpoints(lease);
            boolean initialDone = true;
            for (var k : Kind.values()) if (checkpoints.get(k.name()).rounds() == 0) initialDone = false;
            // 先排空当前可执行批次，再发现下一批；否则 batch > work 时持续重扫会让校准永远无法静止。
            // 尚在退避的失败不阻止新发现，身份及 next_at 仍由队列保留。
            boolean canDiscover = store.pending(lease, 1).isEmpty();
            if (canDiscover) {
                var kind = Kind.values()[Math.floorMod(lane.getAndIncrement(), 3)];
                var cp = checkpoints.get(kind.name());
                boolean continuous = config.scanEnabled() || config.reconcileEnabled();
                if ((cp.rounds() == 0 || continuous) && cp.nextAt() <= databaseNow) {
                    var found = source.scan(kind, cp.cursor(), config.sync().batchSize());
                    metrics.scanned += found.size();
                    boolean end = found.size() < config.sync().batchSize();
                    if (end) metrics.completedLanes |= 1 << kind.ordinal();
                    var pause = config.scanEnabled() ? config.sync().tick() : config.sync().reconcileInterval();
                    store.discovered(lease, kind.name(), found, found.isEmpty() ? cp.cursor() : found.getLast().key(), end, pause);
                }
            }
            if (initialDone && canDiscover) {
                var cp = checkpoints.get("E");
                if ((cp.rounds() == 0 || config.reconcileEnabled()) && cp.nextAt() <= databaseNow) {
                    var known = store.known(lease, cp.cursor(), config.sync().batchSize());
                    metrics.scanned += known.size();
                    boolean end = known.size() < config.sync().batchSize();
                    store.reconcileDiscovered(lease, known, known.isEmpty() ? cp.cursor() : known.getLast().unit().taskKey(), end, config.sync().reconcileInterval());
                }
            }
            var pending = store.pending(lease, config.sync().workPerTick());
            var readBatch = source.batch(pending);
            for (var work : pending) {
                if (System.nanoTime() - started >= config.sync().tickBudget().toNanos()) break;
                store.renew(lease, config.sync().lease());
                metrics.processed++;
                try {
                    process(lease, work, readBatch, metrics);
                } catch (LostLease lost) {
                    throw lost;
                } catch (Exception error) {
                    metrics.failed++;
                    long multiplier = 1L << Math.min(work.failures(), 20);
                    long delay = Math.min(config.sync().retryMax().toMillis(), config.sync().retryInitial().toMillis() * multiplier);
                    String code = error instanceof MissingResult ? "MISSING_RESULT" : error instanceof EligibilityUnavailable ? "ARCHIVE_READ_FAILED" : error instanceof Retry retry ? retry.code : "SYNC_FAILED";
                    if (error instanceof MissingResult missing) store.observe(lease, work, missing.scope(), null);
                    if (error instanceof EligibilityUnavailable unavailable)
                        store.observe(lease, work, unavailable.scope(), null);
                    store.fail(lease, work, code, Duration.ofMillis(delay));
                }
            }
            // 读实际持久化的重试时间，不用 pending=0 推断空闲，也不混用应用主机的 epoch。
            var schedule = store.schedule(lease);
            Long nextWorkAt = schedule.nextWorkAt();
            long now = schedule.databaseNow();
            Long nextScanAt = null;
            for (var k : Kind.values()) {
                var cp = checkpoints.get(k.name());
                if (cp.rounds() == 0 || config.scanEnabled() || config.reconcileEnabled())
                    nextScanAt = nextScanAt == null ? cp.nextAt() : Math.min(nextScanAt, cp.nextAt());
            }
            var sweep = checkpoints.get("E");
            if (initialDone && (sweep.rounds() == 0 || config.reconcileEnabled()))
                nextScanAt = nextScanAt == null ? sweep.nextAt() : Math.min(nextScanAt, sweep.nextAt());
            metrics.polling = new Polling(metrics.completedLanes, metrics.failed,
                    nextWorkAt == null ? null : Math.max(0, nextWorkAt - now),
                    nextScanAt == null ? null : Math.max(0, nextScanAt - now));
        } finally {
            try {
                store.release(lease);
            } catch (LostLease ignored) {/* 新领取者持有状态 */}
        }
        return metrics.result(true);
    }

    private void process(Lease lease, Work work, ConversationSearchSource.ReadBatch readBatch, TickMetrics metrics) throws Exception {
        var snapshot = readBatch.read(work.unit(), work.scope());
        store.observe(lease, work, snapshot.scope(), snapshot.disposition());
        var old = store.entries(lease, work.unit());
        var previous = new HashMap<String, Entry>();
        for (var entry : old) previous.put(entry.entryKey(), entry);
        var scope = snapshot.scope() != null ? snapshot.scope() : old.isEmpty() ? work.scope() : old.getFirst().scope();
        var desired = new LinkedHashMap<String, SearchIndexRecord>();
        for (var r : snapshot.records())
            if (desired.put(r.entryKey(), r) != null) throw new IllegalStateException("Duplicate extracted identity");
        var staged = new LinkedHashMap<String, Entry>();
        var mutations = new ArrayList<Mutation>();
        for (var r : desired.values()) stage(lease, work, r, Desired.LIVE, staged, mutations, previous.get(r.entryKey()), metrics);
        for (var e : old)
            if (!desired.containsKey(e.entryKey())) {
                var identity = json.readValue(e.identity(), SearchIndexRecord.class);
                stage(lease, work, identity, snapshot.disposition() == Disposition.ARCHIVED ? Desired.DELETE : Desired.TOMBSTONE, staged, mutations, e, metrics);
            }
        // 重试重新抽取当前源；发送前再读一次，避免重放已改变／归档的旧正文。
        var current = readBatch.read(work.unit(), scope);
        if (!snapshotFingerprint(snapshot).equals(snapshotFingerprint(current))) throw new Retry("SOURCE_CHANGED");
        for (int at = 0; at < mutations.size(); at += 100) {
            store.renew(lease, config.sync().lease());
            var batch = mutations.subList(at, Math.min(mutations.size(), at + 100));
            var results = writer.write(lease.generation(), batch, () -> requireCurrent(lease, work, scope, snapshot, readBatch));
            if (results.size() != batch.size()) throw new Retry("INCOMPLETE_BULK");
            boolean failed = false;
            for (int n = 0; n < batch.size(); n++) {
                var result = results.get(n);
                if (!result.entryKey().equals(batch.get(n).record().entryKey())) throw new Retry("INCOMPLETE_BULK");
                if (result.success()) {
                    store.acknowledge(lease, staged.get(result.entryKey()));
                    metrics.written++;
                }
                else failed = true;
            }
            if (failed) throw new Retry("ES_ITEM_FAILED");
        }
        if (snapshot.disposition() == Disposition.ARCHIVED && scope != null) {
            store.renew(lease, config.sync().lease());
            if (!writer.purgeArchived(lease.generation(), scope, () -> requireCurrent(lease, work, scope, snapshot, readBatch))) {
                store.continueWork(lease, work, config.sync().tick());
                return;
            }
        }
        store.complete(lease, work, scope);
    }

    private void requireCurrent(Lease lease, Work work, Scope scope, Snapshot expected, ConversationSearchSource.ReadBatch readBatch) {
        store.renew(lease, config.sync().lease());
        readBatch.refreshEligibility();
        var current = readBatch.read(work.unit(), scope);
        store.renew(lease, config.sync().lease());
        if (!snapshotFingerprint(expected).equals(snapshotFingerprint(current))) throw new Retry("SOURCE_CHANGED");
    }

    private void stage(Lease l, Work w, SearchIndexRecord r, Desired desired, Map<String, Entry> staged, List<Mutation> mutations,
                       Entry previous, TickMetrics metrics) {
        var identity = copy(r, 1, false);
        String fingerprint = CanonicalJson.sha256(CanonicalJson.encode(Map.of("desired", desired.name(), "source", r.source())));
        var entry = store.stage(l, w, new Scope(r.owner(), r.conversationId()), json.writeValueAsString(identity), fingerprint, desired);
        if (previous == null || entry.revision() != previous.revision()) metrics.changed++;
        staged.put(entry.entryKey(), entry);
        if (w.forceWrite() || desired == Desired.DELETE || entry.acknowledged() != entry.revision())
            mutations.add(new Mutation(copy(r, entry.revision(), desired == Desired.LIVE), desired));
    }

    private String snapshotFingerprint(Snapshot s) {
        return CanonicalJson.sha256(CanonicalJson.encode(s));
    }

    public static SearchIndexRecord copy(SearchIndexRecord r, long revision, boolean live) {
        return new SearchIndexRecord(r.entryKey(), r.conversationKey(), r.owner(), r.conversationId(), r.recordKind(), r.role(), r.turnId(), r.messageId(), r.invocationId(), r.turnSequence(), r.candidateOrdinal(),
                r.groupIds(), live ? r.title() : null, live ? r.body() : null, r.generatedAt(), r.partial(), live, revision, r.extractorVersion(), live ? r.contentHash() : null, r.sourceRef());
    }

    private static final class Retry extends RuntimeException {
        private final String code;

        private Retry(String code) {
            super(code);
            this.code = code;
        }
    }
}
