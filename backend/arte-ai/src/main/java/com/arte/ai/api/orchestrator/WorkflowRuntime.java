package com.arte.ai.api.orchestrator;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.pojo.automation.Automation;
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

    Mono<List<Automation.Run>> recentChapterReviews(String resourceType, String resourceId, ExecutionContext context);

    Mono<Automation.Run> refresh(String id, ExecutionContext context);

    Mono<Automation.Run> stop(Automation.Advance command, ExecutionContext context);

    Mono<Automation.Output> output(String id, int step, ExecutionContext context);

    Mono<Automation.ReviewFees> reviewFees(String id, ExecutionContext context);
}
