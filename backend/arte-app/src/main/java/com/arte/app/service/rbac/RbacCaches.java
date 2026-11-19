package com.arte.app.service.rbac;

import com.arte.core.cache.CacheManager;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.spi.platform.JdbcOutboxStore;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * RBAC 展示读的缓存入口与尚未迁移的 JDBC 命令的失效记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 13:17 ✾
 */
@Component
public final class RbacCaches {
    private final CacheManager caches;
    private final ObjectProvider<JdbcOutboxStore> outbox;
    private final ObjectProvider<JdbcTransactionRunner> transactions;
    private final boolean cacheEnabled;

    public RbacCaches(CacheManager caches, ObjectProvider<JdbcOutboxStore> outbox,
                      ObjectProvider<JdbcTransactionRunner> transactions,
                      @Value("${arte.platform.persistence.enabled:false}") boolean persistenceEnabled,
                      @Value("${arte.platform.persistence.outbox-enabled:false}") boolean relayEnabled) {
        this.caches = caches;
        this.outbox = outbox;
        this.transactions = transactions;
        this.cacheEnabled = persistenceEnabled && relayEnabled;
    }

    public <V> Mono<V> read(CacheTypeEnum type, String key, Class<V> valueType, Supplier<V> load) {
        Mono<V> source = Mono.fromCallable(load::get).subscribeOn(Schedulers.boundedElastic());
        if (!cacheEnabled) return source;
        return Mono.defer(() -> caches.getCache(type.getCacheName(), String.class, valueType)
                .get(key, ignored -> source));
    }

    public void record(CacheTypeEnum... types) {
        JdbcOutboxStore store = outbox.getIfAvailable();
        if (store == null) return;
        var recorded = transactions.getObject().resource(RbacCaches.class, () -> EnumSet.noneOf(CacheTypeEnum.class));
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        for (CacheTypeEnum type : types) {
            if (recorded.add(type)) {
                store.append(PublicEvent.cacheInvalidation(UUID.randomUUID().toString(), type.getCacheName(), 0, now));
            }
        }
    }
}
