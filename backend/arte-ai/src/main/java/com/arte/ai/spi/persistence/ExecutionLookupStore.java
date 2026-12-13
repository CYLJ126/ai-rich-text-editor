package com.arte.ai.spi.persistence;

import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.execution.Attempt;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 派发和恢复按明确归属读取调用及尝试，不授予执行权限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 21:25 ✾
 */
public interface ExecutionLookupStore {
    int MAX_CANCELLATION_BATCH = 32;

    Mono<Invocation> find(ExecutionOwner owner, String invocationId);

    /** 在调用方写事务中读取并锁定归属匹配的调用。 */
    default Mono<Invocation> lockInvocation(ExecutionOwner owner, String invocationId) {
        return Mono.error(new UnsupportedOperationException("Reactive invocation locking is required"));
    }

    Mono<Attempt> findAttempt(ExecutionOwner owner, String invocationId, String attemptId);

    /** 从耐久记录读取取消事实，缺失或不属于当前归属时返回 false。 */
    Mono<Boolean> cancellationRequested(ExecutionOwner owner, String invocationId);

    /**
     * 读取单个取消事实。支持语句时限的存储以 {@link java.util.concurrent.TimeoutException}
     * 表示读取超时，超时不能确定取消事实。
     */
    default Mono<Boolean> cancellationRequested(ExecutionOwner owner, String invocationId, Duration statementTimeout) {
        return cancellationRequested(owner, invocationId);
    }

    /** 每个结果必须匹配完整归属和调用 ID，返回本次读取中已提交取消的目标。 */
    default Mono<Set<CancellationTarget>> cancelledInvocations(Set<CancellationTarget> targets) {
        return Flux.fromIterable(targets)
                .concatMap(target -> cancellationRequested(target.owner(), target.invocationId())
                        .filter(Boolean::booleanValue).map(ignored -> target))
                .collect(Collectors.toSet());
    }

    /** 支持的存储可在服务端限制这一条查询的执行时间。 */
    default Mono<Set<CancellationTarget>> cancelledInvocations(Set<CancellationTarget> targets, Duration statementTimeout) {
        return cancelledInvocations(targets);
    }

    record CancellationTarget(ExecutionOwner owner, String invocationId) {
        public CancellationTarget {
            Objects.requireNonNull(owner, "owner");
            ContractChecks.id(invocationId, "invocationId");
        }
    }
}
