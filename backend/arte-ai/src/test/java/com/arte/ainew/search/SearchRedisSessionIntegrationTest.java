package com.arte.ainew.search;

import com.arte.ainew.common.search.SearchFailure;
import com.arte.ainew.config.NewAiSearchProperties;
import com.arte.ainew.infrastructure.search.RedisConversationSearchSessions;
import com.arte.ainew.pojo.search.SearchSession;
import com.arte.ainew.spi.search.ConversationSearchIndex.Pit;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.redisson.misc.CompletableFutureWrapper;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.arte.ainew.search.SearchSyncFixture.OWNER;
import static org.junit.jupiter.api.Assertions.*;

public class SearchRedisSessionIntegrationTest {
    RedissonClient redis;
    RedisConversationSearchSessions sessions;
    String namespace;
    NewAiSearchProperties properties;
    static final Duration WAIT = Duration.ofSeconds(2);

    @BeforeEach
    public void setup() {
        String url = System.getenv("ARTE_SEARCH_IT_REDIS_URL");
        Assumptions.assumeTrue(url != null);
        var config = new Config();
        config.setThreads(2).setNettyThreads(2);
        var server = config.useSingleServer().setAddress(url);
        String password = System.getenv("ARTE_SEARCH_IT_REDIS_PASSWORD");
        if (password != null && !password.isEmpty()) server.setPassword(password);
        redis = Redisson.create(config);
        namespace = "arte:search:s3:" + UUID.randomUUID().toString().replace("-", "");
        properties = new NewAiSearchProperties(true, true, false, false, false, null, new NewAiSearchProperties.Session(namespace, Duration.ofSeconds(2), Duration.ofSeconds(6), 3, WAIT), null);
        sessions = new RedisConversationSearchSessions(redis, properties);
    }

    @Test
    void cancellationReleasesALeaseWhenTheRedisReplyArrivesLate() throws Exception {
        var session = complete(OWNER, reserve(OWNER));
        var delayedReply = new CompletableFuture<String>();
        var acquired = new CompletableFuture<String>();
        var released = new CompletableFuture<String>();
        var script = (RScript) Proxy.newProxyInstance(RScript.class.getClassLoader(), new Class<?>[]{RScript.class},
                (proxy, method, args) -> {
                    assertEquals("evalAsync", method.getName());
                    var mode = (RScript.Mode) args[0];
                    var lua = (String) args[1];
                    var type = (RScript.ReturnType) args[2];
                    var keys = (java.util.List<Object>) args[3];
                    var values = (Object[]) args[4];
                    var result = redis.getScript(StringCodec.INSTANCE).<String>evalAsync(mode, lua, type, keys, values);
                    if ("ACQUIRE".equals(values[0])) {
                        result.whenComplete((reply, failure) -> {
                            if (failure == null) acquired.complete(reply);
                            else acquired.completeExceptionally(failure);
                        });
                        return new CompletableFutureWrapper<>(delayedReply);
                    }
                    result.whenComplete((reply, failure) -> {
                        if (failure == null) released.complete(reply);
                        else released.completeExceptionally(failure);
                    });
                    return result;
                });
        var client = (RedissonClient) Proxy.newProxyInstance(RedissonClient.class.getClassLoader(),
                new Class<?>[]{RedissonClient.class}, (proxy, method, args) -> {
                    assertEquals("getScript", method.getName());
                    return script;
                });

        var waiting = new RedisConversationSearchSessions(client, properties)
                .acquire(OWNER, session.id(), session.queryHash(), session.size(), WAIT).toFuture();
        String response = acquired.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        assertTrue(waiting.cancel(false));
        delayedReply.complete(response);
        assertFalse(released.get(WAIT.toMillis(), TimeUnit.MILLISECONDS).startsWith("!"));
        assertNotNull(sessions.acquire(OWNER, session.id(), session.queryHash(), session.size(), WAIT).block(WAIT));
    }

    @AfterEach
    public void cleanup() {
        if (redis != null) {
            try {
                redis.getKeys().deleteByPattern(namespace + "*");
                assertEquals(0, redis.getKeys().getKeysStreamByPattern(namespace + "*").count());
            } finally {
                redis.shutdown();
            }
        }
    }

    SearchSession reserve(ExecutionOwner owner) {
        return sessions.reserve(owner, UUID.randomUUID().toString(), "a".repeat(64), 2, "v1", WAIT).block(WAIT);
    }

    SearchSession complete(ExecutionOwner owner, SearchSession s) {
        s = sessions.pit(owner, s, new Pit("proof-pit", "proof-generation"), s.hardExpiresAt(), WAIT).block(WAIT);
        return sessions.complete(owner, s, WAIT).block(WAIT);
    }

    @Test
    public void quotaIsAtomicAcrossWorkspacesAndDoesNotEvictExistingSessions() throws Exception {
        var pool = Executors.newFixedThreadPool(8);
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<SearchSession>>();
        try {
            for (int n = 0; n < 8; n++) {
                int slot = n;
                results.add(pool.submit(() -> {
                    start.await();
                    try {
                        return reserve(new ExecutionOwner(OWNER.tenantId(), "space-" + slot, OWNER.subjectId()));
                    } catch (SearchFailure error) {
                        assertEquals(SearchFailure.Code.SEARCH_LIMIT_REACHED, error.code());
                        return null;
                    }
                }));
            }
            start.countDown();
            int accepted = 0;
            for (var future : results) if (future.get(5, TimeUnit.SECONDS) != null) accepted++;
            assertEquals(3, accepted);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void mutexLatestPitFailureReleaseAndCloseCannotBeResurrected() {
        var s = complete(OWNER, reserve(OWNER));
        var lease = sessions.acquire(OWNER, s.id(), s.queryHash(), 2, WAIT).block(WAIT);
        var busy = assertThrows(SearchFailure.class, () -> sessions.acquire(OWNER, s.id(), s.queryHash(), 2, WAIT).block(WAIT));
        assertEquals(SearchFailure.Code.SEARCH_BUSY, busy.code());
        var updated = sessions.pit(OWNER, lease, new Pit("updated-pit", s.generation()), s.hardExpiresAt(), WAIT).block(WAIT);
        long activity = updated.lastSuccessAt();
        sessions.release(OWNER, updated, WAIT).block(WAIT);
        var next = sessions.acquire(OWNER, s.id(), s.queryHash(), 2, WAIT).block(WAIT);
        assertEquals("updated-pit", next.pitId());
        assertEquals(activity, next.lastSuccessAt());
        assertNotNull(sessions.close(OWNER, s.id(), WAIT).block(WAIT));
        assertNull(sessions.close(OWNER, s.id(), WAIT).block(WAIT));
        assertEquals(SearchFailure.Code.SEARCH_EXPIRED, assertThrows(SearchFailure.class, () -> sessions.complete(OWNER, next, WAIT).block(WAIT)).code());
        assertEquals(SearchFailure.Code.SEARCH_EXPIRED, assertThrows(SearchFailure.class, () -> sessions.reserve(OWNER, s.id(), s.queryHash(), 2, "v1", WAIT).block(WAIT)).code());
    }

    @Test
    public void cancelledUnknownReservationDoesNotOccupyQuotaWhenItsCreateArrivesLate() {
        String cancelled = UUID.randomUUID().toString();
        sessions.cancelReservation(OWNER, cancelled, WAIT).block(WAIT);
        assertEquals(SearchFailure.Code.SEARCH_EXPIRED, assertThrows(SearchFailure.class, () -> sessions.reserve(OWNER, cancelled, "a".repeat(64), 2, "v1", WAIT).block(WAIT)).code());
        reserve(OWNER);
        reserve(OWNER);
        reserve(OWNER);
        assertEquals(SearchFailure.Code.SEARCH_LIMIT_REACHED, assertThrows(SearchFailure.class, () -> reserve(OWNER)).code());
    }

    @Test
    public void logicalIdleAndHardExpiryUseRedisTimeAndNeverOutliveConfirmedPit() throws Exception {
        var s = complete(OWNER, reserve(OWNER));
        assertTrue(s.idleExpiresAt() <= s.pitExpiresAt());
        Thread.sleep(1100);
        var renewed = sessions.acquire(OWNER, s.id(), s.queryHash(), 2, WAIT).block(WAIT);
        renewed = sessions.pit(OWNER, renewed, new Pit("renewed", s.generation()), s.hardExpiresAt(), WAIT).block(WAIT);
        renewed = sessions.complete(OWNER, renewed, WAIT).block(WAIT);
        assertTrue(renewed.idleExpiresAt() > s.idleExpiresAt());
        assertTrue(renewed.idleExpiresAt() <= renewed.pitExpiresAt());
        Thread.sleep(2100);
        assertEquals(SearchFailure.Code.SEARCH_EXPIRED, assertThrows(SearchFailure.class, () -> sessions.acquire(OWNER, s.id(), s.queryHash(), 2, WAIT).block(WAIT)).code());
        assertNotNull(reserve(OWNER));
    }

    @Test
    public void redisContainsControlMetadataAndStableHistoryKeyWithoutBodyOrBookmarks() {
        var s = complete(OWNER, reserve(OWNER));
        String one = sessions.historySigningKey(WAIT).block(WAIT), two = sessions.historySigningKey(WAIT).block(WAIT);
        assertEquals(one, two);
        var stateKey = redis.getKeys().getKeysStreamByPattern(namespace + ":*").filter(k -> k.endsWith(s.id())).findFirst().orElseThrow();
        String json = redis.<String>getBucket(stateKey, StringCodec.INSTANCE).get();
        assertFalse(json.contains("body"));
        assertFalse(json.contains("snippet"));
        assertFalse(json.contains("records"));
        assertFalse(json.contains("marker"));
        assertTrue(redis.getBucket(stateKey).remainTimeToLive() <= 2000);
        var other = new ExecutionOwner(OWNER.tenantId(), "other-space", OWNER.subjectId());
        assertNull(sessions.close(other, s.id(), WAIT).block(WAIT));
        assertNotNull(sessions.acquire(OWNER, s.id(), s.queryHash(), 2, WAIT).block(WAIT));
    }
}
