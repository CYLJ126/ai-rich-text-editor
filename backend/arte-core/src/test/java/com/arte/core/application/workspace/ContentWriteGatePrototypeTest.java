package com.arte.core.application.workspace;

import com.arte.core.pojo.platform.Scope;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/**
 * AC0 竞争原型：同一组范围门控的 S／X 顺序模型，不注册为生产 WorkspaceWriteGuard。
 * 这里的锁和 CAS 只证明协议，不证明 InnoDB 锁粒度、跨实例正确性或吞吐。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
class ContentWriteGatePrototypeTest {

    private static final Scope SPACE = new Scope("tenant-a", "space-a");
    private static final Target ONE = new Target(SPACE, "one");
    private static final Target TWO = new Target(SPACE, "two");
    private static final String AUTHOR = "author";
    private static final Runnable NOOP = () -> {
    };

    @Test
    void differentDocumentsInSameTenantCanHoldCurrentAuthorityConcurrently() throws Exception {
        var gate = new Prototype();
        var ready = new CountDownLatch(2);
        var commit = new CountDownLatch(1);
        Runnable afterCheck = () -> {
            ready.countDown();
            await(commit);
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> gate.save(AUTHOR, ONE, 0, afterCheck));
            var second = pool.submit(() -> gate.save(AUTHOR, TWO, 0, afterCheck));
            try {
                // 改回排他父锁或排他主体／成员锁时，两个写入不能同时到达提交点。
                await(ready);
            } finally {
                commit.countDown();
            }
            assertEquals(Result.APPLIED, first.get(5, SECONDS));
            assertEquals(Result.APPLIED, second.get(5, SECONDS));
        }
    }

    @Test
    void revokeAfterSaveChecksCommitsAfterSaveAndBlocksFurtherWrites() throws Exception {
        var gate = new Prototype();
        var checked = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);
        var revokeStarted = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var write = pool.submit(() -> gate.save(AUTHOR, ONE, 0, () -> {
                checked.countDown();
                await(allowCommit);
            }));
            try {
                await(checked);
                var revoke = pool.submit(() -> {
                    revokeStarted.countDown();
                    return gate.revoke(AUTHOR, ONE, NOOP);
                });
                await(revokeStarted);
                assertFalse(revoke.isDone());
                allowCommit.countDown();
                assertEquals(Result.APPLIED, write.get(5, SECONDS));
                assertEquals(1L, revoke.get(5, SECONDS)); // 治理取到 X 时可观察已提交版本
                assertEquals(Result.DENIED, gate.save(AUTHOR, ONE, 1, NOOP));
                assertEquals(Result.APPLIED, gate.save(AUTHOR, TWO, 0, NOOP));
            } finally {
                allowCommit.countDown();
            }
        }
    }

    @Test
    void revokeFirstRejectsPreparedSaveAndStaleVersionCannotOverwriteWinner() throws Exception {
        var gate = new Prototype();
        var revoking = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var revoke = pool.submit(() -> gate.revoke(AUTHOR, ONE, () -> {
                revoking.countDown();
                await(release);
            }));
            try {
                await(revoking);
                // 请求在撤权提交前准备好；实际写必须在门控内重新读取当前 ACL。
                var save = pool.submit(() -> gate.save(AUTHOR, ONE, 0, NOOP));
                release.countDown();
                assertEquals(0L, revoke.get(5, SECONDS));
                assertEquals(Result.DENIED, save.get(5, SECONDS));
                var first = pool.submit(() -> gate.save(AUTHOR, TWO, 0, NOOP));
                var second = pool.submit(() -> gate.save(AUTHOR, TWO, 0, NOOP));
                assertEquals(1, List.of(first.get(5, SECONDS), second.get(5, SECONDS))
                        .stream().filter(Result.APPLIED::equals).count());
                assertEquals(Result.CONFLICT, gate.save(AUTHOR, TWO, 0, NOOP));
            } finally {
                release.countDown();
            }
        }
    }

    private record Target(Scope scope, String articleId) {
    }

    private record Grant(String subject, Target target) {
    }

    private record Key(String kind, Object identity) {
    }

    private enum Result {APPLIED, CONFLICT, DENIED}

    private static final class Prototype {
        private final Map<Key, ReentrantReadWriteLock> locks = new ConcurrentHashMap<>();
        private final Map<Grant, Boolean> permissions = new ConcurrentHashMap<>(
                Map.of(new Grant(AUTHOR, ONE), true, new Grant(AUTHOR, TWO), true));
        private final Map<Target, Long> versions = new ConcurrentHashMap<>();

        Result save(String subject, Target target, long expected, Runnable beforeCommit) {
            Scope scope = target.scope();
            var held = new ArrayList<Lock>();
            try {
                acquire(held, "identity", subject, false);
                acquire(held, "tenant", scope.tenantId(), false);
                acquire(held, "workspace", scope, false);
                acquire(held, "tenant-member", List.of(scope.tenantId(), subject), false);
                acquire(held, "workspace-member", List.of(scope, subject), false);
                acquire(held, "tenant-policy", scope.tenantId(), false);
                acquire(held, "workspace-policy", scope, false);
                acquire(held, "acl", target, false);
                acquire(held, "article", target, true);
                if (!permissions.getOrDefault(new Grant(subject, target), false)) return Result.DENIED;
                if (versions.getOrDefault(target, 0L) != expected) return Result.CONFLICT;
                beforeCommit.run();
                versions.put(target, expected + 1);
                return Result.APPLIED;
            } finally {
                held.reversed().forEach(Lock::unlock);
            }
        }

        long revoke(String subject, Target target, Runnable beforeCommit) {
            var held = new ArrayList<Lock>();
            try {
                acquire(held, "identity", "governor", false);
                acquire(held, "tenant", target.scope().tenantId(), true);
                acquire(held, "workspace", target.scope(), true);
                acquire(held, "acl", target, true);
                beforeCommit.run();
                permissions.remove(new Grant(subject, target));
                return versions.getOrDefault(target, 0L);
            } finally {
                held.reversed().forEach(Lock::unlock);
            }
        }

        private void acquire(List<Lock> held, String kind, Object id, boolean exclusive) {
            var row = locks.computeIfAbsent(new Key(kind, id), ignored -> new ReentrantReadWriteLock(true));
            if (exclusive && row.getReadHoldCount() != 0) throw new IllegalStateException("no S → X upgrade");
            Lock lock = exclusive ? row.writeLock() : row.readLock();
            lock.lock();
            held.add(lock);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, SECONDS), "timed out at prototype transaction boundary");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }
}
