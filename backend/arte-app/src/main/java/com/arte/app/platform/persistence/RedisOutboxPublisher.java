package com.arte.app.platform.persistence;

import com.arte.app.api.platform.OutboxDeliveryService;
import com.arte.core.cache.CacheManager;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.cache.redis.RedissonLease;
import com.arte.core.pojo.platform.PublicEvent;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.StreamAddArgs;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.Arrays;

/**
 * At least once delivery. Consumers deduplicate by eventId; Redis is transport, not the durable
 * ledger.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:03 ✾
 */
public final class RedisOutboxPublisher implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RedisOutboxPublisher.class);
    private final RedissonClient redis;
    private final OutboxDeliveryService outbox;
    private final PlatformPersistenceExecutor executor;
    private final PlatformJson json;
    private final PlatformPersistenceProperties properties;
    private final CacheManager caches;
    private Disposable polling;

    public RedisOutboxPublisher(
            RedissonClient redis,
            OutboxDeliveryService outbox,
            PlatformPersistenceExecutor executor,
            PlatformJson json,
            PlatformPersistenceProperties properties,
            CacheManager caches) {
        this.redis = redis;
        this.outbox = outbox;
        this.executor = executor;
        this.json = json;
        this.properties = properties;
        this.caches = caches;
    }

    public Mono<Integer> drainOnce() {
        return Mono.defer(() -> RedissonLease.tryUse(redis.getLock(properties.redisPrefix() + "outbox:publisher"),
                properties.lease(), this::publishBatch)).defaultIfEmpty(0);
    }

    private Mono<Integer> publishBatch() {
        return executor.inTransaction(
                        () -> outbox.claim(properties.outboxBatchSize(), properties.lease()))
                .flatMapMany(Flux::fromIterable)
                .concatMap(this::deliver, 1)
                .reduce(0, Integer::sum);
    }

    private Mono<Integer> deliver(OutboxDeliveryService.Delivery delivery) {
        return send(delivery.event())
                .then(executor.inTransaction(() -> outbox.acknowledge(delivery)))
                .map(acknowledged -> acknowledged ? 1 : 0)
                .onErrorResume(
                        failure -> {
                            LOG.warn(
                                    "Platform event delivery deferred, eventId={}, type={}",
                                    delivery.event().id(),
                                    failure.getClass().getSimpleName());
                            return executor.inTransaction(
                                            () -> outbox.retry(delivery, properties.retryDelay()))
                                    .thenReturn(0);
                        });
    }

    private Mono<Void> send(PublicEvent event) {
        return Mono.defer(
                () -> {
                    if (PublicEvent.CACHE_INVALIDATE.equals(event.eventType())) {
                        var attributes = event.attributes();
                        if (event.schemaVersion() != 1 || attributes.size() != 3
                                || !"CLEAR".equals(attributes.get("operation"))
                                || !"GLOBAL_RBAC".equals(attributes.get("cacheScope"))) {
                            return Mono.error(new IllegalArgumentException("Invalid cache invalidation event"));
                        }
                        var type = Arrays.stream(CacheTypeEnum.values())
                                .filter(cache -> cache.getCacheName().equals(attributes.get("cacheName")))
                                .findFirst().orElseThrow(() -> new IllegalArgumentException("Unsupported cache namespace"));
                        return caches.clear(type).then();
                    }
                    RStream<String, String> stream =
                            redis.getStream(
                                    properties.redisPrefix() + "events", StringCodec.INSTANCE);
                    var attributes = Map.of("eventId", event.id(), "event", json.write(event));
                    var future = stream.addAsync(StreamAddArgs.entries(attributes));
                    return Mono.fromFuture(future.toCompletableFuture(), true)
                            .switchIfEmpty(Mono.error(() -> new IllegalStateException("Missing stream message ID")))
                            .then();
                });
    }

    public synchronized void start() {
        if (polling != null) return;
        polling =
                Flux.interval(properties.pollInterval())
                        .onBackpressureDrop()
                        .concatMap(
                                tick ->
                                        drainOnce()
                                                .onErrorResume(
                                                        failure -> {
                                                            LOG.warn(
                                                                    "Platform outbox unavailable,"
                                                                            + " type={}",
                                                                    failure.getClass()
                                                                            .getSimpleName());
                                                            return Mono.empty();
                                                        }),
                                1)
                        .subscribe();
    }

    @Override
    public synchronized void close() {
        if (polling != null) {
            polling.dispose();
            polling = null;
        }
    }
}
