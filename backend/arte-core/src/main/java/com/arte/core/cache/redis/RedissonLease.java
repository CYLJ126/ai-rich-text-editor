package com.arte.core.cache.redis;

import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Redis 租约的订阅作用域，显式 owner 在正常完成、失败和迟到授锁时负责释放。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 13:24 ✾
 */
public final class RedissonLease {
    private static final Logger LOG = LoggerFactory.getLogger(RedissonLease.class);
    private static final AtomicLong OWNERS = new AtomicLong(-1);

    private RedissonLease() {
    }

    /**
     * 立即尝试获取租约。竞争失败时空完成，调用方可在自己的期限内重试。
     */
    public static <T> Mono<T> tryUse(RLock lock, Duration duration, Supplier<Mono<T>> work) {
        return Mono.usingWhen(Mono.defer(() -> acquire(lock, duration)), held -> Mono.defer(work),
                Held::release, (held, failure) -> held.release(), Held::release);
    }

    private static Mono<Held> acquire(RLock lock, Duration duration) {
        long owner = OWNERS.getAndDecrement();
        var held = new Held(lock, owner);
        var attempt = lock.tryLockAsync(0, duration.toMillis(), TimeUnit.MILLISECONDS, owner);
        return Mono.fromFuture(attempt.toCompletableFuture(), true)
                .doOnCancel(() -> attempt.whenComplete((acquired, failure) -> {
                    if (Boolean.TRUE.equals(acquired)) held.releaseAsync();
                }))
                .filter(Boolean::booleanValue)
                .map(acquired -> held);
    }

    /**
     * 一次物理释放，供多个竞争的终止信号共用。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 13:24 ✾
     */
    private static final class Held {
        private final RLock lock;
        private final long owner;
        private CompletableFuture<Void> release;

        private Held(RLock lock, long owner) {
            this.lock = lock;
            this.owner = owner;
        }

        private synchronized CompletableFuture<Void> releaseAsync() {
            if (release == null) {
                try {
                    release = lock.unlockAsync(owner).toCompletableFuture();
                } catch (RuntimeException failure) {
                    release = CompletableFuture.failedFuture(failure);
                }
                release.whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        LOG.warn("Redis lease release failed, type={}", failure.getClass().getSimpleName());
                    }
                });
            }
            return release;
        }

        private Mono<Void> release() {
            return Mono.defer(() -> Mono.fromFuture(releaseAsync(), true)).onErrorResume(failure -> Mono.empty());
        }
    }
}
