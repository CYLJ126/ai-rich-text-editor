package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.spi.platform.PublicTransactionRunner;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 在同一笔翻译受理或派发事务中向文章来源门控传递已锁定的身份和空间事实。
 * 仅能按完全相同的执行上下文读取，物理事务结束时随事务协作资源清理。
 */
public final class R2dbcLockedExecutionWorkspace {
    private static final Object KEY = new Object();

    private record Locked(ExecutionContext context, WorkspaceSnapshot workspace) {
    }

    private R2dbcLockedExecutionWorkspace() {
    }

    static Mono<Void> remember(PublicTransactionRunner transactions, ExecutionContext context, WorkspaceSnapshot workspace) {
        return state(transactions).doOnNext(slot -> slot.set(new Locked(context, workspace))).then();
    }

    public static Mono<WorkspaceSnapshot> find(PublicTransactionRunner transactions, ExecutionContext context) {
        return state(transactions).flatMap(slot -> {
            var locked = slot.get();
            return locked != null && locked.context().equals(context) ? Mono.just(locked.workspace()) : Mono.empty();
        });
    }

    private static Mono<AtomicReference<Locked>> state(PublicTransactionRunner transactions) {
        return transactions.requireWritable().then(transactions.resource(KEY, AtomicReference<Locked>::new));
    }
}
