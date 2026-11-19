package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionCommands;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * 为独立执行创建和续租带 fencing 的尝试，管理租约不表示已经对外发送。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 21:30 ✾
 */
public interface ExecutionAttemptStore {
    Mono<StoreOutcome<Attempt>> createAttempt(ExecutionCommands.CreateAttempt command);

    Mono<StoreOutcome<Attempt>> renewLease(ExecutionCommands.Guard guard, Duration lease);

    Mono<StoreOutcome<Invocation>> queue(ExecutionCommands.Version invocation);

    Mono<StoreOutcome<Invocation>> queueRetry(ExecutionCommands.FailAttempt command, Duration backoff);

    Mono<StoreOutcome<Invocation>> queueExpiredRetry(ExecutionCommands.Version invocation, Duration backoff);

    Mono<Instant> retryNotBefore(ExecutionOwner owner, String invocationId, String attemptId);

    /**
     * 执行尝试存储提供的响应式派发门控，授权与标记共享同一物理事务。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 22:15 ✾
     */
    interface ReactiveDispatch {
        Mono<StoreOutcome<Attempt>> markGenerationDispatch(ExecutionCommands.Dispatch command, Supplier<Mono<Void>> authorization);
    }
}
