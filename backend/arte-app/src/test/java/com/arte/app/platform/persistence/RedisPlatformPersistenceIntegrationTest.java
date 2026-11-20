package com.arte.app.platform.persistence;

import com.arte.app.api.platform.OutboxDeliveryService;
import com.arte.app.platform.workspace.WorkspaceDirectoryBrowser;
import com.arte.core.cache.CacheConfig;
import com.arte.core.cache.CacheManager;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.cache.redis.RedissonCacheManager;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.WorkspaceBrowseQuery;
import com.arte.core.pojo.workspace.WorkspaceCandidateKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "platform.test.redis", matches = ".+")
class RedisPlatformPersistenceIntegrationTest {
    private static final Duration DEADLINE = Duration.ofSeconds(5);
    PlatformPersistenceIntegrationTest fixture;
    RedissonClient first, second;
    Scheduler scheduler;
    PlatformPersistenceProperties properties;

    @BeforeEach
    void setup() throws Exception {
        fixture = new PlatformPersistenceIntegrationTest();
        fixture.setup();
        fixture.initialize();
        first = client();
        second = client();
        scheduler = Schedulers.newBoundedElastic(2, 8, "redis-test-persistence");
        properties =
                new PlatformPersistenceProperties(
                        true,
                        2,
                        8,
                        5,
                        15,
                        10,
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(1),
                        Duration.ZERO,
                        Duration.ofMinutes(1),
                        "arte:test:" + UUID.randomUUID() + ":",
                        false);
    }

    RedissonClient client() {
        Config config = new Config();
        config.setThreads(2).setNettyThreads(2);
        config.useSingleServer()
                .setAddress(System.getProperty("platform.test.redis"))
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(2)
                .setTimeout(1000)
                .setConnectTimeout(1000)
                .setRetryAttempts(0);
        return Redisson.create(config);
    }

    RedisOutboxPublisher publisher(RedissonClient redis) {
        return publisher(redis, org.mockito.Mockito.mock(CacheManager.class));
    }

    RedisOutboxPublisher publisher(RedissonClient redis, CacheManager caches) {
        var executor = new PlatformPersistenceExecutor(scheduler, fixture.tx);
        // These fixture rows use H2. R2dbcMySqlIT verifies the production delivery adapter on MySQL.
        var delivery = new OutboxDeliveryService() {
            @Override
            public Mono<List<Delivery>> claim(int limit, Duration lease) {
                return executor.inTransaction(() -> fixture.outbox.claim(limit, lease));
            }

            @Override
            public Mono<Boolean> acknowledge(Delivery delivery) {
                return executor.inTransaction(() -> fixture.outbox.acknowledge(delivery));
            }

            @Override
            public Mono<Boolean> retry(Delivery delivery, Duration delay) {
                return executor.inTransaction(() -> fixture.outbox.retry(delivery, delay));
            }
        };
        return new RedisOutboxPublisher(
                redis,
                delivery,
                fixture.json,
                properties,
                caches);
    }

    @Test
    void twoInstancesShareOneHotKeyRefillWithoutSharingLoadersOrTokens() {
        var config = new CacheConfig();
        config.setKeyPrefix(properties.redisPrefix());
        var a = new RedissonCacheManager(first, config).getCache("coalesce", String.class);
        var b = new RedissonCacheManager(second, config).getCache("coalesce", String.class);
        var started = Sinks.<Boolean>one();
        var reply = Sinks.<String>one();
        var redundant = new AtomicInteger();
        var firstRead = a.get("hot", key -> {
            started.tryEmitValue(true);
            return reply.asMono();
        }).toFuture();
        assertTrue(started.asMono().block(DEADLINE));
        var secondRead = b.get("hot", key -> Mono.fromSupplier(() -> {
            redundant.incrementAndGet();
            return "unexpected";
        })).toFuture();
        try {
            Mono.delay(Duration.ofMillis(120)).block(DEADLINE);
            assertFalse(secondRead.isDone());
            assertEquals(Sinks.EmitResult.OK, reply.tryEmitValue("current"));
            assertEquals("current", Mono.fromFuture(firstRead).block(DEADLINE));
            assertEquals("current", Mono.fromFuture(secondRead).block(DEADLINE));
            assertEquals(0, redundant.get());
        } finally {
            firstRead.cancel(true);
            secondRead.cancel(true);
        }
    }

    @Test
    void cacheInvalidationOutboxVerifiesTheNamespaceAndAcknowledgesAfterClear() {
        var config = new CacheConfig();
        config.setKeyPrefix(properties.redisPrefix());
        var caches = new RedissonCacheManager(first, config);
        var users = caches.getCache(CacheTypeEnum.USER.getCacheName(), String.class);
        var roles = caches.getCache(CacheTypeEnum.ROLE.getCacheName(), String.class);
        assertThrows(IllegalArgumentException.class,
                () -> caches.getCache(CacheTypeEnum.USER.getCacheName(), String.class, Integer.class));
        users.put("member", "stale").block(DEADLINE);
        roles.put("member", "unchanged").block(DEADLINE);
        var event = new PublicEvent("cache-invalidation-it", CommandScope.GLOBAL_RBAC, PublicEvent.CACHE_INVALIDATE,
                1, 2, Instant.parse("2026-11-19T00:00:00Z"),
                Map.of("cacheName", CacheTypeEnum.USER.getCacheName(), "operation", "CLEAR", "cacheScope", "GLOBAL_RBAC"));
        fixture.tx.required(() -> {
            fixture.outbox.append(event);
            return null;
        });
        try (var publisher = publisher(second, caches)) {
            assertEquals(2, publisher.drainOnce().block(DEADLINE));
        }
        assertNull(users.get("member").block(DEADLINE));
        assertEquals("unchanged", roles.get("member").block(DEADLINE));
        assertEquals(2, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM arte_platform_outbox WHERE state=2", Integer.class));
        assertEquals(1, second.getStream(properties.redisPrefix() + "events", StringCodec.INSTANCE).size());
    }

    @AfterEach
    void cleanup() {
        if (first != null && !first.isShutdown()) {
            first.getKeys().deleteByPattern(properties.redisPrefix() + "*");
            first.shutdown();
        }
        if (second != null && !second.isShutdown()) second.shutdown();
        if (scheduler != null) scheduler.dispose();
        fixture.cleanup();
    }

    @Test
    void independentClientsPublishOnceAndKeepDatabaseLedger() {
        try (var a = publisher(first);
             var b = publisher(second)) {
            var results = Mono.zip(a.drainOnce(), b.drainOnce()).block(Duration.ofSeconds(10));
            assertNotNull(results);
            assertEquals(1, results.getT1() + results.getT2());
            assertEquals(
                    1,
                    first.getStream(properties.redisPrefix() + "events", StringCodec.INSTANCE)
                            .size());
            assertEquals(1, fixture.count("outbox"));
            assertEquals(
                    1,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM arte_platform_outbox WHERE state=2",
                            Integer.class));
            assertEquals(0, a.drainOnce().block(Duration.ofSeconds(5)));
        }
    }

    @Test
    void redisCoordinationCannotBypassDatabaseLease() {
        fixture.tx.required(() -> fixture.outbox.claim(10, Duration.ofSeconds(30)));
        first.getLock(properties.redisPrefix() + "outbox:publisher").forceUnlock();
        try (var pub = publisher(second)) {
            assertEquals(0, pub.drainOnce().block(Duration.ofSeconds(5)));
        }
        assertEquals(
                0,
                first.getStream(properties.redisPrefix() + "events", StringCodec.INSTANCE).size());
        fixture.jdbc.update(
                "UPDATE arte_platform_outbox SET available_at=TIMESTAMP '2000-01-01 00:00:00'");
        try (var pub = publisher(second)) {
            assertEquals(1, pub.drainOnce().block(Duration.ofSeconds(5)));
        }
    }

    @Test
    void redisFailureLeavesEventsPendingForRecovery() {
        first.shutdown();
        try (var pub = publisher(first)) {
            assertThrows(
                    RuntimeException.class, () -> pub.drainOnce().block(Duration.ofSeconds(5)));
        }
        assertEquals(
                1,
                fixture.jdbc.queryForObject(
                        "SELECT COUNT(*) FROM arte_platform_outbox WHERE state=0", Integer.class));
        try (var pub = publisher(second)) {
            assertEquals(1, pub.drainOnce().block(Duration.ofSeconds(5)));
        }
    }

    @Test
    void cursorIsSharedAcrossInstancesAndBindsStableSubject() {
        var a =
                new RedisWorkspaceCursorStore(
                        first.reactive(),
                        fixture.json,
                        properties.cursorTtl(),
                        properties.redisPrefix() + "cursor:v3:");
        var b =
                new RedisWorkspaceCursorStore(
                        second.reactive(),
                        fixture.json,
                        properties.cursorTtl(),
                        properties.redisPrefix() + "cursor:v3:");
        Scope scope =
                fixture.preferences
                        .find(fixture.actor.principal().subjectId())
                        .orElseThrow()
                        .defaultScope();
        var cursor = new WorkspaceCursorStore.Cursor(fixture.actor.principal().subjectId(), 3, 20, "",
                WorkspaceCandidateKey.from(fixture.workspaces.find(scope).orElseThrow()));
        String token = a.save(cursor).block(DEADLINE);
        assertEquals(cursor, b.load(token).block(DEADLINE));
        var tenantCursor = new WorkspaceCursorStore.TenantCursor(fixture.actor.principal().subjectId(), 1, 20, "",
                com.arte.core.enums.workspace.TenantTypeEnum.PERSONAL, scope.tenantId());
        String tenantToken = a.saveTenant(tenantCursor).block(DEADLINE);
        assertEquals(tenantCursor, b.loadTenant(tenantToken).block(DEADLINE));
        assertEquals(PlatformErrorCodeEnum.CURSOR_EXPIRED,
                assertThrows(PlatformException.class, () -> b.load(tenantToken).block(DEADLINE)).getCode());
        assertEquals(PlatformErrorCodeEnum.CURSOR_EXPIRED,
                assertThrows(PlatformException.class, () -> b.loadTenant(token).block(DEADLINE)).getCode());
        String oldToken = UUID.randomUUID().toString();
        first.getBucket(properties.redisPrefix() + "cursor:v2:" + oldToken, StringCodec.INSTANCE)
                .set(fixture.json.write(cursor).replace("\"version\":3", "\"version\":2"), properties.cursorTtl());
        assertEquals(PlatformErrorCodeEnum.CURSOR_EXPIRED,
                assertThrows(PlatformException.class, () -> b.load(oldToken).block(DEADLINE)).getCode());
        // 即使旧状态误放在新前缀，也必须按结构版本拒绝。
        first.getBucket(properties.redisPrefix() + "cursor:v3:" + oldToken, StringCodec.INSTANCE)
                .set(fixture.json.write(cursor).replace("\"version\":3", "\"version\":2"), properties.cursorTtl());
        assertEquals(PlatformErrorCodeEnum.CURSOR_EXPIRED,
                assertThrows(PlatformException.class, () -> b.load(oldToken).block(DEADLINE)).getCode());
        var browser = new WorkspaceDirectoryBrowser(PlatformServiceTestFactory.workspaceDirectoryFixture(fixture.services.workspaces(),
                new PlatformPersistenceExecutor(scheduler, fixture.tx)), b);
        assertThrows(IllegalArgumentException.class, () -> browser.browse(fixture.actor, token,
                new WorkspaceBrowseQuery(10, "")).block(DEADLINE));
        var stranger = new TrustedActor(new Principal("stranger",
                PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE),
                Instant.now());
        assertThrows(IllegalArgumentException.class, () -> browser.browse(stranger, token,
                new WorkspaceBrowseQuery(20, "")).block(DEADLINE));
        assertTrue(browser.browse(fixture.actor, token, new WorkspaceBrowseQuery(20, "")).block(DEADLINE).exhausted());
        first.getBucket(properties.redisPrefix() + "cursor:v3:" + token).delete();
        assertEquals(PlatformErrorCodeEnum.CURSOR_EXPIRED,
                assertThrows(PlatformException.class, () -> b.load(token).block(DEADLINE)).getCode());
    }
}
