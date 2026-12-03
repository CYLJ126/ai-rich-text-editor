package com.arte.ai.application.tool.chat;

import com.arte.ai.api.context.ContextService;
import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.context.ChatHistoryLoader;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.control.ExecutionPolicies;
import com.arte.ai.pojo.context.ChatLineage;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.tool.ToolChatRun;
import com.arte.ai.pojo.tool.ToolChatRunSnapshot;
import com.arte.ai.pojo.tool.ToolChatSubmission;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.auth.ToolChatAccess;
import com.arte.ai.spi.auth.ToolManagementAccess;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.persistence.ConversationStateStore;
import com.arte.ai.spi.persistence.ToolChatRunStore;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.Scope;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 工具聊天受理及停止；受理完成才返回 RUN 回执，不在 HTTP 请求内执行循环。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 22:00 ✾
 */
public final class ToolChatService {

    private final ToolChatRunStore runs;
    private final ConversationService conversations;
    private final ConversationStateStore states;
    private final AiResourceEntitlementService entitlements;
    private final ContextService contexts;
    private final ToolSetService sets;
    private final ToolChatBudgetSelector budgets;
    private final AdmissionAuthorization authorization;
    private final ToolChatAccess access;
    private final AiProperties properties;
    private final Clock clock;
    private final Supplier<ModelGateway> gateway;
    private final AiExecutionPolicyProvider policies;
    private final AiAdmissionAuthorizationGuard modelGuard;
    private boolean thinkingEnabled;

    public ToolChatService thinkingEnabled(boolean enabled) {
        thinkingEnabled = enabled;
        return this;
    }

    public boolean supportsThinking(ResolvedBinding model, com.arte.ai.pojo.control.ConnectionDefinition connection,
                                    com.arte.ai.pojo.generation.GenerationOptions options) {
        var modelGateway = gateway.get();
        return thinkingEnabled && modelGateway != null && modelGateway.supportsThinkingToolChat(model, connection, options);
    }

    public ToolChatService(ToolChatRunStore runs, ConversationService conversations, ConversationStateStore states,
                           AiResourceEntitlementService entitlements, ContextService contexts, ToolSetService sets, ToolChatBudgetSelector budgets,
                           AdmissionAuthorization authorization, ToolChatAccess access, AiProperties properties, Clock clock,
                           Supplier<ModelGateway> gateway, AiExecutionPolicyProvider policies, AiAdmissionAuthorizationGuard guard) {
        this.runs = runs;
        this.conversations = conversations;
        this.states = states;
        this.entitlements = entitlements;
        this.contexts = contexts;
        this.sets = sets;
        this.budgets = budgets;
        this.authorization = authorization;
        this.access = access;
        this.properties = properties;
        this.clock = clock;
        this.gateway = gateway;
        this.policies = java.util.Objects.requireNonNull(policies);
        this.modelGuard = java.util.Objects.requireNonNull(guard);
    }

    public Mono<AcceptedExecution> submit(ToolChatSubmission input, ToolManagementAccess.Session session, ExecutionContext context) {
        return submit(input, session, context, false);
    }

    /**
     * 重新读取资料仅允许只读工具；检查固定集合，避免检查后配置变化引入写工具。
     */
    public Mono<AcceptedExecution> submit(ToolChatSubmission input, ToolManagementAccess.Session session, ExecutionContext context, boolean readOnly) {
        return authorization.prepare(context, Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.CONVERSATION), true, current -> {
            if (current.parentExecutionId() != null || current.budgetRef() != null)
                return Mono.error(new AdmissionException(ResultCodeEnum.AI_TOOL_POLICY_DENIED));
            return runs.accepted(ExecutionOwners.from(current), current.idempotencyKey()).flatMap(run -> replay(input, run, current, readOnly))
                    .switchIfEmpty(Mono.defer(() -> create(input, session, current, readOnly)))
                    .onErrorResume(AdmissionException.class, error -> (error.getResultCode() == ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT
                            || error.getResultCode() == ResultCodeEnum.AI_VERSION_CONFLICT || error.getResultCode() == ResultCodeEnum.AI_CONVERSATION_BUSY)
                            ? runs.accepted(ExecutionOwners.from(current), current.idempotencyKey()).flatMap(run -> replay(input, run, current, readOnly))
                            .switchIfEmpty(Mono.error(error)) : Mono.error(error));
        });
    }

    private Mono<AcceptedExecution> create(ToolChatSubmission input, ToolManagementAccess.Session session, ExecutionContext current, boolean readOnly) {
        return prepare(input, session, current, readOnly, null, null, null)
                .flatMap(snapshot -> submitPrepared(input, snapshot, UUID.randomUUID().toString(), current));
    }

    public Mono<ToolChatRunSnapshot> prepareCommand(ToolChatSubmission input, ToolManagementAccess.Session session,
                                                    ExecutionContext current, com.arte.ai.pojo.entry.ChatCommands.Settings settings,
                                                    com.arte.ai.pojo.execution.ExecutionOptions.SpendLimit limit,
                                                    ContextRequest.HistoryMode historyMode, boolean readOnly) {
        return authorization.prepare(current, Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.CONVERSATION), true,
                trusted -> prepare(input, session, trusted, readOnly, java.util.Objects.requireNonNull(settings), limit, historyMode));
    }

    private Mono<ToolChatRunSnapshot> prepare(ToolChatSubmission input, ToolManagementAccess.Session session, ExecutionContext current,
                                              boolean readOnly, com.arte.ai.pojo.entry.ChatCommands.Settings settings,
                                              com.arte.ai.pojo.execution.ExecutionOptions.SpendLimit limit,
                                              ContextRequest.HistoryMode historyMode) {
        if (input.generation().thinkingEffort() != null && !thinkingEnabled)
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_CHAT_SELECTION_NOT_SUPPORTED));
        var received = clock.instant();
        return conversations.find(input.conversationId(), current).flatMap(conversation -> {
            if (conversation.state() != Conversation.State.ACTIVE || settings == null && conversation.chatProfile() != null
                    || !conversation.resources().isEmpty()) {
                return Mono.error(new AdmissionException(ResultCodeEnum.AI_CHAT_SELECTION_NOT_SUPPORTED));
            }
            var scope = new Scope(current.authorization().tenantId(), current.authorization().workspaceId());
            return toolModel(input, current).flatMap(model -> sets.prepare(session, scope,
                    input.toolBindingIds().stream().map(id -> new ToolSetService.Selection(id, null)).toList()).flatMap(set -> {
                requireReadOnly(set, readOnly);
                if (settings != null && !settings.tools().equals(set.entries().stream().map(e -> e.binding().definition()).toList())) {
                    throw new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE);
                }
                var user = new ChatMessage(com.arte.ai.serialization.CanonicalJson.key("tool-chat-user-v1", scope.tenantId(),
                        scope.workspaceId(), current.authorization().principal().subjectId(), current.idempotencyKey()),
                        ChatMessage.Role.USER, List.of(new ChatMessage.Text(input.text())), List.of(), null);
                var capacity = new ContextBudget(model.contextWindowTokens(), input.maxInputTokens(), input.generation().maxOutputTokens(), 0);
                var selection = new ContextRequest(List.of(user), new ContextRequest.HistorySelection(input.conversationId(),
                        input.expectedVersion(), List.of(), ChatHistoryLoader.MAX_TURNS), List.of(), List.of(), null, capacity, historyMode);
                var initial = settings == null || settings.assistant() == null ? contexts.assemble(selection, model, current)
                        : contexts.assembleForAssistant(selection, model, current, settings.assistant());
                return policies.current(current).flatMap(policy -> initial.flatMap(snapshot -> {
                    if (snapshot.lineage() != null && !snapshot.lineage().images().isEmpty()
                            || snapshot.sources().stream().anyMatch(source ->
                                    com.arte.ai.pojo.context.ResourceSelection.CHAT_DOCUMENT.equals(source.resource().resourceType()))
                            || snapshot.messages().stream().flatMap(message -> message.content().stream())
                            .anyMatch(ChatMessage.Artifact.class::isInstance)) {
                        throw new AdmissionException(ResultCodeEnum.AI_CHAT_SELECTION_NOT_SUPPORTED);
                    }
                    if (historyMode != null && (snapshot.lineage() == null || snapshot.lineage().unknown() || !snapshot.sources().isEmpty()))
                        throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED);
                    if (input.generation().thinkingEffort() != null && snapshot.messages().stream().anyMatch(message ->
                            message.role() == ChatMessage.Role.ASSISTANT || message.role() == ChatMessage.Role.TOOL))
                        throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED);
                    var lineage = snapshot.lineage();
                    if (input.generation().thinkingEffort() != null && lineage == null && snapshot.sources().isEmpty())
                        lineage = new ChatLineage(List.of(), 0, false, List.of());
                    var fixedInput = ToolChatInputs.snapshot(snapshot.snapshotId(), snapshot, snapshot.messages(), set, snapshot.createdAt(),
                            ExecutionPolicies.legacy(policy.intersect(ExecutionPolicies.from(properties.limits()))), lineage);
                    var deadline = current.deadline().isBefore(received.plus(input.limits().timeout()))
                            ? current.deadline() : received.plus(input.limits().timeout());
                    if (snapshot.expiresAt().isBefore(deadline)) deadline = snapshot.expiresAt();
                    var root = new ExecutionContext(current.executionId(), current.traceId(), current.authorization(), deadline, null, null,
                            current.releaseRef(), current.idempotencyKey());
                    var prepared = new ToolChatRunSnapshot(root, fixedInput, model, input.generation(), set, input.limits(), received);
                    return budgets.prepare(prepared, input.budgetLimits(), input.modelBudgetRef(), input.toolBudgetRefs(), current)
                            .map(plan -> new ToolChatRunSnapshot(root, fixedInput, model, input.generation(), set, input.limits(), received, plan, limit));
                }));
            }));
        });
    }

    public Mono<AcceptedExecution> submitPrepared(ToolChatSubmission input, ToolChatRunSnapshot fixed, String turnId, ExecutionContext current) {
        return states.nextTurnSequence(ExecutionOwners.from(current), input.conversationId())
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND)))
                .flatMap(sequence -> commit(fixed, input.conversationId(), turnId, sequence, input.expectedVersion(), current));
    }

    /**
     * 在工具准备、历史读取及预算计划前检查当前模型与实际网关，不用声明替代协议实现。
     */
    private Mono<ResolvedBinding> toolModel(ToolChatSubmission input, ExecutionContext current) {
        return entitlements.resolve(input.binding(), input.capability(), current).map(value -> {
            var model = value.binding();
            var connection = value.connection();
                    var modelGateway = gateway.get();
                    if (model.capability().kind() != CapabilityDescriptor.Kind.GENERATION
                            || !model.capability().features().containsAll(Set.of(CapabilityDescriptor.Feature.TEXT_INPUT,
                            CapabilityDescriptor.Feature.STREAMING, CapabilityDescriptor.Feature.TOOL_CALLS))
                            || modelGateway == null || !modelGateway.supportsToolChat(model, connection))
                        throw new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY);
            if (input.generation().thinkingEffort() != null && !supportsThinking(model, connection, input.generation()))
                throw new AdmissionException(ResultCodeEnum.AI_CHAT_SELECTION_NOT_SUPPORTED);
                    return model;
        });
    }

    private Mono<AcceptedExecution> replay(ToolChatSubmission input, ToolChatRun run, ExecutionContext current, boolean readOnly) {
        return runs.snapshot(run.owner(), run.runId()).switchIfEmpty(Mono.error(new IllegalStateException("Run snapshot missing")))
                .flatMap(fixed -> runs.link(run.owner(), run.runId()).switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT))).flatMap(link -> {
                    requireReadOnly(fixed.tools(), readOnly);
                    var user = fixed.initialContext().messages().getLast();
                    var toolAccounts = fixed.budgetPlan() == null ? java.util.Map.<String, String>of() : fixed.budgetPlan().selections().stream().filter(s -> s.kind() == CapabilityDescriptor.Kind.TOOL && s.budgetRef() != null)
                            .collect(java.util.stream.Collectors.toMap(s -> s.binding().id(), com.arte.ai.pojo.tool.ToolChatBudgetPlan.Selection::budgetRef));
                    boolean same = toolAccounts.equals(input.toolBudgetRefs()) && link.conversationId().equals(input.conversationId()) && link.conversationVersion() == input.expectedVersion()
                            && user.content().equals(List.of(new ChatMessage.Text(input.text()))) && fixed.model().definition().equals(input.binding())
                            && fixed.model().capability().definition().equals(input.capability()) && fixed.generation().equals(input.generation())
                            && fixed.initialContext().budget().maxInputTokens() == input.maxInputTokens() && fixed.limits().equals(input.limits())
                            && fixed.tools().entries().stream().map(e -> e.binding().definition().id()).toList().equals(input.toolBindingIds())
                            && fixed.budgetPlan() != null && fixed.budgetPlan().limits().equals(input.budgetLimits().stream().sorted(Comparator.comparing(m -> m.currency().getCurrencyCode())).toList())
                            && fixed.budgetPlan().selection(fixed.model().definition()).budgetRef().equals(input.modelBudgetRef());
                    if (!same) return Mono.error(new AdmissionException(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT));
                    return conversations.turn(link.conversationId(), link.turnId(), current)
                            .flatMap(turn -> budgets.prepare(fixed, fixed.budgetPlan().limits(), input.modelBudgetRef(), input.toolBudgetRefs(), current)
                                    .flatMap(plan -> {
                                        if (!plan.equals(fixed.budgetPlan()))
                                            return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
                                        return commit(fixed, link.conversationId(), link.turnId(), turn.sequence(), link.conversationVersion(), current);
                                    }));
                }));
    }

    private static void requireReadOnly(com.arte.ai.pojo.tool.ToolSetSnapshot tools, boolean required) {
        if (required && tools.entries().stream().anyMatch(e -> e.binding().tool().tool().risk().sideEffect() != com.arte.ai.pojo.control.CapabilityDescriptor.SideEffect.READ_ONLY))
            throw new AdmissionException(ResultCodeEnum.AI_TOOL_POLICY_DENIED);
    }

    private Mono<AcceptedExecution> commit(ToolChatRunSnapshot fixed, String conversationId, String turnId, long sequence,
                                           long version, ExecutionContext current) {
        var turn = Turn.typed(turnId, conversationId, sequence, null, null, fixed.initialContext().messages().getLast(),
                List.of(AnswerCandidate.run(fixed.context().executionId())), null, 0, fixed.receivedAt(), fixed.receivedAt());
        return policies.current(current).flatMap(policy -> {
                    var check = ToolChatAdmissionChecks.of(fixed, current, policy.intersect(ExecutionPolicies.from(properties.limits())).maxOutputBytes(), clock);
                    return modelGuard.authorize(check).flatMap(modelPermit -> access.authorize(current, false)
                            .switchIfEmpty(Mono.error(new org.springframework.security.access.AccessDeniedException("Run access denied")))
                            .flatMap(permit -> {
                                if (runs.supportsReactiveAdmission() && modelPermit.supportsReactiveAdmission() && permit.supportsReactiveTransaction()) {
                                    return runs.acceptChatReactive(fixed, turn, version, actual -> Mono.defer(() -> {
                                        requireFixedPlan(fixed, actual);
                                        return modelPermit.requireInReactiveTransaction(check.request()).then(permit.requireInReactiveTransaction(actual));
                                    }));
                                }
                                return runs.acceptChat(fixed, turn, version, actual -> {
                                    requireFixedPlan(fixed, actual);
                                    modelPermit.requireInCurrentTransaction(check.request());
                                    permit.requireInCurrentTransaction(actual);
                                });
                            }));
                })
                .flatMap(ToolChatService::applied).map(run -> new AcceptedExecution(run.runId(), AcceptedExecution.Kind.RUN, run.acceptedAt()));
    }

    private static void requireFixedPlan(ToolChatRunSnapshot fixed, ToolChatRunSnapshot actual) {
        // 并发的候选先提交时，为获胜的固定计划重新准备许可。
        if (!actual.equals(fixed)) throw new AdmissionException(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT);
    }

    /**
     * 当前本人停止资格由宿主单独检查；READ 及会话资格本身不授予工具停止权限。
     */
    public Mono<ToolChatRun> cancel(String runId, String commandKey, ExecutionContext current) {
        return conversationsForControl(runId, current).flatMap(run -> access.authorize(current, true)
                .switchIfEmpty(Mono.error(new org.springframework.security.access.AccessDeniedException("Run cancel denied")))
                .flatMap(permit -> runs.supportsReactiveCancellation() && permit.supportsReactiveTransaction()
                        ? runs.cancelReactive(run.owner(), runId, commandKey, actual -> permit.requireInReactiveTransaction(actual.snapshot()))
                        : runs.cancel(run.owner(), runId, commandKey, actual -> permit.requireInCurrentTransaction(actual.snapshot())))
                .flatMap(ToolChatService::applied));
    }

    private Mono<ToolChatRun> conversationsForControl(String runId, ExecutionContext current) {
        return authorization.requireWrite(current, AdmissionAuthorization.READ).flatMap(trusted -> runs.find(ExecutionOwners.from(trusted), runId)
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                .flatMap(run -> runs.link(run.owner(), runId).switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                        .flatMap(link -> conversations.turn(link.conversationId(), link.turnId(), trusted).flatMap(turn ->
                                turn.candidates().contains(AnswerCandidate.run(runId)) ? Mono.just(run) : Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND))))));
    }

    private static <T> Mono<T> applied(StoreOutcome<T> outcome) {
        return outcome.successful() ? Mono.just(outcome.value()) : Mono.error(AdmissionException.fromStoreRejection(outcome.code()));
    }
}
