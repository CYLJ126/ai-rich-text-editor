package com.arte.core.cache.redis;

import com.arte.core.cache.CacheConfig;
import com.arte.core.cache.CacheLookup;
import com.arte.core.cache.ReactiveCache;
import com.arte.core.serialize.SerializerFactory;
import org.redisson.api.RBucketReactive;
import org.redisson.api.RedissonClient;
import org.redisson.api.RedissonReactiveClient;
import org.redisson.api.options.KeysScanOptions;
import org.redisson.client.codec.ByteArrayCodec;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 使用 Redisson 响应式命令保存带格式版本和 TTL 的缓存记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:29 ✾
 */
public final class RedissonReactiveCache<K, V> implements ReactiveCache<K, V> {

    private static final JsonMapper JSON = SerializerFactory.buildJsonMapperWithoutTypeProperty().rebuild()
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION).build();
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_-]+");
    private static final Pattern PREFIX = Pattern.compile("[a-zA-Z0-9_-]+(?::[a-zA-Z0-9_-]+)*:?");
    private static final int MAX_BATCH_KEYS = 256;
    private static final int REDIS_BATCH_SIZE = 32;
    private static final int MAX_RECORD_BYTES = 256 * 1024;
    private static final int MAX_WRITE_BYTES = 4 * 1024 * 1024;
    private static final Duration CLEANUP_DEADLINE = Duration.ofSeconds(30);
    private static final Duration REFILL_POLL_INTERVAL = Duration.ofMillis(50);

    private final RedissonClient client;
    private final RedissonReactiveClient redis;
    private final String namespace;
    private final String refillNamespace;
    private final Class<K> keyType;
    private final Class<V> valueType;
    private final boolean cacheMissing;
    private final Duration defaultTtl;
    private final Duration negativeTtl;
    private final Duration loadDeadline;
    private final Semaphore loadPermits = new Semaphore(8);
    private final Semaphore waitingRefills = new Semaphore(32);

    public RedissonReactiveCache(RedissonClient client, String name,
                                 Class<K> keyType, Class<V> valueType, CacheConfig config) {
        this.client = Objects.requireNonNull(client);
        this.redis = client.reactive();
        String prefix = Objects.requireNonNullElse(config.getKeyPrefix(), "cache");
        if (!NAME.matcher(name).matches() || !PREFIX.matcher(prefix).matches()) {
            throw new IllegalArgumentException("Invalid cache namespace");
        }
        if (keyType != String.class && keyType != Long.class && keyType != Integer.class && keyType != UUID.class) {
            throw new IllegalArgumentException("Unsupported cache key type");
        }
        String cachePrefix = prefix.replaceFirst(":$", "") + ":" + name + ":";
        this.namespace = cachePrefix + "v1:";
        this.refillNamespace = cachePrefix + "load:v1:";
        this.keyType = keyType;
        this.valueType = Objects.requireNonNull(valueType);
        this.cacheMissing = config.isCacheMissing();
        this.defaultTtl = ttl(config.getDefaultTtl());
        this.negativeTtl = ttl(config.getNegativeTtl());
        this.loadDeadline = ttl(config.getLoadDeadline());
    }

    @Override
    public Mono<CacheLookup<V>> lookup(K key) {
        return Mono.defer(() -> bucket(key).get().map(this::decode).defaultIfEmpty(new CacheLookup.Miss<>()));
    }

    @Override
    public Mono<V> get(K key) {
        return lookup(key).flatMap(this::hitOrEmpty);
    }

    @Override
    public Mono<Map<K, CacheLookup<V>>> multiLookup(Collection<K> keys) {
        return Mono.defer(() -> Flux.fromIterable(batchKeys(keys))
                .buffer(REDIS_BATCH_SIZE)
                .concatMap(batch -> redis.getBuckets(ByteArrayCodec.INSTANCE)
                        .<byte[]>get(batch.stream().map(this::redisKey).toArray(String[]::new))
                        .flatMapIterable(values -> batch.stream().map(key -> {
                            byte[] record = values.get(redisKey(key));
                            CacheLookup<V> lookup = record == null ? new CacheLookup.Miss<>() : decode(record);
                            return Map.entry(key, lookup);
                        }).toList()), 1)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .map(Map::copyOf));
    }

    @Override
    public Mono<Map<K, V>> multiGet(Collection<K> keys) {
        return multiLookup(keys).map(RedissonReactiveCache::hits);
    }

    @Override
    public Mono<V> get(K key, Function<K, Mono<V>> loader) {
        Objects.requireNonNull(loader);
        return lookup(key).flatMap(result -> {
            if (!(result instanceof CacheLookup.Miss<?>)) {
                return hitOrEmpty(result);
            }
            return coalesce(key, loader).flatMap(this::hitOrEmpty);
        });
    }

    private Mono<CacheLookup<V>> coalesce(K key, Function<K, Mono<V>> loader) {
        return Mono.defer(() -> {
            if (!waitingRefills.tryAcquire()) {
                return Mono.error(new RejectedExecutionException("Cache refill wait limit reached"));
            }
            return Mono.using(() -> waitingRefills, permits -> readOrRefill(key, loader).timeout(loadDeadline),
                    Semaphore::release);
        });
    }

    private Mono<CacheLookup<V>> readOrRefill(K key, Function<K, Mono<V>> loader) {
        return lookup(key).flatMap(current -> {
            if (!(current instanceof CacheLookup.Miss<?>)) return Mono.just(current);
            var lock = client.getLock(refillNamespace + keyType.cast(key));
            return RedissonLease.tryUse(lock, loadDeadline.plusSeconds(1), () ->
                            lookup(key).flatMap(rechecked -> rechecked instanceof CacheLookup.Miss<?>
                                    ? loadSingle(key, loader) : Mono.just(rechecked)))
                    .switchIfEmpty(Mono.delay(REFILL_POLL_INTERVAL)
                            .then(Mono.defer(() -> readOrRefill(key, loader))));
        });
    }

    private Mono<CacheLookup<V>> loadSingle(K key, Function<K, Mono<V>> loader) {
        return load(() -> loader.apply(key))
                .<CacheLookup<V>>flatMap(value -> put(key, value).thenReturn(new CacheLookup.Hit<>(value)))
                .switchIfEmpty(Mono.defer(() -> cacheMissing
                        ? putNegative(key, negativeTtl).thenReturn(new CacheLookup.Negative<>())
                        : Mono.just(new CacheLookup.Miss<>())));
    }

    @Override
    public Mono<Map<K, V>> multiGet(Collection<K> keys, Function<Collection<K>, Mono<Map<K, V>>> loader) {
        Objects.requireNonNull(loader);
        return multiLookup(keys).flatMap(results -> {
            var found = hits(results);
            var misses = results.entrySet().stream().filter(entry -> entry.getValue() instanceof CacheLookup.Miss<?>)
                    .map(Map.Entry::getKey).toList();
            if (misses.isEmpty()) {
                return Mono.just(Map.copyOf(found));
            }
            return load(() -> loader.apply(misses))
                    .switchIfEmpty(Mono.error(new IllegalStateException("Batch cache loader must return a result map")))
                    .flatMap(loaded -> {
                        var snapshot = Map.copyOf(loaded);
                        if (!misses.containsAll(snapshot.keySet())) {
                            return Mono.error(new IllegalArgumentException("Cache loader returned an unrequested key"));
                        }
                        Mono<Void> negatives = cacheMissing
                                ? Flux.fromIterable(misses).filter(key -> !snapshot.containsKey(key))
                                        .concatMap(key -> putNegative(key, negativeTtl), 1).then()
                                : Mono.empty();
                        return multiPut(snapshot).then(negatives).then(Mono.fromSupplier(() -> {
                            found.putAll(snapshot);
                            return Map.copyOf(found);
                        }));
                    });
        });
    }

    @Override
    public Mono<Void> put(K key, V value) {
        return put(key, value, defaultTtl);
    }

    @Override
    public Mono<Void> put(K key, V value, Duration ttl) {
        return Mono.defer(() -> bucket(key).set(encode(value), ttl(ttl)));
    }

    @Override
    public Mono<Void> putPersistent(K key, V value) {
        return Mono.defer(() -> bucket(key).set(encode(value)));
    }

    @Override
    public Mono<Void> putNegative(K key, Duration ttl) {
        return Mono.defer(() -> bucket(key).set(checkedRecord(JSON.createObjectNode()
                .put("version", 1).put("kind", "NEGATIVE")), ttl(ttl)));
    }

    @Override
    public Mono<Void> multiPut(Map<K, V> values) {
        return Mono.defer(() -> {
            var encoded = new LinkedHashMap<String, byte[]>();
            long bytes = 0;
            for (var entry : values.entrySet()) {
                if (encoded.size() == MAX_BATCH_KEYS) {
                    throw new IllegalArgumentException("Cache batch exceeds key limit");
                }
                byte[] body = encode(entry.getValue());
                bytes += body.length;
                if (bytes > MAX_WRITE_BYTES) {
                    throw new IllegalArgumentException("Cache batch exceeds byte limit");
                }
                encoded.put(redisKey(entry.getKey()), body);
            }
            return Flux.fromIterable(encoded.entrySet())
                    .flatMap(entry -> redis.<byte[]>getBucket(entry.getKey(), ByteArrayCodec.INSTANCE)
                            .set(entry.getValue(), defaultTtl), 8)
                    .then();
        });
    }

    @Override
    public Mono<Boolean> evict(K key) {
        return Mono.defer(() -> bucket(key).delete());
    }

    @Override
    public Mono<Long> multiEvict(Collection<K> keys) {
        return Mono.defer(() -> Flux.fromIterable(batchKeys(keys))
                .map(this::redisKey)
                .buffer(REDIS_BATCH_SIZE)
                .concatMap(batch -> redis.getKeys().unlink(batch.toArray(String[]::new)), 1)
                .reduce(0L, Long::sum));
    }

    @Override
    public Mono<Long> evictByPattern(String logicalPattern) {
        return Mono.defer(() -> redis.getKeys().getKeys(KeysScanOptions.defaults()
                        .pattern(namespace + Objects.requireNonNull(logicalPattern)).chunkSize(REDIS_BATCH_SIZE))
                .buffer(REDIS_BATCH_SIZE)
                .concatMap(batch -> redis.getKeys().unlink(batch.toArray(String[]::new)), 1)
                .reduce(0L, Long::sum)
                .timeout(CLEANUP_DEADLINE));
    }

    @Override
    public Mono<Long> clear() {
        return evictByPattern("*");
    }

    @Override
    public Mono<Boolean> exists(K key) {
        return Mono.defer(() -> bucket(key).isExists());
    }

    @Override
    public Mono<Boolean> expire(K key, Duration ttl) {
        return Mono.defer(() -> bucket(key).expire(ttl(ttl)));
    }

    @Override
    public Mono<Long> getExpire(K key) {
        return Mono.defer(() -> bucket(key).remainTimeToLive());
    }

    private <T> Mono<T> load(Supplier<Mono<T>> loader) {
        return Mono.defer(() -> {
            if (!loadPermits.tryAcquire()) {
                return Mono.error(new RejectedExecutionException("Cache load limit reached"));
            }
            return Mono.using(() -> loadPermits, permits -> Mono.defer(loader).timeout(loadDeadline), Semaphore::release);
        });
    }

    private String redisKey(K key) {
        return namespace + keyType.cast(Objects.requireNonNull(key));
    }

    private RBucketReactive<byte[]> bucket(K key) {
        return redis.getBucket(redisKey(key), ByteArrayCodec.INSTANCE);
    }

    private CacheLookup<V> decode(byte[] bytes) {
        if (bytes.length > MAX_RECORD_BYTES) {
            throw new IllegalStateException("Cache record exceeds byte limit");
        }
        JsonNode entry = JSON.readTree(bytes);
        if (entry == null || !entry.isObject() || !entry.path("version").isIntegralNumber()
                || !entry.path("version").canConvertToInt() || entry.path("version").asInt() != 1) {
            throw new IllegalStateException("Unsupported cache record format");
        }
        if ("NEGATIVE".equals(entry.path("kind").asText()) && entry.size() == 2) {
            return new CacheLookup.Negative<>();
        }
        JsonNode value = entry.path("value");
        if (!"VALUE".equals(entry.path("kind").asText()) || entry.size() != 4 || value.isMissingNode()
                || value.isNull() || !valueType.getName().equals(entry.path("type").asText())) {
            throw new IllegalStateException("Invalid typed cache record");
        }
        return new CacheLookup.Hit<>(JSON.treeToValue(value, valueType));
    }

    private byte[] encode(V value) {
        var entry = JSON.createObjectNode().put("version", 1).put("kind", "VALUE").put("type", valueType.getName());
        entry.set("value", JSON.valueToTree(valueType.cast(Objects.requireNonNull(value))));
        return checkedRecord(entry);
    }

    private static byte[] checkedRecord(JsonNode entry) {
        byte[] record = JSON.writeValueAsBytes(entry);
        if (record.length > MAX_RECORD_BYTES) {
            throw new IllegalArgumentException("Cache record exceeds byte limit");
        }
        return record;
    }

    private Collection<K> batchKeys(Collection<K> keys) {
        var result = new LinkedHashSet<K>();
        for (K key : keys) {
            result.add(keyType.cast(Objects.requireNonNull(key)));
            if (result.size() > MAX_BATCH_KEYS) {
                throw new IllegalArgumentException("Cache batch exceeds key limit");
            }
        }
        return result;
    }

    private Mono<V> hitOrEmpty(CacheLookup<V> lookup) {
        return lookup instanceof CacheLookup.Hit<V> hit ? Mono.just(hit.value()) : Mono.empty();
    }

    private static <K, V> Map<K, V> hits(Map<K, CacheLookup<V>> results) {
        var found = new LinkedHashMap<K, V>();
        results.forEach((key, result) -> {
            if (result instanceof CacheLookup.Hit<V> hit) {
                found.put(key, hit.value());
            }
        });
        return found;
    }

    private static Duration ttl(Duration ttl) {
        if (Objects.requireNonNull(ttl).toMillis() < 1) {
            throw new IllegalArgumentException("Cache duration must be at least one millisecond");
        }
        return ttl;
    }
}
