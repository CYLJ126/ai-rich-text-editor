package com.arte.app.platform.persistence;

import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.utils.platform.PlatformChecks;
import org.redisson.api.RedissonReactiveClient;
import org.redisson.client.codec.StringCodec;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * Shared short lived navigation state only; never caches an authorization decision.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:03 ✾
 */
public final class RedisWorkspaceCursorStore implements WorkspaceCursorStore {
    private final RedissonReactiveClient redis;
    private final PlatformJson json;
    private final Duration ttl;
    private final String prefix;
    private final String tenantPrefix;

    public RedisWorkspaceCursorStore(RedissonReactiveClient redis, PlatformJson json, Duration ttl, String prefix) {
        this.redis = redis;
        this.json = json;
        this.ttl = ttl;
        this.prefix = prefix;
        this.tenantPrefix = prefix + "tenant:v1:";
    }

    @Override
    public Mono<String> save(Cursor cursor) {
        return save(prefix, cursor);
    }

    @Override
    public Mono<Cursor> load(String token) {
        return load(prefix, token, Cursor.class);
    }

    @Override
    public Mono<String> saveTenant(TenantCursor cursor) {
        return save(tenantPrefix, cursor);
    }

    @Override
    public Mono<TenantCursor> loadTenant(String token) {
        return load(tenantPrefix, token, TenantCursor.class);
    }

    private Mono<String> save(String namespace, Object cursor) {
        return Mono.defer(() -> {
            String token = UUID.randomUUID().toString();
            return redis.<String>getBucket(namespace + token, StringCodec.INSTANCE)
                    .set(json.write(cursor), ttl).thenReturn(token);
        }).onErrorMap(failure -> unavailable());
    }

    private <T> Mono<T> load(String namespace, String token, Class<T> type) {
        return Mono.defer(() -> {
            PlatformChecks.id(token, "cursor");
            UUID.fromString(token);
            return Mono.defer(() -> redis.<String>getBucket(namespace + token, StringCodec.INSTANCE).get())
                    .onErrorMap(failure -> unavailable())
                    .map(value -> Objects.requireNonNull(json.read(value, type)))
                    .onErrorMap(failure -> !(failure instanceof PlatformException), ignored -> expired())
                    .switchIfEmpty(Mono.error(RedisWorkspaceCursorStore::expired));
        });
    }

    private static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "workspace-cursor");
    }

    private static PlatformException expired() {
        return new PlatformException(PlatformErrorCodeEnum.CURSOR_EXPIRED, "workspace-cursor");
    }
}
