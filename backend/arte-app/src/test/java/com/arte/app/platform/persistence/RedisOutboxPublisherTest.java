package com.arte.app.platform.persistence;

import com.arte.app.api.platform.OutboxDeliveryService;
import com.arte.core.cache.CacheManager;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.misc.CompletableFutureWrapper;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.mockito.MockMakers.PROXY;

/**
 * 验证 Outbox 订阅取消后由原 owner 释放迟到授予的 Redis 锁。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:31 ✾
 */
class RedisOutboxPublisherTest {

    @Test
    void cancellationReleasesALateAcquisitionWithoutClaimingEvents() {
        var redis = mock(RedissonClient.class, withSettings().mockMaker(PROXY));
        var lock = mock(RLock.class, withSettings().mockMaker(PROXY));
        var outbox = mock(OutboxDeliveryService.class, withSettings().mockMaker(PROXY));
        var transactions = mock(JdbcTransactionRunner.class, withSettings().mockMaker(PROXY));
        var executor = new PlatformPersistenceExecutor(Schedulers.immediate(), transactions);
        var acquisition = new CompletableFuture<Boolean>();
        var owner = new AtomicLong();
        when(redis.getLock(anyString())).thenReturn(lock);
        when(lock.tryLockAsync(eq(0L), anyLong(), eq(TimeUnit.MILLISECONDS), anyLong()))
                .thenAnswer(call -> {
                    owner.set(call.getArgument(3));
                    return new CompletableFutureWrapper<>(acquisition);
                });
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(
                CompletableFuture.completedFuture(null)));
        var config = new PlatformPersistenceProperties(true, 0, 0, 0, 0, 0,
                null, null, null, null, null, true);
        try (var publisher = new RedisOutboxPublisher(redis, outbox, executor, new PlatformJson(), config,
                mock(CacheManager.class, withSettings().mockMaker(PROXY)))) {
            var waiting = publisher.drainOnce().subscribe();
            waiting.dispose();
            acquisition.complete(true);
            verify(lock).unlockAsync(owner.get());
            verifyNoInteractions(outbox, transactions);
        }
    }
}
