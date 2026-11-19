package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.ExecutionCommands;
import com.arte.ainew.pojo.execution.ExecutionPayload;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import reactor.core.publisher.Mono;

/**
 * 原子提交普通执行终态、结果引用、耐久事件、Outbox 和会话占用变化。
 * 远端核对与预算结算沿用独立的证据及幂等键。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:23 ✾
 */
public interface ExecutionCompletionStore {
    Mono<StoreOutcome<Invocation>> stopQueued(ExecutionCommands.Version version, ExecutionPayload.Terminal terminal);

    Mono<StoreOutcome<Invocation>> commitCompletion(ExecutionCommands.Complete command);

    Mono<StoreOutcome<Invocation>> commitCompletion(ExecutionCommands.CompleteBeforeAttempt command);
}
