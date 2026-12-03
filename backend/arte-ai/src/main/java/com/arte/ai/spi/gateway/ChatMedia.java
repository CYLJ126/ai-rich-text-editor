package com.arte.ai.spi.gateway;

import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.context.ExecutionRuntimeContext;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.entry.ChatCommands.Intent;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.OutboxMessage;
import reactor.core.publisher.Mono;

/**
 * 聊天生图的受信受理和派发端口，复用现有聊天命令与执行记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:25 ✾
 */
public interface ChatMedia {
    boolean supports(ResolvedBinding binding, ConnectionDefinition connection);

    Mono<AcceptedExecution> accept(Intent intent, String turnId, ExecutionContext context,
                                   String provider, ExecutionOptions.SpendLimit spend, Invocation original);

    Mono<Invocation> original(Intent intent, ExecutionContext context);

    Mono<Void> dispatch(OutboxMessage message, ExecutionRuntimeContext runtime);
}
