package com.arte.app.platform.persistence;

import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceDefaultScopeStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceDirectoryService;
import com.arte.app.platform.workspace.WorkspaceDirectoryBrowser;
import com.arte.app.platform.workspace.WorkspaceDirectoryProperties;
import com.arte.core.cache.CacheConfig;
import com.arte.core.cache.CacheManager;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.cache.redis.RedissonCacheManager;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.*;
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

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "platform.test.redis", matches = ".+")
class RedisPlatformPersistenceIntegrationTest {
    private static final Duration DEADLINE = Duration.ofSeconds(5);
    R2dbcPlatformTestFixture fixture;
    Scope scope;
    TrustedActor actor;
    RedissonClient first, second;
    private static final Duration CURSOR_TTL = Duration.ofMinutes(1);
    PlatformOutboxProperties outboxProperties;
    String redisPrefix;

    @BeforeEach
    void setup() throws Exception {
        fixture = new R2dbcPlatformTestFixture();
        var login = fixture.alice();
        scope = fixture.initialize(login).value().workspace().scope();
        actor = fixture.actor(login);
        redisPrefix = "arte:test:" + UUID.randomUUID() + ":";
        first = client();
        second = client();
        outboxProperties = new PlatformOutboxProperties(true, 10, Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ZERO);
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
        return new RedisOutboxPublisher(redis, fixture.outbox, fixture.json, outboxProperties, redisPrefix, caches);
    }

    @Test
    void twoInstancesShareOneHotKeyRefillWithoutSharingLoadersOrTokens() {
        var config = new CacheConfig();
        config.setKeyPrefix(redisPrefix);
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
        config.setKeyPrefix(redisPrefix);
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
        fixture.database.transactions().required(() -> fixture.outbox.append(event)).block(DEADLINE);
        try (var publisher = publisher(second, caches)) {
            assertEquals(2, publisher.drainOnce().block(DEADLINE));
        }
        assertNull(users.get("member").block(DEADLINE));
        assertEquals("unchanged", roles.get("member").block(DEADLINE));
        assertEquals(2L, fixture.database.scalar("SELECT COUNT(*) FROM arte_platform_outbox WHERE state=2", Long.class));
        assertEquals(1, second.getStream(redisPrefix + "events", StringCodec.INSTANCE).size());
    }

    @AfterEach
    void cleanup() {
        try {
            if (second != null && !second.isShutdown()) {
                second.getKeys().deleteByPattern(redisPrefix + "*");
            } else if (first != null && !first.isShutdown()) {
                first.getKeys().deleteByPattern(redisPrefix + "*");
            }
        } finally {
            if (first != null && !first.isShutdown()) first.shutdown();
            if (second != null && !second.isShutdown()) second.shutdown();
            if (fixture != null) fixture.close();
        }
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
                    first.getStream(redisPrefix + "events", StringCodec.INSTANCE)
                            .size());
            assertEquals(1L, fixture.database.scalar("SELECT COUNT(*) FROM arte_platform_outbox", Long.class));
            assertEquals(1L, fixture.database.scalar("SELECT COUNT(*) FROM arte_platform_outbox WHERE state=2", Long.class));
            assertEquals(0, a.drainOnce().block(Duration.ofSeconds(5)));
        }
    }

    @Test
    void redisCoordinationCannotBypassDatabaseLease() {
        assertEquals(1, fixture.outbox.claim(10, Duration.ofSeconds(30)).block(DEADLINE).size());
        first.getLock(redisPrefix + "outbox:publisher").forceUnlock();
        try (var pub = publisher(second)) {
            assertEquals(0, pub.drainOnce().block(Duration.ofSeconds(5)));
        }
        assertEquals(
                0,
                first.getStream(redisPrefix + "events", StringCodec.INSTANCE).size());
        fixture.database.execute("UPDATE arte_platform_outbox SET available_at=TIMESTAMP '2000-01-01 00:00:00' WHERE state=1");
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
        assertEquals(1L, fixture.database.scalar("SELECT COUNT(*) FROM arte_platform_outbox WHERE state=0", Long.class));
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
                        CURSOR_TTL,
                        redisPrefix + "cursor:v3:");
        var b =
                new RedisWorkspaceCursorStore(
                        second.reactive(),
                        fixture.json,
                        CURSOR_TTL,
                        redisPrefix + "cursor:v3:");
        var database = fixture.database;
        var access = new R2dbcWorkspaceAccessStore(database.client(), database.transactions(), fixture.json, fixture.clock);
        var workspace = database.transactions().readOnly(() -> access.displaySnapshot(actor.principal(), scope)).block(DEADLINE).workspace();
        var cursor = new WorkspaceCursorStore.Cursor(actor.principal().subjectId(), 3, 20, "", WorkspaceCandidateKey.from(workspace));
        String token = a.save(cursor).block(DEADLINE);
        assertEquals(cursor, b.load(token).block(DEADLINE));
        var tenantCursor = new WorkspaceCursorStore.TenantCursor(actor.principal().subjectId(), 1, 20, "",
                com.arte.core.enums.workspace.TenantTypeEnum.PERSONAL, scope.tenantId());
        String tenantToken = a.saveTenant(tenantCursor).block(DEADLINE);
        assertEquals(tenantCursor, b.loadTenant(tenantToken).block(DEADLINE));
        assertEquals(PlatformErrorCodeEnum.CURSOR_EXPIRED,
                assertThrows(PlatformException.class, () -> b.load(tenantToken).block(DEADLINE)).getCode());
        assertEquals(PlatformErrorCodeEnum.CURSOR_EXPIRED,
                assertThrows(PlatformException.class, () -> b.loadTenant(token).block(DEADLINE)).getCode());
        String oldToken = UUID.randomUUID().toString();
        first.getBucket(redisPrefix + "cursor:v2:" + oldToken, StringCodec.INSTANCE)
                .set(fixture.json.write(cursor).replace("\"version\":3", "\"version\":2"), CURSOR_TTL);
        assertEquals(PlatformErrorCodeEnum.CURSOR_EXPIRED,
                assertThrows(PlatformException.class, () -> b.load(oldToken).block(DEADLINE)).getCode());
        // 即使旧状态误放在新前缀，也必须按结构版本拒绝。
        first.getBucket(redisPrefix + "cursor:v3:" + oldToken, StringCodec.INSTANCE)
                .set(fixture.json.write(cursor).replace("\"version\":3", "\"version\":2"), CURSOR_TTL);
        assertEquals(PlatformErrorCodeEnum.CURSOR_EXPIRED,
                assertThrows(PlatformException.class, () -> b.load(oldToken).block(DEADLINE)).getCode());
        R2dbcWorkspaceDirectoryService directory = new R2dbcWorkspaceDirectoryService(database.client(), database.transactions(), fixture.identities, fixture.json,
                fixture.clock, new WorkspaceDirectoryProperties(null, null, null, null),
                new R2dbcWorkspaceDefaultScopeStore(database.client()));
        var browser = new WorkspaceDirectoryBrowser(directory, b);
        assertThrows(IllegalArgumentException.class, () -> browser.browse(actor, token,
                new WorkspaceBrowseQuery(10, "")).block(DEADLINE));
        var stranger = new TrustedActor(new Principal("stranger",
                PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE),
                Instant.now());
        assertThrows(IllegalArgumentException.class, () -> browser.browse(stranger, token,
                new WorkspaceBrowseQuery(20, "")).block(DEADLINE));
        assertTrue(browser.browse(actor, token, new WorkspaceBrowseQuery(20, "")).block(DEADLINE).exhausted());
        first.getBucket(redisPrefix + "cursor:v3:" + token).delete();
        assertEquals(PlatformErrorCodeEnum.CURSOR_EXPIRED,
                assertThrows(PlatformException.class, () -> b.load(token).block(DEADLINE)).getCode());
    }
}
