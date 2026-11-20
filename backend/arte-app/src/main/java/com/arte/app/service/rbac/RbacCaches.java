package com.arte.app.service.rbac;

import com.arte.core.cache.CacheManager;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.UUID;

/**
 * RBAC 展示缓存及响应式事务的缓存失效记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 13:17 ✾
 */
@Component
public final class RbacCaches {
    private final CacheManager caches;
    private final boolean persistenceEnabled;
    private final boolean cacheEnabled;

    public RbacCaches(CacheManager caches,
                      @Value("${arte.platform.persistence.enabled:false}") boolean persistenceEnabled,
                      @Value("${arte.platform.persistence.outbox-enabled:false}") boolean relayEnabled) {
        this.caches = caches;
        this.persistenceEnabled = persistenceEnabled;
        this.cacheEnabled = persistenceEnabled && relayEnabled;
    }

    public <V> Mono<V> read(CacheTypeEnum type, String key, Class<V> valueType, Mono<V> source) {
        if (!cacheEnabled) return source;
        return Mono.defer(() -> caches.getCache(type.getCacheName(), String.class, valueType)
                .get(key, ignored -> source));
    }

    Mono<Void> record(PublicTransactionRunner runner, PublicOutboxStore store, CacheTypeEnum... types) {
        if (!persistenceEnabled) return Mono.empty();
        return runner.resource(RbacCaches.class, () -> EnumSet.noneOf(CacheTypeEnum.class)).flatMap(recorded -> {
            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            return Flux.fromArray(types).concatMap(type -> recorded.add(type)
                    ? store.append(PublicEvent.cacheInvalidation(UUID.randomUUID().toString(), type.getCacheName(), 0, now))
                    : Mono.empty(), 1).then();
        });
    }
}
