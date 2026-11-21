package com.arte.ainew.application.search;

import com.arte.ainew.config.NewAiSearchProperties;
import com.arte.ainew.pojo.search.SearchSync.Status;
import com.arte.ainew.spi.search.ConversationSearchIndexLock;
import com.arte.ainew.spi.search.ConversationSearchSyncStore;
import com.arte.ainew.spi.search.ConversationSearchWriter;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

/**
 * 内部运维入口，不开放用户 HTTP；不自动删除旧代际。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
public final class ConversationSearchMaintenance {

    private final ConversationSearchIndexLock indexLock;
    private final ConversationSearchSyncStore.Reactive reactiveStore;
    private final ConversationSearchIndexLock.Reactive reactiveLock;
    private final ConversationSearchWriter writer;
    private final ConversationSearchSyncStore store;
    private final NewAiSearchProperties properties;
    private final Scheduler scheduler;
    private final ConversationSearchSyncWorker worker;

    public ConversationSearchMaintenance(ConversationSearchWriter writer, ConversationSearchSyncStore store, NewAiSearchProperties properties, Scheduler scheduler, ConversationSearchSyncWorker worker) {
        this(writer, store, properties, scheduler, worker, null);
    }

    public ConversationSearchMaintenance(ConversationSearchWriter writer, ConversationSearchSyncStore store, NewAiSearchProperties properties, Scheduler scheduler, ConversationSearchSyncWorker worker, ConversationSearchIndexLock indexLock) {
        this(writer, store, properties, scheduler, worker, indexLock, null, null);
    }

    public ConversationSearchMaintenance(ConversationSearchWriter writer, ConversationSearchSyncStore store, NewAiSearchProperties properties,
                                          Scheduler scheduler, ConversationSearchSyncWorker worker, ConversationSearchIndexLock indexLock,
                                          ConversationSearchSyncStore.Reactive reactiveStore, ConversationSearchIndexLock.Reactive reactiveLock) {
        this.writer = writer;
        this.store = store;
        this.reactiveStore = reactiveStore;
        this.reactiveLock = reactiveLock;
        this.properties = properties;
        this.scheduler = scheduler;
        this.worker = worker;
        this.indexLock = indexLock;
    }

    public Mono<Void> create(String generation) {
        if (reactiveStore != null) return Mono.<Void>fromCallable(() -> {
            writer.createGeneration(generation);
            return null;
        }).subscribeOn(scheduler).then(reactiveStore.register(generation, properties.index().rulesVersion()));
        return Mono.<Void>fromCallable(() -> {
            writer.createGeneration(generation);
            store.register(generation, properties.index().rulesVersion());
            return null;
        }).subscribeOn(scheduler);
    }

    /**
     * 显式推进指定新代际；多实例仍由数据库租约串行仲裁。
     */
    public Mono<Status> advance(String generation) {
        if (reactiveStore != null) return worker.tick(generation, scheduler).then(reactiveStore.status(generation));
        return Mono.fromCallable(() -> {
            worker.tick(generation);
            return store.status(generation);
        }).subscribeOn(scheduler);
    }

    public Mono<Status> status(String generation) {
        if (reactiveStore != null) return reactiveStore.status(generation);
        return Mono.fromCallable(() -> store.status(generation)).subscribeOn(scheduler);
    }

    /**
     * 创建一次性校准凭据；Worker 完整扫描和校准后才能切换（回退也一样）。
     */
    public Mono<Long> prepareActivation(String generation) {
        if (reactiveStore != null) return reactiveStore.register(generation, properties.index().rulesVersion())
                .then(withLease(generation, "prepare", reactiveStore::prepareActivation));
        return Mono.fromCallable(() -> {
            store.register(generation, properties.index().rulesVersion());
            var lease = store.acquire(generation, "prepare-" + java.util.UUID.randomUUID(), properties.sync().lease());
            if (lease == null) throw new IllegalStateException("Generation is being scanned");
            try {
                return store.prepareActivation(lease);
            } finally {
                store.release(lease);
            }
        }).subscribeOn(scheduler);
    }

    public Mono<Void> activate(String generation, long validationEpoch) {
        if (reactiveStore != null) return reactiveLock.locked(() -> withLease(generation, "activate", lease ->
                reactiveStore.status(generation).flatMap(status -> {
                    if (!"READY".equals(status.state())) return Mono.error(new IllegalStateException("Backfill and reconciliation must complete before alias switch"));
                    return reactiveStore.consumeActivation(lease, validationEpoch).then(Mono.<Void>fromCallable(() -> {
                        writer.activateGeneration(generation);
                        return null;
                    }).subscribeOn(scheduler));
                })));
        return Mono.<Void>fromCallable(() -> {
            if (indexLock != null) return indexLock.locked(() -> activateLocked(generation, validationEpoch));
            return activateLocked(generation, validationEpoch);
        }).subscribeOn(scheduler);
    }

    private <T> Mono<T> withLease(String generation, String purpose, java.util.function.Function<com.arte.ainew.pojo.search.SearchSync.Lease, Mono<T>> work) {
        return Mono.usingWhen(Mono.defer(() -> reactiveStore.acquire(generation, purpose + "-" + java.util.UUID.randomUUID(), properties.sync().lease()))
                        .switchIfEmpty(Mono.error(() -> new IllegalStateException("Generation is being scanned"))),
                work, reactiveStore::release, (lease, failure) -> reactiveStore.release(lease), reactiveStore::release);
    }

    private Void activateLocked(String generation, long validationEpoch) throws Exception {
        var lease = store.acquire(generation, "activate-" + java.util.UUID.randomUUID(), properties.sync().lease());
        if (lease == null) throw new IllegalStateException("Generation is being scanned");
        try {
            if (!"READY".equals(store.status(generation).state()))
                throw new IllegalStateException("Backfill and reconciliation must complete before alias switch");
            store.consumeActivation(lease, validationEpoch);
            writer.activateGeneration(generation);
        } finally {
            store.release(lease);
        }
        return null;
    }
}
