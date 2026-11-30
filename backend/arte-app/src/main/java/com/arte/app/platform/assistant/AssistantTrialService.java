package com.arte.app.platform.assistant;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.assistant.AssistantDefinitions;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.context.TextContextService;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.assistant.Assistants.Draft;
import com.arte.ai.pojo.assistant.Assistants.Trial;
import com.arte.ai.pojo.context.AssistantSource;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.InvocationRequest;
import com.arte.ai.pojo.execution.InvocationSubmission;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.assistant.AssistantContextAccess.Prompt;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 助手测试验证服务类
 * <p>
 * 在允许普通文本调用之前，先进行一次私有测试。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/7 00:45 ✾
 */
public final class AssistantTrialService {

    public record Request(String assistantId, long draftRevision, String text, DefinitionRef capability,
                          DefinitionRef binding, long maxInputTokens, GenerationOptions options, Duration timeout) {

        public Request {
            ContractChecks.id(assistantId, "assistantId");
            ContractChecks.require(draftRevision > 0, "Draft revision must be positive");
            ContractChecks.text(text, "text", ContractChecks.MAX_TEXT_CHARS);
        }
    }

    public record AcceptedTrial(String trialId, long draftRevision, AcceptedExecution execution) {
    }

    public record ExecutionAssistant(String assistantId, String displayName, DefinitionRef chatProfile,
                                     String trialId, Long draftRevision) {
    }

    record Frozen(Trial trial, ContextSnapshot snapshot, AcceptedExecution receipt) {
    }

    record Preparation(Draft draft, Frozen existing) {
    }

    interface Store {
        Mono<ContextSnapshot> invocationSnapshot(ExecutionOwner owner, String invocationId);
        Mono<Preparation> prepare(ExecutionContext context, String assistantId, long revision, String key, String digest);
        Mono<Frozen> freeze(ExecutionContext context, Draft draft, ContextSnapshot snapshot, String key, String digest);
    }

    private final Store store;
    private final TextContextService contexts;
    private final BindingManager bindings;
    private final InvocationCoordinator coordinator;
    private final AdmissionAuthorization admissionAuthorization;
    private final AiProperties properties;
    private final AiExecutionProperties execution;

    AssistantTrialService(Store store, TextContextService contexts, BindingManager bindings,
                          InvocationCoordinator coordinator, AdmissionAuthorization admissionAuthorization,
                          AiProperties properties, AiExecutionProperties execution) {
        this.store = store;
        this.contexts = contexts;
        this.bindings = bindings;
        this.coordinator = coordinator;
        this.admissionAuthorization = admissionAuthorization;
        this.properties = properties;
        this.execution = execution;
    }

    public Mono<ExecutionAssistant> executionAssistant(String invocationId, ExecutionContext context) {
        ExecutionOwner owner = ExecutionOwners.from(context);
        return store.invocationSnapshot(owner, invocationId)
                .mapNotNull(snapshot -> {
                    AssistantSource source = snapshot.assistant();
                    if (source == null) {
                        return null;
                    }
                    return new ExecutionAssistant(source.assistantId(), source.displayName(), source.profile(),
                            source.trialId(), source.trialId() == null ? null : source.revision());
                });
    }

    public Mono<AcceptedTrial> submit(Request request, ExecutionContext context) {
        ContractChecks.id(context.idempotencyKey(), "idempotencyKey");
        ExecutionOwner owner = ExecutionOwners.from(context);
        String key = CanonicalJson.key("assistant-trial-v1", owner.tenantId(), owner.workspaceId(), owner.subjectId(), context.idempotencyKey());
        String digest = CanonicalJson.digest(CanonicalJson.fields("request", request, "budget", context.budgetRef()));
        return store.prepare(context, request.assistantId(), request.draftRevision(), key, digest)
                .flatMap(prepared -> prepared.existing() == null
                        ? freeze(request, context, prepared.draft(), key, digest) : Mono.just(prepared.existing()))
                .flatMap(frozen -> admit(request, context, key, frozen));
    }

    private Mono<Frozen> freeze(Request request, ExecutionContext context, Draft draft, String key, String digest) {
        AssistantSource source = new AssistantSource(draft.assistantId(), null, UUID.randomUUID().toString(),
                draft.revision(), AssistantDefinitions.contentDigest(draft.content()), draft.content().displayName(), context.deadline());
        Prompt prompt = new Prompt(source, AssistantExecutionEvidence.instruction(draft.content()));
        return bindings.resolve(request.binding(), request.capability(), context)
                .flatMap(binding -> {
                    long output = request.options().maxOutputTokens();
                    if (request.maxInputTokens() > binding.contextWindowTokens() - output) {
                        throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
                    }
                    ChatMessage message = new ChatMessage(UUID.randomUUID().toString(), ChatMessage.Role.USER,
                            List.of(new ChatMessage.Text(request.text())), List.of(), null);
                    ContextRequest selection = new ContextRequest(List.of(message), null, List.of(), List.of(), null,
                            new ContextBudget(binding.contextWindowTokens(), request.maxInputTokens(), output, 0));
                    return contexts.assembleTrial(selection, binding, context, prompt);
                }).flatMap(snapshot -> store.freeze(context, draft, snapshot, key, digest));
    }

    private Mono<AcceptedTrial> admit(Request request, ExecutionContext context, String key, Frozen frozen) {
        Trial trial = frozen.trial();
        if (frozen.receipt() != null) {
            return Mono.just(new AcceptedTrial(trial.id(), trial.draftRevision(), frozen.receipt()));
        }
        ContextSnapshot snapshot = frozen.snapshot();
        Instant deadline = snapshot.assistant().trialDeadline();
        if (context.deadline().isBefore(deadline)) {
            deadline = context.deadline();
        }
        ExecutionContext pinned = new ExecutionContext(trial.invocationId(), context.traceId(), context.authorization(),
                deadline, null, context.budgetRef(), context.releaseRef(), key);
        GenerationRequest generation = new GenerationRequest(snapshot.messages(), request.options(), List.of(), new GenerationRequest.TextOutput());
        ExecutionOptions options = new ExecutionOptions(deadline, execution.retry().maxAttempts(),
                properties.limits().maxOutputBytes(), 0, 0, request.timeout());
        // HTTP 入口的授权快照绑定原上下文，试用须按固定的执行上下文重新准备。
        return admissionAuthorization.prepare(pinned, Set.of(AdmissionAuthorization.INVOKE), true, current -> {
                    InvocationRequest<GenerationRequest> invocation = new InvocationRequest<>(request.capability(), request.binding(),
                            generation.kind(), generation, options, current);
                    return coordinator.submit(new InvocationSubmission<>(invocation, snapshot, null, null, null));
                })
                .map(accepted -> new AcceptedTrial(trial.id(), trial.draftRevision(), accepted));
    }
}
