package com.arte.app.platform.persistence;

import com.arte.app.api.rbac.TokenService;
import com.arte.app.common.constant.WebsiteNewsParamHandler;
import com.arte.app.common.enums.WebsiteResolveTypeEnum;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.pojo.home.website.NewsVo;
import com.arte.app.pojo.home.website.WebsiteInfoDto;
import com.arte.app.pojo.rbac.UserDto;
import com.arte.app.service.home.WebsiteInfoServiceImpl;
import com.arte.app.service.home.website.NewsListParser;
import com.arte.app.service.rbac.ReactiveOnlineSessions;
import com.arte.app.web.controller.rbac.AuthorizationController;
import com.arte.core.cache.CacheConfig;
import com.arte.core.cache.CacheLookup;
import com.arte.core.cache.redis.RedissonReactiveCache;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.serialize.SerializerFactory;
import com.arte.core.utils.crypto.Sm3Util;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.MockMakers;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.client.codec.StringCodec;
import org.redisson.codec.JsonJackson3Codec;
import org.redisson.config.Config;
import org.springframework.http.HttpHeaders;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.RowsFetchSpec;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.net.URI;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 在隔离 Redis 验证 Redisson 4.8.0 的缓存记录、命名空间与过期语义。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:29 ✾
 */
class RedissonReactiveCacheIT {

    private static final Duration DEADLINE = Duration.ofSeconds(10);
    private static final String PREFIX = "arte-r3-" + UUID.randomUUID();
    private static RedissonClient client;

    @BeforeAll
    static void connect() {
        String address = System.getenv("ARTE_R3_TEST_REDIS_URL");
        assumeTrue(address != null, "Set ARTE_R3_TEST_REDIS_URL to isolated Redis");
        var uri = URI.create(address);
        assertTrue("127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost()));
        var config = new Config();
        config.setCodec(new JsonJackson3Codec(SerializerFactory.buildJsonMapperWithTypeProperty()));
        config.useSingleServer().setAddress(address).setConnectionMinimumIdleSize(1).setConnectionPoolSize(4);
        client = Redisson.create(config);
    }

    @AfterAll
    static void disconnect() {
        if (client == null) return;
        try {
            client.reactive().getKeys().getKeysByPattern(PREFIX + ":*")
                    .buffer(32)
                    .concatMap(keys -> client.reactive().getKeys().unlink(keys.toArray(String[]::new)), 1)
                    .then().block(DEADLINE);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void lookupDistinguishesValueNegativeAndMissAndRoundTripsTheExistingRbacType() {
        var cache = new RedissonReactiveCache<>(client, "users", String.class, UserDto.class, configuration(false));
        var user = new UserDto();
        user.setId(23L);
        user.setUserName("a:说明[*]");
        user.setStatus(StatusEnum.DOING);
        user.setCreateTime(LocalDateTime.parse("2026-11-19T12:00:00"));
        user.setRoles(List.of("reader"));
        var deferred = cache.put("user", user);
        assertInstanceOf(CacheLookup.Miss.class, cache.lookup("user").block(DEADLINE));
        deferred.block(DEADLINE);
        cache.putNegative("absent", Duration.ofSeconds(30)).block(DEADLINE);
        var lookup = cache.multiLookup(List.of("user", "absent", "user", "uncached")).block(DEADLINE);
        assertEquals(3, lookup.size());
        assertInstanceOf(CacheLookup.Hit.class, lookup.get("user"));
        assertInstanceOf(CacheLookup.Negative.class, lookup.get("absent"));
        assertInstanceOf(CacheLookup.Miss.class, lookup.get("uncached"));
        var hits = cache.multiGet(List.of("user", "absent", "uncached")).block(DEADLINE);
        assertEquals(Set.of("user"), hits.keySet());
        UserDto reloaded = hits.get("user");
        assertEquals(user.getId(), reloaded.getId());
        assertEquals(user.getUserName(), reloaded.getUserName());
        assertEquals(user.getStatus(), reloaded.getStatus());
        assertEquals(user.getCreateTime(), reloaded.getCreateTime());
        assertEquals(user.getRoles(), reloaded.getRoles());
        assertTrue(cache.exists("absent").block(DEADLINE));
        assertFalse(cache.exists("uncached").block(DEADLINE));
        assertNull(cache.get("absent").block(DEADLINE));
    }

    @Test
    void batchesUseAtomicPerKeyTtlAndOnlyClearTheRequestedNamespace() {
        var cache = strings("ttl", false);
        var neighbor = strings("ttl-neighbor", false);
        neighbor.putPersistent("t:1", "outside").block(DEADLINE);
        cache.multiPut(Map.of("t:1", "first", "t:2", "second", "z", "kept")).block(DEADLINE);
        for (String key : List.of("t:1", "t:2", "z")) {
            var remaining = cache.getExpire(key).block(DEADLINE);
            assertTrue(remaining > 0 && remaining <= 30_000);
        }
        assertEquals(2L, cache.evictByPattern("t:*").block(DEADLINE));
        assertEquals(1L, cache.clear().block(DEADLINE));
        assertEquals(-2L, cache.getExpire("z").block(DEADLINE));
        assertEquals(-1L, neighbor.getExpire("t:1").block(DEADLINE));
        assertTrue(neighbor.expire("t:1", Duration.ofSeconds(30)).block(DEADLINE));
        assertTrue(neighbor.evict("t:1").block(DEADLINE));
        assertFalse(neighbor.evict("t:1").block(DEADLINE));
        assertEquals(0L, neighbor.multiEvict(List.of()).block(DEADLINE));
        assertEquals(Map.of(), neighbor.multiLookup(List.of()).block(DEADLINE));
    }

    @Test
    void onlyTrueMissesInvokeLoadersAndRedisAndLoaderErrorsStayVisible() {
        var cache = strings("load", true);
        var called = new AtomicInteger();
        assertNull(cache.get("absent", key -> Mono.fromRunnable(called::incrementAndGet)).block(DEADLINE));
        assertNull(cache.get("absent", key -> Mono.fromRunnable(called::incrementAndGet)).block(DEADLINE));
        assertEquals(1, called.get());
        assertTrue(cache.getExpire("absent").block(DEADLINE) > 0);
        var failure = new IllegalArgumentException("load failed");
        assertSame(failure, assertThrows(IllegalArgumentException.class, () -> cache.get("err", key -> {
            called.incrementAndGet();
            return Mono.error(failure);
        }).block(DEADLINE)));
        assertEquals(2, called.get());
        assertEquals(Map.of("miss", "found"), cache.multiGet(List.of("miss", "other", "absent"), keys -> {
            assertTrue(keys.containsAll(List.of("miss", "other")));
            assertEquals(2, keys.size());
            return Mono.just(Map.of("miss", "found"));
        }).block(DEADLINE));
        assertInstanceOf(CacheLookup.Negative.class, cache.lookup("other").block(DEADLINE));
        client.reactive().getBucket(PREFIX + ":load:v1:corrupt", StringCodec.INSTANCE)
                .set("{\"version\":1,\"kind\":\"VALUE\",\"value\":1}").block(DEADLINE);
        assertThrows(IllegalStateException.class, () -> cache.get("corrupt", key -> {
            called.incrementAndGet();
            return Mono.just("unexpected");
        }).block(DEADLINE));
        assertEquals(2, called.get());
        assertThrows(IllegalArgumentException.class, () -> cache.put("bad", "bad", Duration.ZERO).block(DEADLINE));
    }

    @Test
    void websiteRefreshWritesTypedGroupsAndReadsPreserveSortAndSkipMissingNews() {
        WebsiteInfoDto first = website("first", 1);
        WebsiteInfoDto second = website("second", 2);
        WebsiteInfoDto missing = website("missing", 0);
        var query = new WebsiteInfoDto();
        query.setType(PREFIX);
        query.setLogoUrl("https://example.invalid/" + PREFIX + ".png");
        DatabaseClient database = mock(DatabaseClient.class);
        WebsiteInfoServiceImpl service = new WebsiteInfoServiceImpl(database);
        var redis = client.reactive();
        ReflectionTestUtils.setField(service, "redis", redis);
        var querySpec = mock(DatabaseClient.GenericExecuteSpec.class);
        @SuppressWarnings("unchecked")
        RowsFetchSpec<WebsiteInfoDto> sites = mock(RowsFetchSpec.class);
        when(database.sql(anyString())).thenReturn(querySpec);
        when(querySpec.bind("status", StatusEnum.DOING.getValue())).thenReturn(querySpec);
        when(querySpec.map(ArgumentMatchers.<BiFunction<Row, RowMetadata, WebsiteInfoDto>>any())).thenReturn(sites);
        when(sites.all()).thenReturn(Flux.just(second, missing, first));
        var parser = mock(NewsListParser.class);
        when(parser.parseNews(first)).thenReturn(List.of(new NewsVo().setTitle("First")));
        when(parser.parseNews(second)).thenReturn(List.of(new NewsVo().setTitle("Second")));
        when(parser.parseNews(missing)).thenReturn(List.of());
        ReflectionTestUtils.setField(service, "parserMap", Map.of(WebsiteResolveTypeEnum.HTML, parser));
        for (var site : List.of(first, second, missing)) {
            site.setLogoUrl(query.getLogoUrl());
            site.setType(PREFIX);
            site.setResolveType(WebsiteResolveTypeEnum.HTML);
        }
        String group = WebsiteNewsParamHandler.WEBSITE_TYPE_PREFIX + PREFIX;
        String logo = WebsiteNewsParamHandler.WEBSITE_LOGO_PREFIX + Sm3Util.digest(query.getLogoUrl());
        byte[] image = {1, 2, 3};
        try {
            redis.getBucket(logo, ByteArrayCodec.INSTANCE).set(image, Duration.ofMinutes(1)).block(DEADLINE);
            service.load().block(DEADLINE);
            assertTrue(service.refreshNews().block(DEADLINE));
            var rows = service.listByType(query).block(DEADLINE);
            assertEquals(List.of(first.getName(), second.getName()), rows.stream().map(WebsiteInfoDto::getName).toList());
            assertEquals("First", rows.getFirst().getNewsList().getFirst().getTitle());
            assertArrayEquals(image, service.getLogoImg(query).block(DEADLINE));
            redis.getKeys().unlink(newsKey(first), newsKey(second)).block(DEADLINE);
            assertEquals(List.of(), service.listByType(query).block(DEADLINE));
        } finally {
            redis.getKeys().unlink(group, newsKey(first), newsKey(second), logo).block(DEADLINE);
        }
    }

    @Test
    void lateDisplayRefillAfterNamespaceClearExpiresAndAnOverdueLoaderDoesNotPopulateRedis() {
        CacheConfig config = configuration(false);
        config.setDefaultTtl(Duration.ofSeconds(1));
        config.setLoadDeadline(Duration.ofMillis(700));
        RedissonReactiveCache<String, String> cache = new RedissonReactiveCache<>(client, "refill", String.class, String.class, config);
        RedissonReactiveCache<String, String> peer = new RedissonReactiveCache<>(client, "refill", String.class, String.class, config);
        Sinks.One<Boolean> readStarted = Sinks.one();
        Sinks.One<String> queryResult = Sinks.one();
        CompletableFuture<String> pending = cache.get("display", key -> {
            readStarted.tryEmitValue(true);
            return queryResult.asMono();
        }).toFuture();
        assertTrue(readStarted.asMono().block(DEADLINE));
        assertEquals(0L, peer.clear().block(DEADLINE));
        assertEquals(Sinks.EmitResult.OK, queryResult.tryEmitValue("previous"));
        assertEquals("previous", Mono.fromFuture(pending).block(DEADLINE));
        assertEquals("previous", peer.get("display").block(DEADLINE));
        long remaining = peer.getExpire("display").block(DEADLINE);
        assertTrue(remaining > 0 && remaining <= config.getDefaultTtl().toMillis());
        assertEquals("latest", Mono.delay(config.getDefaultTtl())
                .then(peer.get("display", key -> Mono.just("latest"))).block(DEADLINE));
        RuntimeException failed = assertThrows(RuntimeException.class,
                () -> cache.get("deadline", key -> Mono.never()).block(DEADLINE));
        assertInstanceOf(TimeoutException.class, failed.getCause());
        assertFalse(cache.exists("deadline").block(DEADLINE));
    }

    @Test
    void oneNamespaceClearMakesExactlyTheSeededKeysColdBeforeBatchRefill() {
        var cache = strings("cold", false);
        var keys = IntStream.range(0, 128).mapToObj(index -> "key-" + index).toList();
        var seed = keys.stream().collect(Collectors.toUnmodifiableMap(Function.identity(), Function.identity()));
        var loads = new AtomicInteger();
        var requested = new AtomicInteger();
        Function<java.util.Collection<String>, Mono<Map<String, String>>> loader = missing -> {
            loads.incrementAndGet();
            requested.addAndGet(missing.size());
            return Mono.just(missing.stream().collect(Collectors.toUnmodifiableMap(Function.identity(), seed::get)));
        };
        cache.multiPut(seed).block(DEADLINE);
        assertEquals(seed, cache.multiGet(keys, loader).block(DEADLINE));
        assertEquals(0, loads.get());

        long departed = System.nanoTime();
        assertEquals(keys.size(), cache.clear().block(DEADLINE));
        assertEquals(seed, cache.multiGet(keys, loader).block(DEADLINE));
        long recoveredMillis = Duration.ofNanos(System.nanoTime() - departed).toMillis();
        assertEquals(seed, cache.multiGet(keys, loader).block(DEADLINE));
        assertEquals(1, loads.get());
        assertEquals(keys.size(), requested.get());
        System.out.printf("R3 isolated Redis clear + refill: coldKeys=%d, loaderCalls=%d, elapsedMs=%d%n",
                requested.get(), loads.get(), recoveredMillis);
    }

    @Test
    void logoutDeletesTheExistingSessionKeyOnlyAfterSubscription() {
        var controller = new AuthorizationController();
        var properties = new WebSecurityProperties();
        properties.setOnlineKey(PREFIX + ":online:");
        var tokens = mock(TokenService.class, withSettings().mockMaker(MockMakers.PROXY));
        var request = new HttpHeaders();
        when(tokens.getToken(request)).thenReturn("token");
        when(tokens.verifyToken("token")).thenReturn(true);
        var redis = client.reactive();
        var sessions = new ReactiveOnlineSessions(redis, properties, new com.arte.app.config.bean.LoginProperties());
        ReflectionTestUtils.setField(controller, "tokenService", tokens);
        ReflectionTestUtils.setField(controller, "onlineSessions", sessions);
        sessions.save("token", sessionAccount(1, 0)).block(DEADLINE);
        var session = redis.getBucket(properties.getOnlineKey() + "v2:token:"
                + cn.hutool.crypto.digest.DigestUtil.sha256Hex("token"), StringCodec.INSTANCE);
        var logout = controller.logout(request, java.util.Locale.ROOT);
        assertTrue(session.isExists().block(DEADLINE));
        assertNotNull(logout.block(DEADLINE));
        assertFalse(session.isExists().block(DEADLINE));
    }

    @Test
    void reactiveOnlineSessionsShareTheServletKeyAndSupportExpiryRenewalAndRevocation() {
        var properties = new WebSecurityProperties();
        properties.setOnlineKey(PREFIX + ":session:");
        assertEquals(Duration.ofHours(2), properties.getSessionTtl());
        properties.setSessionTtl(Duration.ofSeconds(30));
        var login = new com.arte.app.config.bean.LoginProperties();
        var sessions = new ReactiveOnlineSessions(client.reactive(), properties, login);
        var account = sessionAccount(Long.MAX_VALUE, 0).setPassword("transient-password-hash")
                .setRoles(List.of("reader"));
        var legacy = client.<UserOnlineInfo>getBucket(properties.getOnlineKey() + "current");
        legacy.set(sessionAccount(Long.MAX_VALUE, 0), Duration.ofSeconds(30));
        var current = client.<String>getBucket(properties.getOnlineKey() + "v2:token:"
                + cn.hutool.crypto.digest.DigestUtil.sha256Hex("current"), StringCodec.INSTANCE);
        var write = sessions.save("current", account);
        assertNull(sessions.find("current").block(DEADLINE));
        write.block(DEADLINE);
        var stored = sessions.find("current").block(DEADLINE);
        assertEquals(Long.MAX_VALUE, stored.getId());
        assertEquals(account.getAccountCreatedAt(), stored.getAccountCreatedAt());
        assertNull(stored.getPassword());
        assertEquals("transient-password-hash", account.getPassword());
        assertEquals(List.of("reader"), sessions.find("current").block(DEADLINE).getRoles());
        long ttl = current.remainTimeToLive();
        assertTrue(ttl > 2_000 && ttl <= 30_000);
        current.expire(Duration.ofSeconds(2));
        assertTrue(sessions.renew("current").block(DEADLINE));
        long renewedTtl = current.remainTimeToLive();
        assertTrue(renewedTtl > 2_000 && renewedTtl <= 30_000);

        sessions.save("second", account).block(DEADLINE);
        assertTrue(sessions.revoke("current").block(DEADLINE));
        assertFalse(sessions.renew("current").block(DEADLINE));
        assertNull(sessions.find("current").block(DEADLINE));
        assertNotNull(sessions.find("second").block(DEADLINE));
        assertTrue(legacy.isExists());

        login.setSingleLogin(true);
        long epoch = 9_007_199_254_740_993L;
        var newest = sessionAccount(Long.MAX_VALUE, epoch);
        String first = sessionToken(newest, "a");
        String second = sessionToken(newest, "b");
        var delayed = sessionAccount(Long.MAX_VALUE, epoch - 1);
        String old = sessionToken(delayed, "c");
        sessions.save(first, newest).then(sessions.save(second, newest)).block(DEADLINE);
        assertNull(sessions.find(first).block(DEADLINE));
        assertFalse(sessions.revoke(first).block(DEADLINE));
        assertFalse(sessions.renew(first).block(DEADLINE));
        assertThrows(IllegalStateException.class, () -> sessions.save(old, delayed).block(DEADLINE));
        assertEquals(epoch, sessions.find(second).block(DEADLINE).getSecurityEpoch());

        String concurrentA = sessionToken(newest, "concurrent-a");
        String concurrentB = sessionToken(newest, "concurrent-b");
        Mono.when(sessions.save(concurrentA, newest), sessions.save(concurrentB, newest)).block(DEADLINE);
        var surviving = Mono.zip(sessions.find(concurrentA).hasElement(), sessions.find(concurrentB).hasElement()).block(DEADLINE);
        assertNotEquals(surviving.getT1(), surviving.getT2());

        var recovery = new WebSecurityProperties();
        recovery.setOnlineKey(PREFIX + ":recovery:");
        var afterRestore = new ReactiveOnlineSessions(client.reactive(), recovery, login);
        assertNull(afterRestore.find(concurrentA).block(DEADLINE));
        assertNull(afterRestore.find(concurrentB).block(DEADLINE));
    }

    private static UserOnlineInfo sessionAccount(long id, long epoch) {
        return new UserOnlineInfo().setId(id).setUserName("alice").setSecurityEpoch(epoch)
                .setAccountCreatedAt(LocalDateTime.of(2026, 11, 19, 9, 0));
    }

    private static String sessionToken(UserOnlineInfo account, String id) {
        return cn.hutool.jwt.JWT.create().setPayload("accountId", account.getId().toString())
                .setPayload("accountCreatedAt", account.getAccountCreatedAt().toString())
                .setPayload("jti", id).setKey(new byte[32]).sign();
    }

    private static WebsiteInfoDto website(String name, int order) {
        var site = new WebsiteInfoDto();
        site.setName(PREFIX + name);
        site.setModule("news");
        site.setWebsiteOrder(order);
        return site;
    }

    private static String newsKey(WebsiteInfoDto website) {
        return WebsiteNewsParamHandler.WEBSITE_NEWS_PREFIX + website.getName() + "-" + website.getModule();
    }

    private static CacheConfig configuration(boolean cacheMissing) {
        return CacheConfig.builder().keyPrefix(PREFIX).defaultTtl(Duration.ofSeconds(30))
                .cacheMissing(cacheMissing).build();
    }

    private static RedissonReactiveCache<String, String> strings(String name, boolean cacheMissing) {
        return new RedissonReactiveCache<>(client, name, String.class, String.class, configuration(cacheMissing));
    }
}
