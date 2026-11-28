package com.arte.ai.spi.persistence;

import com.arte.ai.pojo.execution.ExecutionCommands;
import com.arte.ai.pojo.execution.ExecutionPayload;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.StoreOutcome;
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
