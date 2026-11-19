package com.arte.core.cache;

import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.function.Function;

/**
 * 类型化缓存读写、回源及限定命名空间的管理操作。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:27 ✾
 */
public interface ReactiveCache<K, V> {

    Mono<CacheLookup<V>> lookup(K key);

    Mono<V> get(K key);

    Mono<Map<K, CacheLookup<V>>> multiLookup(Collection<K> keys);

    Mono<Map<K, V>> multiGet(Collection<K> keys);

    Mono<V> get(K key, Function<K, Mono<V>> loader);

    Mono<Map<K, V>> multiGet(Collection<K> keys, Function<Collection<K>, Mono<Map<K, V>>> loader);

    Mono<Void> put(K key, V value);

    Mono<Void> put(K key, V value, Duration ttl);

    Mono<Void> putPersistent(K key, V value);

    Mono<Void> putNegative(K key, Duration ttl);

    Mono<Void> multiPut(Map<K, V> values);

    Mono<Boolean> evict(K key);

    Mono<Long> multiEvict(Collection<K> keys);

    Mono<Long> evictByPattern(String logicalPattern);

    Mono<Long> clear();

    Mono<Boolean> exists(K key);

    Mono<Boolean> expire(K key, Duration ttl);

    Mono<Long> getExpire(K key);
}
