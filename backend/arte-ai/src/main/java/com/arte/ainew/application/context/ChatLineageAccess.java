package com.arte.ainew.application.context;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.pojo.context.ChatLineage;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationResult;
import com.arte.ainew.pojo.tool.ToolChatStep;
import com.arte.ainew.spi.persistence.ExecutionResultStore;
import com.arte.ainew.spi.persistence.ExecutionLookupStore;
import com.arte.ainew.spi.persistence.ToolChatRunStore;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Current tool outcome read permission applies to every use of an inherited output.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 20:12 ✾
 */
public final class ChatLineageAccess {

    private ChatLineageAccess() {
    }

    public record RunEvidence(ChatLineage lineage, List<SourceRef> sources) {
    }

    public static Mono<RunEvidence> run(String id, ChatLineage prior, List<SourceRef> initialSources,
                                        ExecutionContext current, ToolChatRunStore runs, ExecutionLookupStore executions,
                                        ExecutionResultStore results, AdmissionAuthorization authorization) {
        ExecutionOwner owner = ExecutionOwners.from(current);
        return runs.steps(owner, id).flatMapMany(Flux::fromIterable).filter(step -> step.input() instanceof ToolChatStep.Tool)
                .concatMap(step -> executions.find(owner, step.childExecutionId())
                        .filter(child -> child.request().kind() == CapabilityDescriptor.Kind.TOOL
                                && id.equals(child.request().context().parentExecutionId()) && child.state() == Invocation.State.SUCCEEDED
                                && child.result() != null && !child.result().partial())
                        .flatMap(child -> authorization.readInvocation(child, current)
                                .then(results.find(owner, step.childExecutionId(), child.result())).ofType(InvocationResult.Tool.class)
                                .map(result -> Optional.of(new FixedTool(new ChatLineage.ToolOutcome(id, step.childExecutionId(), child.result()),
                                        result.value().sources(), !result.value().artifacts().isEmpty()))))
                        .defaultIfEmpty(Optional.empty())).collectList().map(entries -> {
                    var own = entries.stream().flatMap(Optional::stream).toList();
                    var inherited = prior == null ? List.<ChatLineage.ToolOutcome>of() : prior.tools();
                    var tools = Stream.concat(inherited.stream(), own.stream().map(FixedTool::reference)).distinct().limit(257).toList();
                    var sources = Stream.concat(initialSources.stream(), own.stream().flatMap(value -> value.sources().stream())).distinct().toList();
                    boolean unknown = prior == null || prior.unknown() || tools.size() > 256 || entries.stream().anyMatch(Optional::isEmpty)
                            || own.stream().anyMatch(FixedTool::unresolvedArtifacts);
                    return new RunEvidence(new ChatLineage(prior == null ? List.of() : prior.candidates(),
                            prior == null ? 0 : prior.excluded(), unknown, tools.stream().limit(256).toList(),
                            prior != null && prior.truncated(), null, true), sources);
                });
    }

    private record FixedTool(ChatLineage.ToolOutcome reference, List<SourceRef> sources, boolean unresolvedArtifacts) {
    }

    public static Mono<Void> requireTools(ChatLineage lineage, ExecutionContext context, ExecutionLookupStore executions,
                                          AdmissionAuthorization authorization) {
        if (lineage == null) return Mono.empty();
        return Flux.fromIterable(lineage.tools()).concatMap(tool -> executions.find(ExecutionOwners.from(context), tool.invocationId())
                .filter(child -> child.request().kind() == CapabilityDescriptor.Kind.TOOL
                        && tool.runId().equals(child.request().context().parentExecutionId())
                        && child.state() == Invocation.State.SUCCEEDED && tool.result().equals(child.result()))
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_RESULT_NOT_AVAILABLE)))
                .flatMap(child -> authorization.readInvocation(child, context))).then();
    }
}
