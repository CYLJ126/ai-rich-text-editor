package com.arte.ainew.api.orchestrator;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.pojo.automation.Automation;
import reactor.core.publisher.Mono;

/**
 * 有界目标任务，采用统一的检查点与调用核对机制。
 */
public interface AgentRuntime {
    Mono<Automation.Run> start(Automation.Start intent, ExecutionContext context);
}
