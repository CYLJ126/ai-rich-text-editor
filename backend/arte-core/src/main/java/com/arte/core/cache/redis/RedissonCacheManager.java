package com.arte.core.cache.redis;

import com.arte.core.cache.*;
import org.redisson.api.RedissonClient;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基于 Redisson 的缓存管理器实现
 *
 * @author zhangsc
 * @since 2026/3/5 11:03
 */
public class RedissonCacheManager extends AbstractCacheManager implements CacheManager {

    private final RedissonClient redis;
    private final ConcurrentHashMap<String, Registration> cacheMap = new ConcurrentHashMap<>();
    private final CacheConfig defaultConfig;

    public RedissonCacheManager(RedissonClient redis, CacheConfig defaultConfig) {
        this.redis = redis;
        this.defaultConfig = defaultConfig;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <K, V> ReactiveCache<K, V> getCache(String cacheName, Class<K> keyType, Class<V> valueType) {
        return (ReactiveCache<K, V>) register(cacheName, keyType, valueType).cache();
    }

    @Override
    public <V> ReactiveCache<String, V> getCache(String cacheName, Class<V> valueType) {
        return getCache(cacheName, String.class, valueType);
    }

    private <K, V> Registration register(String name, Class<K> keyType, Class<V> valueType) {
        var registration = cacheMap.computeIfAbsent(name, ignored -> new Registration(keyType, valueType,
                new RedissonReactiveCache<>(redis, name, keyType, valueType, defaultConfig)));
        if (!registration.keyType().equals(keyType) || !registration.valueType().equals(valueType)) {
            throw new IllegalArgumentException("Cache type conflicts with registered namespace: " + name);
        }
        return registration;
    }

    /**
     * 固定同名缓存的键和值类型。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 13:09 ✾
     */
    private record Registration(Class<?> keyType, Class<?> valueType,
                                ReactiveCache<?, ?> cache) {
    }

    @Override
    public Set<String> getCacheNames() {
        return Set.copyOf(cacheMap.keySet());
    }

    @Override
    public Mono<Long> clear(CacheTypeEnum type) {
        return Mono.defer(() -> {
            var registered = cacheMap.get(type.getCacheName());
            if (registered == null) {
                return Mono.error(new IllegalStateException("Cache namespace has not been registered"));
            }
            return registered.cache().clear();
        });
    }

    @Override
    public Mono<Map<String, Object>> getStats() {
        return Mono.fromSupplier(() -> {
            Set<String> names = getCacheNames();
            return Map.of("cacheNames", names, "activeCaches", names.size());
        });
    }
}

