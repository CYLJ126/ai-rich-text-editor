package com.arte.ai.application.tool.chat;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationResult;
import com.arte.ai.pojo.tool.*;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionResultStore;
import com.arte.ai.spi.persistence.ToolChatRunStore;
import com.arte.core.enums.ResultCodeEnum;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 聊天 Run 只读入口：每次复核当前 READ、会话权限、归档及类型化候选归属，不读取工具参数或固定授权。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 18:20 ✾
 */
public final class ToolChatQueryService {

    private final ToolChatRunStore runs;
    private final ConversationService conversations;
    private final AdmissionAuthorization authorization;
    private final ExecutionLookupStore executions;
    private final ExecutionResultStore results;

    public ToolChatQueryService(ToolChatRunStore runs, ConversationService conversations, AdmissionAuthorization authorization,
                                ExecutionLookupStore executions, ExecutionResultStore results) {
        this.runs = runs;
        this.conversations = conversations;
        this.authorization = authorization;
        this.executions = executions;
        this.results = results;
    }

    private record Current(ToolChatRun run, ToolChatLink link) {
    }

    private Mono<Current> current(String id, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.READ).flatMap(trusted -> {
            var owner = ExecutionOwners.from(trusted);
            return runs.find(owner, id).switchIfEmpty(missing()).flatMap(run -> runs.link(owner, id).switchIfEmpty(missing())
                    .flatMap(link -> conversations.find(link.conversationId(), trusted).then(conversations.turn(link.conversationId(), link.turnId(), trusted)).flatMap(turn -> {
                        if (!turn.candidates().contains(AnswerCandidate.run(id))) return missing();
                        return Mono.just(new Current(run, link));
                    })));
        });
    }

    private static <T> Mono<T> missing() {
        return Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND));
    }

    public Mono<ToolChatRun> status(String id, ExecutionContext context) {
        return current(id, context).map(Current::run);
    }

    /**
     * 重新生成的准备信息；仅返回原问题及选择引用，不返回配置、参数或旧授权。
     */
    public record Actions(String runId, String text, java.time.Instant answeredAt,
                          List<String> readOnlyBindingIds, List<String> writeBindingIds) {
    }

    public Mono<Actions> actions(String id, ExecutionContext context) {
        return current(id, context).flatMap(c -> {
            if (c.run().state() != ToolChatRun.State.SUCCEEDED)
                return Mono.error(new AdmissionException(ResultCodeEnum.AI_REGENERATION_NOT_SUPPORTED));
            return runs.snapshot(ExecutionOwners.from(context), id).switchIfEmpty(missing()).map(fixed -> {
                var entries = fixed.tools().entries();
                return new Actions(id, ((com.arte.ai.pojo.generation.ChatMessage.Text) fixed.initialContext().messages().getLast().content().getFirst()).text(),
                        c.run().updatedAt(), entries.stream().filter(e -> e.binding().tool().tool().risk().sideEffect() == com.arte.ai.pojo.control.CapabilityDescriptor.SideEffect.READ_ONLY)
                        .map(e -> e.binding().definition().id()).toList(),
                        entries.stream().filter(e -> e.binding().tool().tool().risk().sideEffect() != com.arte.ai.pojo.control.CapabilityDescriptor.SideEffect.READ_ONLY)
                                .map(e -> e.binding().definition().id()).toList());
            });
        }).flatMap(value -> current(id, context).thenReturn(value));
    }

    public record ThinkingStep(String invocationId, int roundIndex) {
    }

    public record Status(ToolChatRun run, boolean cancellationRequested, List<ThinkingStep> thinkingSteps) {
    }

    /**
     * 根版本未推进前也能显示耐久停止请求，页面刷新不丢失“正在停止”。
     */
    public Mono<Status> statusView(String id, ExecutionContext context) {
        return current(id, context).flatMap(c -> runs.cancellationRequested(c.run().owner(), id)
                .zipWith(thinkingSteps(c.run()), (cancelled, steps) -> new Status(c.run(), cancelled, steps)));
    }

    private Mono<List<ThinkingStep>> thinkingSteps(ToolChatRun run) {
        if (run.modelSteps() == 0) return Mono.just(List.of());
        return runs.snapshot(run.owner(), run.runId()).filter(snapshot -> snapshot.generation().thinkingEffort() != null)
                .flatMap(snapshot -> {
                    var models = java.util.stream.IntStream.range(0, run.modelSteps())
                            .mapToObj(round -> new ThinkingStep(ToolChatStep.modelChildId(run.runId(), round), round)).toList();
                    // 计划提交与子受理之间返回等待状态，避免前端把未受理的子 ID 当作撤权。
                    return executions.find(run.owner(), models.getLast().invocationId()).hasElement()
                            .map(accepted -> accepted ? models : models.subList(0, models.size() - 1));
                }).defaultIfEmpty(List.of());
    }

    public Mono<List<ToolChatRunEvent>> events(String id, long after, int limit, ExecutionContext context) {
        return current(id, context).flatMap(c -> {
            if (after > c.run().version() + 1)
                return Mono.error(new IllegalArgumentException("Run cursor exceeds committed sequence"));
            return runs.events(ExecutionOwners.from(context), id, after, limit)
                    .flatMap(page -> current(id, context).thenReturn(page));
        });
    }

    /**
     * 按币种返回 L／C／H 与异常阻断，不暴露子账户引用；旧 Run 返回空列表。
     */
    public Mono<List<ToolChatBudget>> budgets(String id, ExecutionContext context) {
        return current(id, context).flatMap(c -> runs.budgets(ExecutionOwners.from(context), id))
                .flatMap(values -> current(id, context).thenReturn(values));
    }

    public record Answer(String runId, String finalInvocationId, InvocationResult.Generation result,
                         String storedResultId) {
    }

    public Mono<Answer> result(String id, ExecutionContext context) {
        return current(id, context).flatMap(c -> {
            if (c.run().state() != ToolChatRun.State.SUCCEEDED || c.run().result() == null || c.link().finalInvocationId() == null)
                return Mono.error(new AdmissionException(ResultCodeEnum.AI_RESULT_NOT_AVAILABLE));
            var owner = ExecutionOwners.from(context);
            return executions.find(owner, c.link().finalInvocationId()).switchIfEmpty(missing()).flatMap(child -> {
                if (child.state() != Invocation.State.SUCCEEDED || !id.equals(child.request().context().parentExecutionId())
                        || !c.run().result().equals(child.result()))
                    return Mono.error(new IllegalStateException("Run final answer identity mismatch"));
                return runs.snapshot(owner, id).switchIfEmpty(missing()).flatMap(snapshot -> {
                            var initial = snapshot.initialContext();
                            if (initial.lineage() == null) return Mono.empty();
                            return com.arte.ai.application.context.ChatLineageAccess.run(id, initial.lineage(), initial.sources(),
                                            context, runs, executions, results, authorization)
                                    .flatMap(evidence -> authorization.resourceContexts().authorize(evidence.sources(),
                                                    com.arte.ai.spi.adapter.ResourceContextAdapter.Purpose.REPLAY, context)
                                            .then(com.arte.ai.application.context.ChatLineageAccess.requireTools(evidence.lineage(),
                                                    context, executions, authorization)));
                        }).then(results.find(owner, c.link().finalInvocationId(), c.run().result()))
                        .switchIfEmpty(Mono.error(new IllegalStateException("Committed Run answer is missing")))
                        .flatMap(value -> value instanceof InvocationResult.Generation g
                                ? Mono.just(new Answer(id, c.link().finalInvocationId(), g, c.run().result().resultId()))
                                : Mono.error(new IllegalStateException("Run final answer type mismatch")));
            });
        }).flatMap(answer -> current(id, context).thenReturn(answer));
    }
}
