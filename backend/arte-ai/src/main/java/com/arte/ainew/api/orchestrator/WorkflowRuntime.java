package com.arte.ainew.api.orchestrator;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.pojo.automation.Automation;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 固定流程与试用任务的耐久推进。读取和核对不派发后续步骤。
 */
public interface WorkflowRuntime {
    Mono<Automation.Run> start(Automation.Start intent, ExecutionContext context);

    Mono<Automation.Run> redraft(Automation.Redraft intent, ExecutionContext context);

    Mono<Automation.Run> advance(Automation.Advance command, ExecutionContext context);

    Mono<Automation.Run> get(String id, ExecutionContext context);

    Mono<List<Automation.Run>> recent(String resourceType, String resourceId, ExecutionContext context);

    Mono<Automation.Run> refresh(String id, ExecutionContext context);

    Mono<Automation.Run> stop(Automation.Advance command, ExecutionContext context);

    Mono<Automation.Output> output(String id, int step, ExecutionContext context);
}
