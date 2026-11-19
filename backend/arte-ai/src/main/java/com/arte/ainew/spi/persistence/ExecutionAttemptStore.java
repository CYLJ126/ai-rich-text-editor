package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionCommands;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import reactor.core.publisher.Mono;

import java.time.Duration;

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
}
