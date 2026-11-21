package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

/**
 * 派发和恢复按明确归属读取调用及尝试，不授予执行权限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 21:25 ✾
 */
public interface ExecutionLookupStore {
    Mono<Invocation> find(ExecutionOwner owner, String invocationId);

    /** 在调用方写事务中读取并锁定归属匹配的调用。 */
    default Mono<Invocation> lockInvocation(ExecutionOwner owner, String invocationId) {
        return Mono.error(new UnsupportedOperationException("Reactive invocation locking is required"));
    }

    Mono<Attempt> findAttempt(ExecutionOwner owner, String invocationId, String attemptId);

    /** 从耐久记录读取取消事实，缺失或不属于当前归属时返回 false。 */
    Mono<Boolean> cancellationRequested(ExecutionOwner owner, String invocationId);
}
