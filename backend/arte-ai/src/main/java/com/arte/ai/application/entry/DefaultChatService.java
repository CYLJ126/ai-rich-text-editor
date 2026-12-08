package com.arte.ai.application.entry;

import com.arte.ai.api.context.ContextService;
import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.api.entry.ChatService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.control.ModelControlService;
import com.arte.ai.application.context.ChatHistoryLoader;
import com.arte.ai.application.conversation.ConversationExecutionPolicy;
import com.arte.ai.application.support.AdmissionDigests;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.entry.EntryRequests;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationRequest;
import com.arte.ai.pojo.execution.InvocationSubmission;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.spi.persistence.ConversationStateStore;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionStore;
import com.arte.ai.spi.persistence.GenerationAdmissionStore;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * 单条用户文本聊天入口
 * <p>
 * 自动加载最近十轮完整历史；会话版本参与耐久幂等与受理检查。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 16:22 ✾
 */
@Slf4j
public final class DefaultChatService implements ChatService {

    private final AdmissionAuthorization authorization;
    private final ConversationService conversationsService;
    private final BindingManager bindingManager;
    private final ContextService contextService;
    private final InvocationCoordinator invocationCoordinator;
    private final Clock clock;
    private final ExecutionStore executionStore;
    private ExecutionLookupStore lookups;
    private GenerationAdmissionStore admissions;
    private final ConversationStateStore states;
    private final AiProperties properties;

    public DefaultChatService(AdmissionAuthorization authorization, ConversationService conversationsService, BindingManager bindingManager,
                              ContextService contextService, InvocationCoordinator invocationCoordinator, Clock clock, ExecutionStore executionStore,
                              ConversationStateStore states, AiProperties properties) {
        this.authorization = authorization;
        this.conversationsService = conversationsService;
        this.bindingManager = bindingManager;
        this.contextService = contextService;
        this.invocationCoordinator = invocationCoordinator;
        this.clock = clock;
        this.executionStore = executionStore;
        this.lookups = executionStore;
        this.states = states;
        this.properties = properties;
    }

    public DefaultChatService executionReads(ExecutionLookupStore lookups, GenerationAdmissionStore admissions) {
        this.lookups = Objects.requireNonNull(lookups);
        this.admissions = admissions;
        return this;
    }

    private Mono<Invocation> findAccepted(ExecutionOwner owner, String capabilityId, String idempotencyKey) {
        return admissions == null ? executionStore.findAccepted(owner, capabilityId, idempotencyKey)
                : admissions.findAccepted(owner, capabilityId, idempotencyKey);
    }

    @Override
    public Mono<AcceptedExecution> submit(EntryRequests.Chat request, ExecutionContext context) {
        return prepare(request, context, invocationCoordinator::submit)
                .doOnNext(accepted -> log.info("AI chat submission accepted, requestedInvocationId={}, acceptedInvocationId={}, traceId={}, conversationId={}",
                        context.executionId(), accepted.executionId(), context.traceId(), request.conversationId()));
    }

    @Override
    public Mono<String> requestDigest(EntryRequests.Chat request, ExecutionContext context) {
        return prepare(request, context, submission -> Mono.just(AdmissionDigests.submission(submission)));
    }

    private <T> Mono<T> prepare(EntryRequests.Chat request, ExecutionContext context,
                                Function<InvocationSubmission<GenerationRequest>, Mono<T>> use) {
        return prepare(request, context, null, null, use);
    }

    private com.arte.ai.spi.vision.ChatImages images;

    public DefaultChatService images(com.arte.ai.spi.vision.ChatImages access) {
        this.images = access;
        return this;
    }

    private Mono<java.util.Optional<com.arte.ai.pojo.generation.VisionInput>> vision(
            ContextSnapshot snapshot, ExecutionContext current, String conversationId, ResolvedBinding binding,
            boolean publicCommand, GenerationOptions options) {
        List<com.arte.core.pojo.reference.ArtifactRef> direct = snapshot.messages().stream()
                .flatMap(message -> message.content().stream()).filter(ChatMessage.Artifact.class::isInstance)
                .map(ChatMessage.Artifact.class::cast).map(ChatMessage.Artifact::reference).toList();
        List<com.arte.core.pojo.reference.ArtifactRef> inherited = snapshot.lineage() == null ? List.of() : snapshot.lineage().images();
        if (direct.isEmpty() && inherited.isEmpty()) {
            return Mono.just(java.util.Optional.empty());
        }
        if (!publicCommand || images == null || options.thinkingEffort() != null
                || !direct.isEmpty() && !binding.capability().features().contains(com.arte.ai.pojo.control.CapabilityDescriptor.Feature.IMAGE_INPUT)) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY));
        }
        return images.resolve(current, conversationId, direct, inherited, binding.remoteOperation()).map(input -> {
            if (Math.addExact(snapshot.inputTokens(), input.imageTokens()) > snapshot.budget().maxInputTokens()) {
                throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
            }
            return java.util.Optional.of(input);
        });
    }

    public Mono<InvocationSubmission<GenerationRequest>> prepareCommand(EntryRequests.Chat request, ExecutionContext context,
                                                                        String turnId, com.arte.core.pojo.reference.DefinitionRef assistant) {
        return prepare(request, context, Objects.requireNonNull(turnId), assistant, Mono::just);
    }

    private <T> Mono<T> prepare(EntryRequests.Chat request, ExecutionContext context,
                                String fixedTurnId, com.arte.core.pojo.reference.DefinitionRef assistant,
                                Function<InvocationSubmission<GenerationRequest>, Mono<T>> use) {
        return authorization.prepare(context, Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.CONVERSATION), false, currentContext ->
                        // 查找会话
                        conversationsService.find(request.conversationId(), currentContext).flatMap(conversation -> {
                            if (conversation.state() != Conversation.State.ACTIVE) {
                                throw new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_ACTIVE);
                            }
                            if (fixedTurnId == null && request.generationOptions().thinkingEffort() != null
                                    || request.parentTurnId() != null || request.supersedesTurnId() != null
                                    || request.context().history() != null) {
                                throw new AdmissionException(ResultCodeEnum.AI_CHAT_SELECTION_NOT_SUPPORTED);
                            }
                            ContextRequest input = request.context();
                            ContextRequest selection = new ContextRequest(input.messages(), new ContextRequest.HistorySelection(
                                    conversation.conversationId(), request.expectedVersion(), List.of(), ChatHistoryLoader.MAX_TURNS),
                                    input.memoryIds(), Stream.concat(conversation.resources().stream(), input.resources().stream()).distinct().toList(),
                                    input.target(), input.budget(), input.historyMode(), input.rewriteSource());
                            var profile = fixedTurnId == null ? conversation.chatProfile() : assistant;
                            // 解析绑定
                            return ModelControlService.withBinding(bindingManager, request.binding(), request.capability(), currentContext,
                                    // 组装上下文
                                    binding -> (profile == null
                                            ? contextService.assemble(selection, binding, currentContext)
                                            : contextService.assembleForAssistant(selection, binding, currentContext, profile))
                                    // 提交执行
                                            .flatMap(snapshot -> vision(snapshot, currentContext, conversation.conversationId(), binding,
                                                    fixedTurnId != null, request.generationOptions()).flatMap(vision ->
                                                    states.nextTurnSequence(ExecutionOwners.from(currentContext), conversation.conversationId())
                                            .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND)))
                                            .flatMap(sequence -> {
                                                GenerationRequest generation = new GenerationRequest(snapshot.messages(), request.generationOptions(), List.of(), new GenerationRequest.TextOutput(), snapshot.sources(), null, vision.orElse(null));
                                                InvocationRequest<GenerationRequest> invocation = new InvocationRequest<>(request.capability(), request.binding(), generation.kind(), generation, request.options(), currentContext);
                                                Instant now = clock.instant();
                                                // 组装轮次
                                                Turn turn = new Turn(fixedTurnId == null ? UUID.randomUUID().toString() : fixedTurnId, conversation.conversationId(),
                                                        sequence, null, null, TextInputs.userMessage(snapshot),
                                                        List.of(currentContext.executionId()), null, 0, now, now);
                                                Invocation.ConversationLink link = new Invocation.ConversationLink(conversation.conversationId(), request.expectedVersion(), turn.turnId());
                                                // 委托给执行协调器
                                                return use.apply(new InvocationSubmission<>(invocation, snapshot, link, turn, null));
                                            }))));
                        }))
                .doOnSubscribe(ignored -> log.info("AI chat submission started, invocationId={}, traceId={}, conversationId={}, expectedVersion={}, bindingId={}",
                        context.executionId(), context.traceId(), request.conversationId(), request.expectedVersion(), request.binding().id()))
                .doOnError(error -> log.warn("AI chat submission failed, invocationId={}, traceId={}, conversationId={}, code={}, type={}",
                        context.executionId(), context.traceId(), request.conversationId(),
                        error instanceof AdmissionException rejected ? rejected.getResultCode().name() : "CHAT_SUBMISSION_FAILED",
                        error.getClass().getName()));
    }

    @Override
    public Mono<AcceptedExecution> regenerate(EntryRequests.Regenerate request, ExecutionContext context) {
        return authorization.requireWrite(context, AdmissionAuthorization.INVOKE).flatMap(current ->
                lookups.find(ExecutionOwners.from(current), request.originalInvocationId())
                        .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                        .flatMap(original -> {
                            if (original.conversation() == null || !(original.request().input() instanceof GenerationRequest)) {
                                return Mono.error(new AdmissionException(ResultCodeEnum.AI_REGENERATION_NOT_SUPPORTED));
                            }
                            Invocation.ConversationLink link = original.conversation();
                            // 新操作继承原预算、发布及精确模型版本；当前身份不继承旧授权。
                            ExecutionContext renewed = new ExecutionContext(current.executionId(), current.traceId(), current.authorization(),
                                    current.deadline(), null, original.request().context().budgetRef(),
                                    original.request().context().releaseRef(), current.idempotencyKey());
                            ExecutionOwner owner = ExecutionOwners.from(renewed);
                            return conversationsService.find(link.conversationId(), renewed).flatMap(conversation ->
                                    conversationsService.turn(link.conversationId(), link.turnId(), renewed).flatMap(turn ->
                                            authorization.require(renewed, AdmissionAuthorization.READ).flatMap(read ->
                                                    findAccepted(owner, original.request().capability().id(), renewed.idempotencyKey())
                                                            // 已受理同键先确认原操作，不因后来新增问题、源快照到期／删除或模型停用重建调用。
                                                            .flatMap(accepted -> authorization.readInvocation(accepted, read).map(value -> regenerationReceipt(request, original, value)))
                                                            .switchIfEmpty(Mono.defer(() -> regenerateNew(request, read, original, conversation, turn))))));
                        }));
    }

    /**
     * 新操作的读取预检；会话版本、最新轮次及当前资格仍由最终受理事务复核。
     */
    private Mono<AcceptedExecution> regenerateNew(EntryRequests.Regenerate request, ExecutionContext current,
                                                  Invocation original, Conversation conversation, Turn turn) {
        if (!ConversationExecutionPolicy.ordinaryText(original, conversation, turn)) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_REGENERATION_NOT_SUPPORTED));
        }
        if (!original.state().terminal()) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_BUSY));
        }
        if (conversation.version() != request.expectedConversationVersion()) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT));
        }
        return states.nextTurnSequence(ExecutionOwners.from(current), conversation.conversationId())
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND)))
                .flatMap(next -> {
                    if (turn.sequence() != next - 1) {
                        return Mono.error(new AdmissionException(ResultCodeEnum.AI_INVALID_STATE));
                    }
                    return contextService.find(original.contextSnapshotId(), current).flatMap(saved -> {
                        TextInputs.requireActualSnapshot(original, saved);
                        if (!TextInputs.userMessage(saved).equals(turn.userMessage())) {
                            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
                        }
                        return invocationCoordinator.submit(regenerationSubmission(request, current, original, turn, saved));
                    });
                });
    }

    /**
     * 核对原重新生成操作的完整可变请求语义；只返回已授权的原回执，不读取结果正文或重新派发。
     */
    private AcceptedExecution regenerationReceipt(EntryRequests.Regenerate request, Invocation source, Invocation accepted) {
        Invocation.ConversationLink link = accepted.conversation();
        ExecutionOptions expected = accepted.request().options();
        ExecutionOptions actual = request.options();
        if (!ExecutionOwners.from(source.request().context()).equals(ExecutionOwners.from(accepted.request().context()))
                || !accepted.request().capability().equals(source.request().capability())
                || !accepted.request().binding().equals(source.request().binding())
                || !accepted.request().input().equals(source.request().input())
                || !Objects.equals(accepted.request().context().budgetRef(), source.request().context().budgetRef())
                || !request.originalInvocationId().equals(accepted.replacesInvocationId()) || link == null
                || !link.conversationId().equals(source.conversation().conversationId())
                || !link.turnId().equals(source.conversation().turnId())
                || link.conversationVersion() != request.expectedConversationVersion()
                || expected.maxAttempts() != actual.maxAttempts() || expected.maxOutputBytes() != actual.maxOutputBytes()
                || expected.maxToolSteps() != actual.maxToolSteps() || expected.maxConcurrentTools() != actual.maxConcurrentTools()
                || !Objects.equals(expected.requestedTimeout(), actual.requestedTimeout())
                || expected.requestedTimeout() == null && !expected.deadline().equals(actual.deadline())) {
            throw new AdmissionException(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT);
        }
        return new AcceptedExecution(accepted.request().context().executionId(), AcceptedExecution.Kind.INVOCATION, accepted.acceptedAt());
    }

    /**
     * 沿用原实际输入创建独立重新生成候选
     *
     * @param request  新的重新生成请求
     * @param context  当前执行上下文
     * @param original 原调用记录
     * @param turn     轮次记录
     * @param saved    上下文快照
     * @return 原轮次新增候选及独立调用的受理参数
     */
    private InvocationSubmission<GenerationRequest> regenerationSubmission(EntryRequests.Regenerate request, ExecutionContext context,
                                                                           Invocation original, Turn turn, ContextSnapshot saved) {
        Instant at = clock.instant();
        ContextSnapshot snapshot = new ContextSnapshot(UUID.randomUUID().toString(), saved.history(), saved.modelBinding(),
                saved.messages(), saved.fragments(), saved.budget(), saved.inputTokens(), saved.estimatedTokens(),
                saved.tokenizerVersion(), saved.truncations(), saved.contentDigest(), at,
                at.plus(properties.limits().snapshotRetention()), saved.assistant(), saved.historySources(), saved.lineage());
        ArrayList<AnswerCandidate> candidates = new ArrayList<>(turn.candidates());
        candidates.add(AnswerCandidate.invocation(context.executionId()));
        // 重放已在上层返回原回执；只有新操作沿用原实际输入并追加候选。
        Instant turnUpdatedAt = at.isBefore(turn.updatedAt()) ? turn.updatedAt() : at;
        Turn updated = Turn.typed(turn.turnId(), turn.conversationId(), turn.sequence(), turn.parentTurnId(),
                turn.supersedesTurnId(), turn.userMessage(), candidates,
                turn.effectiveCandidate(),
                turn.version() + 1, turn.createdAt(), turnUpdatedAt);
        GenerationRequest generation = (GenerationRequest) original.request().input();
        GenerationRequest input = new GenerationRequest(snapshot.messages(), generation.options(), generation.tools(), generation.outputFormat(), snapshot.sources(), generation.action());
        InvocationRequest<GenerationRequest> invocation = new InvocationRequest<>(original.request().capability(), original.request().binding(), input.kind(), input, request.options(), context);
        return new InvocationSubmission<>(invocation, snapshot,
                new Invocation.ConversationLink(turn.conversationId(), request.expectedConversationVersion(), turn.turnId()),
                updated, request.originalInvocationId());
    }

}
