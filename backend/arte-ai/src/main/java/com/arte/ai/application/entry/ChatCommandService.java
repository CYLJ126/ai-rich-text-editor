package com.arte.ai.application.entry;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.execution.GenerationPricing;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.application.tool.chat.ToolChatAdmissionChecks;
import com.arte.ai.application.tool.chat.ToolChatService;
import com.arte.ai.application.tool.chat.ToolSetService;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.control.ExecutionPolicies;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.context.ChatLineage;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.AiEntitlement;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.entry.ChatCommands.*;
import com.arte.ai.pojo.entry.EntryRequests;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.InvocationSubmission;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.VisionInput;
import com.arte.ai.pojo.tool.ToolChatSubmission;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.serialization.ToolChatRunDigests;
import com.arte.ai.spi.assistant.AssistantContextAccess;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.auth.ToolManagementAccess;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.ResourceVersionRef;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.core.enums.ResultCodeEnum.*;

/**
 * 会话命令服务
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 19:12 ✾
 */
public final class ChatCommandService {

    private static final Set<String> SEND_SCOPES = Set.of(AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.INVOKE);
    private static final Set<ResultCodeEnum> DEFINITIVE_REJECTIONS = Set.of(AI_VERSION_CONFLICT, AI_DEADLINE_EXCEEDED,
            AI_CONFIGURATION_NOT_AVAILABLE, AI_CONTEXT_EXPIRED_OR_INVALID, AI_CONTEXT_CAPACITY_EXCEEDED,
            AI_CONVERSATION_NOT_ACTIVE, AI_CHAT_SELECTION_NOT_SUPPORTED, AI_CONTEXT_SELECTION_NOT_SUPPORTED,
            AI_UNSUPPORTED_CAPABILITY, AI_INSUFFICIENT_BUDGET, AI_RATE_MISMATCH, AI_TOOL_NOT_AVAILABLE,
            AI_TOOL_POLICY_DENIED, AI_BUDGET_NOT_AVAILABLE, AI_INPUT_LIMIT_EXCEEDED, AI_EXECUTION_LIMIT_EXCEEDED,
            AI_CONTEXT_CAPACITY_MISMATCH, AI_INVALID_CONTEXT_SNAPSHOT, AI_BUDGET_NOT_INITIALIZED, AI_BUDGET_CONFIGURATION_CONFLICT,
            AI_TOOL_CONFIGURATION_INVALID, AI_TOOL_PLAN_CHANGED, AI_OUTPUT_RESERVATION_EXCEEDED);
    private final SynchronousChatStore store;
    private final ConversationService conversations;
    private final DefaultChatService chat;
    private final InvocationCoordinator coordinator;
    private final ObjectProvider<ToolChatService> tools;
    private final ObjectProvider<ToolSetService> toolSets;
    private final ObjectProvider<AssistantContextAccess> assistants;
    private final AdmissionAuthorization authorization;
    private final AiAdmissionAuthorizationGuard guard;
    private final AiResourceEntitlementService entitlements;
    private final PublishedAiCatalog catalog;
    private final AiExecutionPolicyProvider policies;
    private final ObjectProvider<ModelGateway> gateways;
    private final HttpEgressPolicy egress;
    private final reactor.core.scheduler.Scheduler persistenceScheduler;
    private final BudgetService budgets;
    private final Clock clock;
    private final AiProperties.Limits limits;
    private final boolean newSends;
    private final ReactiveChatStore reactiveChatStore;

    /**
     * 响应式聊天设置、确认范围及发送登记的持久化入口。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 04:16 ✾
     */
    public interface ReactiveChatStore {
        Mono<Void> verifySchema();

        Mono<Void> initialize(Conversation conversation, Settings settings);

        Mono<Defaults> defaults(Conversation conversation);

        Mono<Defaults> appliedDefaults(Conversation conversation, String operation, ApplyDefaults request);

        Mono<Defaults> applyDefaults(Conversation conversation, String operation, ApplyDefaults request, Supplier<Mono<Void>> requireCurrent);

        Mono<Ticket> saveTicket(Conversation conversation, String ticketId, Plan plan, Instant limit);

        Mono<Ticket> ticket(Conversation conversation, String ticketId);

        Mono<ConfirmedScope> confirmedScope(Conversation conversation);

        Mono<Boolean> revokeScope(Conversation conversation, long expectedVersion, Supplier<Mono<Void>> requireCurrent);

        Mono<CommandRecord> register(Conversation conversation, String operation, String digest, String confirmation, Ticket ticket,
                                     Confirmation mode, ExecutionContext context, RegistrationIds ids, Supplier<Mono<Void>> requireCurrent);

        Mono<CommandRecord> readCommand(Conversation conversation, String operation);

        default Mono<Registered> acceptedExecution(Conversation conversation, String executionId) {
            return Mono.empty();
        }

        Mono<List<Status>> recentCommands(Conversation conversation);

        Mono<CommandRecord> close(Conversation conversation, String operation, String reason, boolean onlyExpired,
                                  Supplier<Mono<Void>> requireCurrent);

        Mono<Integer> expire(int batch);
    }

    /** 存储在一个同步事务中完成聊天命令操作的端口。 */
    public interface SynchronousChatStore {
        Mono<Defaults> defaults(Conversation conversation);

        Mono<Defaults> appliedDefaults(Conversation conversation, String operation, ApplyDefaults request);

        Mono<Defaults> applyDefaults(Conversation conversation, String operation, ApplyDefaults request, Runnable requireCurrent);

        void initializeDefaults(Conversation conversation, Settings settings);

        Mono<Ticket> saveTicket(Conversation conversation, String ticketId, Plan plan, Instant limit);

        Mono<Ticket> ticket(Conversation conversation, String ticketId);

        Mono<ConfirmedScope> confirmedScope(Conversation conversation);

        Mono<Boolean> revokeScope(Conversation conversation, long expectedVersion, Runnable requireCurrent);

        Mono<CommandRecord> register(Conversation conversation, String operation, String digest, String confirmation, Ticket ticket,
                                     Confirmation mode, ExecutionContext context, RegistrationIds ids, Runnable requireCurrent);

        Mono<CommandRecord> read(Conversation conversation, String operation);

        Mono<List<Status>> recent(Conversation conversation);

        Mono<CommandRecord> close(Conversation conversation, String operation, String reason, boolean onlyExpired, Runnable requireCurrent);

        Mono<Integer> expire(int batch);
    }

    public boolean supportsReactiveLinkedCreation() {
        return reactiveChatStore != null;
    }

    public ChatCommandService(SynchronousChatStore store, ReactiveChatStore reactiveChatStore,
                              ConversationService conversations, DefaultChatService chat,
                              InvocationCoordinator coordinator, ObjectProvider<ToolChatService> tools,
                              ObjectProvider<ToolSetService> toolSets, ObjectProvider<AssistantContextAccess> assistants,
                              AdmissionAuthorization authorization, AiAdmissionAuthorizationGuard guard,
                              AiResourceEntitlementService entitlements, PublishedAiCatalog catalog, AiExecutionPolicyProvider policies, ObjectProvider<ModelGateway> gateways, HttpEgressPolicy egress, reactor.core.scheduler.Scheduler persistenceScheduler, BudgetService budgets,
                              Clock clock, AiProperties.Limits limits, boolean newSends) {
        this.store = store;
        this.reactiveChatStore = reactiveChatStore;
        this.conversations = conversations;
        this.chat = chat;
        this.coordinator = coordinator;
        this.tools = tools;
        this.toolSets = toolSets;
        this.assistants = assistants;
        this.authorization = authorization;
        this.guard = guard;
        this.entitlements = entitlements;
        this.catalog = catalog;
        this.policies = policies;
        this.gateways = gateways;
        this.egress = egress;
        this.persistenceScheduler = persistenceScheduler;
        this.budgets = budgets;
        this.clock = clock;
        this.limits = limits;
        this.newSends = newSends;
    }

    public Mono<Defaults> defaults(String conversationId, ExecutionContext current) {
        return conversations.find(conversationId, current).flatMap(this::defaults);
    }

    public Mono<Defaults> appliedDefaults(String conversationId, String key, ApplyDefaults request, ExecutionContext current) {
        return conversations.find(conversationId, current).flatMap(c -> appliedDefaults(c, key, request));
    }

    public Mono<Defaults> applyDefaults(String conversationId, String key, ApplyDefaults request,
                                        ToolManagementAccess.Session session, ExecutionContext current) {
        require(newSends, AI_DISPATCH_NOT_ENABLED);
        return authorization.requireWrite(current, AdmissionAuthorization.CONVERSATION).flatMap(trusted ->
                conversations.find(conversationId, trusted).flatMap(c ->
                        appliedDefaults(c, key, request).switchIfEmpty(Mono.defer(() -> {
                            var write = reactiveChatStore == null ? store.applyDefaults(c, key, request,
                                    () -> authorization.requireInCurrentTransaction(trusted, AdmissionAuthorization.CONVERSATION))
                                    : reactiveChatStore.applyDefaults(c, key, request,
                                    () -> authorization.requireInReactiveTransaction(trusted, AdmissionAuthorization.CONVERSATION));
                            return validateSettings(request.settings(), session, trusted).then(write);
                        }))));
    }

    private Mono<Defaults> defaults(Conversation conversation) {
        return reactiveChatStore == null ? store.defaults(conversation) : reactiveChatStore.defaults(conversation);
    }

    private Mono<Defaults> appliedDefaults(Conversation conversation, String key, ApplyDefaults request) {
        return reactiveChatStore == null ? store.appliedDefaults(conversation, key, request) : reactiveChatStore.appliedDefaults(conversation, key, request);
    }

    public boolean sendsEnabled() {
        return newSends;
    }

    public Mono<Conversation> createLinked(String title, String requestDigest, Settings settings,
                                           ToolManagementAccess.Session session, ExecutionContext context,
                                           java.util.function.Consumer<Conversation> associate) {
        if (store == null) return Mono.error(new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE));
        return createLinked(requestDigest, settings, session, context, () ->
                conversations.createLinked(title, requestDigest, context, conversation -> {
                    store.initializeDefaults(conversation, settings);
                    associate.accept(conversation);
                }));
    }

    public Mono<Conversation> createLinkedReactive(String title, String requestDigest, Settings settings,
                                                   ToolManagementAccess.Session session, ExecutionContext context,
                                                   Function<Conversation, Mono<Void>> associate) {
        if (reactiveChatStore == null) return Mono.error(new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE));
        return createLinked(requestDigest, settings, session, context, () ->
                conversations.createLinkedReactive(title, requestDigest, context, conversation ->
                        reactiveChatStore.initialize(conversation, settings).then(Mono.defer(() -> associate.apply(conversation)))));
    }

    private Mono<Conversation> createLinked(String requestDigest, Settings settings, ToolManagementAccess.Session session,
                                            ExecutionContext context, Supplier<Mono<Conversation>> create) {
        return conversations.linkedCreation(requestDigest, context).switchIfEmpty(Mono.defer(() -> {
            require(newSends, AI_DISPATCH_NOT_ENABLED);
            return validateSettings(settings, session, context).then(Mono.defer(create));
        }));
    }

    private Mono<Void> validateSettings(Settings settings, ToolManagementAccess.Session session, ExecutionContext current) {
        Mono<Void> assistant = settings.assistant() == null ? Mono.empty()
                : configured(assistants).resolve(current, settings.assistant()).then();
        return assistant.then(Mono.defer(() -> {
            if (settings.tools().isEmpty()) return Mono.empty();
            require(session != null, AI_CONFIGURATION_NOT_AVAILABLE);
            var scope = new Scope(current.authorization().tenantId(), current.authorization().workspaceId());
            return configured(toolSets).prepare(session, scope, settings.tools().stream()
                            .map(ref -> new ToolSetService.Selection(ref.id(), null)).toList())
                    .doOnNext(set -> {
                        require(set.owner().equals(ExecutionOwners.from(current)), AI_CONFIGURATION_NOT_AVAILABLE);
                        require(set.entries().stream().map(e -> e.binding().definition()).toList().equals(settings.tools()),
                                AI_TOOL_NOT_AVAILABLE);
                    }).then();
        }));
    }

    private com.arte.ai.spi.vision.ChatImages images;
    private com.arte.ai.spi.gateway.ChatMedia media;

    public ChatCommandService media(com.arte.ai.spi.gateway.ChatMedia access) {
        this.media = access;
        return this;
    }

    public ChatCommandService images(com.arte.ai.spi.vision.ChatImages access) {
        this.images = access;
        return this;
    }

    private Mono<List<ChatMessage.ContentPart>> content(Intent intent, ExecutionContext context) {
        if (intent.content().isEmpty()) {
            return Mono.just(List.of(new ChatMessage.Text(intent.text())));
        }
        return reactor.core.publisher.Flux.fromIterable(intent.content()).concatMap(part -> {
            if (part.source() == null) {
                return Mono.<ChatMessage.ContentPart>just(new ChatMessage.Text(part.text()));
            }
            if (images == null) {
                return Mono.error(new AdmissionException(AI_UNSUPPORTED_CAPABILITY));
            }
            return images.draft(context, intent.conversationId(), new com.arte.ai.spi.vision.ChatImages.Draft(
                            part.source().imageId(), part.source().version(), "GENERATED".equals(part.source().kind()), part.source().allowConversion()))
                    .map(ref -> (ChatMessage.ContentPart) new ChatMessage.Artifact(ChatMessage.Modality.IMAGE, ref));
        }).collectList();
    }

    public Mono<Preview> preflight(Intent intent, ToolManagementAccess.Session session, ExecutionContext current) {
        require(newSends, AI_DISPATCH_NOT_ENABLED);
        require(Duration.ofSeconds(intent.timeoutSeconds()).compareTo(limits.maximumTimeout()) <= 0, AI_INPUT_LIMIT_EXCEEDED);
        // HTTP 已为原上下文准备过当前授权；预览使用独立上下文，仍须重新校验。
        return authorization.prepare(current, SEND_SCOPES, false, trusted -> conversations.find(intent.conversationId(), trusted)
                .flatMap(c -> defaults(c).flatMap(d -> {
                    require(c.state() == Conversation.State.ACTIVE, AI_CONVERSATION_NOT_ACTIVE);
                    require(c.version() == intent.conversationVersion() && d.version() == intent.defaultsVersion(), AI_VERSION_CONFLICT);
                    String confirmation = UUID.randomUUID().toString();
                    var settings = intent.imageGeneration() ? new Settings(null, List.of())
                            : d.settings().apply(intent.assistant(), intent.tools());
                    var previewContext = new ExecutionContext(trusted.executionId(), trusted.traceId(), trusted.authorization(),
                            trusted.deadline(), null, preparationBudget(intent, settings), trusted.releaseRef(),
                            CanonicalJson.key("public-chat-preview-v1", confirmation));
                    return authorization.preparePreview(previewContext, SEND_SCOPES, preview ->
                                    prepare(intent, settings, session, preview, confirmation, true, null))
                            .flatMap(prepared -> saveTicket(c, confirmation, prepared.plan(), prepared.snapshotExpiry())
                                    .flatMap(ticket -> confirmedScope(c).map(java.util.Optional::of)
                                            .defaultIfEmpty(java.util.Optional.empty()).map(scope -> {
                                                var plan = ticket.plan();
                                                boolean canReuse = scope.filter(value -> value.version() == ticket.scopeVersion()
                                                        && value.matches(plan)).isPresent();
                                                return new Preview(confirmation, plan.settings(), plan.kind(), plan.fees(), plan.accountRefs(),
                                                        plan.inputTokens(), intent.maxInputTokens(),
                                                        intent.imageGeneration() ? 0 : intent.generation().maxOutputTokens(),
                                                        ticket.expiresAt(), plan.reusableScopeDigest() != null, canReuse, plan.historyTurnIds(),
                                                        prepared.previewMaterials(), prepared.requiresImageConfirmation(),
                                                        plan.intent().resources().stream().anyMatch(resource ->
                                                                com.arte.ai.pojo.context.ResourceSelection.CHAT_DOCUMENT.equals(resource.resourceType())),
                                                        intent.imageGeneration() ? 3600 : null);
                                            })));
                })));
    }

    public Mono<Status> existing(Intent intent, String confirmation, Confirmation mode, String key, ExecutionContext read) {
        String digest = requestDigest(intent, confirmation, mode);
        return conversations.find(intent.conversationId(), read).flatMap(c -> readCommand(c, key))
                .map(record -> original(record, digest));
    }

    public Mono<Status> send(Intent intent, String confirmation, Confirmation mode, String key,
                             ToolManagementAccess.Session session, ExecutionContext current) {
        String digest = requestDigest(intent, confirmation, mode);
        return conversations.find(intent.conversationId(), current).flatMap(c -> readCommand(c, key)
                .flatMap(prior -> {
                    original(prior, digest);
                    return continueCommand(c, prior, session, current);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    require(newSends, AI_DISPATCH_NOT_ENABLED);
                    require(Duration.ofSeconds(intent.timeoutSeconds()).compareTo(limits.maximumTimeout()) <= 0, AI_INPUT_LIMIT_EXCEEDED);
                    // 复用本次发送入口的授权；新执行上下文和登记写事务分别复核。
                    return authorization.prepare(current, SEND_SCOPES, false, trusted -> ticket(c, confirmation).flatMap(ticket -> {
                        require(ticket.plan().intent().equals(intent), AI_VERSION_CONFLICT);
                        if (ticket.plan().reusableScopeDigest() == null) {
                            require(mode == Confirmation.ONCE, AI_CHAT_SELECTION_NOT_SUPPORTED);
                        }
                        var ids = RegistrationIds.fresh();
                        var settings = ticket.plan().settings();
                        var validation = new ExecutionContext(ids.executionId(), trusted.traceId(), trusted.authorization(),
                                trusted.deadline(), null, preparationBudget(intent, settings), trusted.releaseRef(), ids.downstreamKey());
                        return authorization.prepare(validation, SEND_SCOPES, true, checked ->
                                        prepare(intent, settings, session, checked, ids.turnId(), false, ticket.plan()))
                                .flatMap(prepared -> {
                                    require(ticket.plan().equals(prepared.plan()), AI_VERSION_CONFLICT);
                                    RegistrationIds registrationIds = prepared.originalTurnId() == null ? ids
                                            : new RegistrationIds(ids.executionId(), prepared.originalTurnId(), ids.downstreamKey());
                                    var registration = reactiveChatStore == null
                                            ? store.register(c, key, digest, confirmation, ticket, mode, trusted, registrationIds, () -> requireWriteInTransaction(trusted))
                                            : reactiveChatStore.register(c, key, digest, confirmation, ticket, mode, trusted, registrationIds, () -> requireWriteInReactiveTransaction(trusted));
                                    return registration.flatMap(record -> {
                                        original(record, digest);
                                        return continueCommand(c, record, session, trusted,
                                                reusablePreparation(record.command(), prepared, registrationIds, validation) ? prepared : null);
                                    });
                                });
                    }));
                })).onErrorResume(error -> existing(intent, confirmation, mode, key, current)
                        .filter(status -> status.state() != State.PENDING).switchIfEmpty(Mono.error(error))));
    }

    private void requireWriteInTransaction(ExecutionContext context) {
        authorization.requireInCurrentTransaction(context, AdmissionAuthorization.CONVERSATION);
        authorization.requireInCurrentTransaction(context, AdmissionAuthorization.INVOKE);
    }

    private Mono<Void> requireWriteInReactiveTransaction(ExecutionContext context) {
        return Mono.defer(() -> {
            if (!context.authorization().scopes().contains(AdmissionAuthorization.INVOKE)) {
                return Mono.error(new AccessDeniedException("Execution scope denied"));
            }
            return authorization.requireInReactiveTransaction(context, AdmissionAuthorization.CONVERSATION);
        });
    }

    public Mono<ConfirmedScope> confirmedScope(String conversationId, ExecutionContext read) {
        return conversations.find(conversationId, read).flatMap(this::confirmedScope);
    }

    private Mono<ConfirmedScope> confirmedScope(Conversation conversation) {
        return reactiveChatStore == null ? store.confirmedScope(conversation) : reactiveChatStore.confirmedScope(conversation);
    }

    private Mono<Ticket> saveTicket(Conversation conversation, String confirmation, Plan plan, Instant limit) {
        return reactiveChatStore == null ? store.saveTicket(conversation, confirmation, plan, limit)
                : reactiveChatStore.saveTicket(conversation, confirmation, plan, limit);
    }

    private Mono<Ticket> ticket(Conversation conversation, String confirmation) {
        return reactiveChatStore == null ? store.ticket(conversation, confirmation) : reactiveChatStore.ticket(conversation, confirmation);
    }

    public Mono<Boolean> revokeScope(String conversationId, long version, ExecutionContext current) {
        return conversations.find(conversationId, current).flatMap(c -> reactiveChatStore == null
                ? store.revokeScope(c, version, () -> authorization.requireInCurrentTransaction(current, AdmissionAuthorization.CONVERSATION))
                : reactiveChatStore.revokeScope(c, version, () -> authorization.requireInReactiveTransaction(current, AdmissionAuthorization.CONVERSATION)));
    }

    public Mono<Status> status(String conversationId, String key, ExecutionContext read) {
        return conversations.find(conversationId, read).flatMap(c -> readCommand(c, key))
                .map(CommandRecord::status);
    }

    public record TurnArticles(boolean recorded, boolean unavailable, List<ResourceVersionRef> articles) {
    }

    public Mono<TurnArticles> turnArticles(String conversationId, String turnId, ExecutionContext context) {
        var unrecorded = new TurnArticles(false, false, List.of());
        return authorization.require(context, AdmissionAuthorization.READ).flatMap(current ->
                conversations.find(conversationId, current).flatMap(conversation ->
                        conversations.turn(conversationId, turnId, current).flatMap(turn -> {
                            if (reactiveChatStore == null || turn.candidates().isEmpty()) return Mono.just(unrecorded);
                            String firstExecution = turn.candidates().getFirst().executionId();
                            return reactiveChatStore.acceptedExecution(conversation, firstExecution)
                                    .filter(registered -> turnId.equals(registered.turnId()) && registered.submittedArticles() != null)
                                    .flatMap(registered -> Flux.fromIterable(registered.submittedArticles())
                                            .concatMap(ref -> authorization.resourceContexts().authorizeReferences(List.of(ref),
                                                            com.arte.ai.spi.adapter.ResourceContextAdapter.Purpose.REPLAY, current)
                                                    .thenReturn(ref).onErrorResume(AccessDeniedException.class,
                                                            denied -> Mono.empty()))
                                            .collectList().map(readable -> new TurnArticles(true,
                                                    readable.size() != registered.submittedArticles().size(), List.copyOf(readable))))
                                    .defaultIfEmpty(unrecorded);
                        })));
    }

    public Mono<List<Status>> recent(String conversationId, ExecutionContext read) {
        return conversations.find(conversationId, read).flatMap(c -> reactiveChatStore == null ? store.recent(c) : reactiveChatStore.recentCommands(c));
    }

    public Mono<Status> continueSend(String conversationId, String key, ToolManagementAccess.Session session, ExecutionContext current) {
        return conversations.find(conversationId, current).flatMap(c -> find(c, key)
                .flatMap(record -> continueCommand(c, record, session, current)));
    }

    public Mono<Status> close(String conversationId, String key, boolean withdraw, ExecutionContext current) {
        return conversations.find(conversationId, current).flatMap(c -> closeCommand(c, key,
                        withdraw ? "WITHDRAWN" : AI_DEADLINE_EXCEEDED.name(), !withdraw, current))
                .map(CommandRecord::status);
    }

    private Mono<CommandRecord> closeCommand(Conversation conversation, String operation, String reason, boolean onlyExpired,
                                             ExecutionContext authorize) {
        if (reactiveChatStore == null) {
            return store.close(conversation, operation, reason, onlyExpired, () -> {
                if (authorize != null) authorization.requireInCurrentTransaction(authorize, AdmissionAuthorization.CONVERSATION);
            });
        }
        return reactiveChatStore.close(conversation, operation, reason, onlyExpired,
                authorize == null ? Mono::empty : () -> authorization.requireInReactiveTransaction(authorize, AdmissionAuthorization.CONVERSATION));
    }

    private Mono<CommandRecord> find(Conversation c, String key) {
        return readCommand(c, key).switchIfEmpty(Mono.error(new AdmissionException(AI_NOT_FOUND)));
    }

    private Mono<CommandRecord> readCommand(Conversation conversation, String operation) {
        return reactiveChatStore == null ? store.read(conversation, operation) : reactiveChatStore.readCommand(conversation, operation);
    }

    private static boolean reusablePreparation(Registered registered, Prepared prepared, RegistrationIds ids, ExecutionContext validated) {
        var plan = prepared.plan();
        return plan.kind() == AcceptedExecution.Kind.INVOCATION && plan.settings().assistant() == null
                && plan.intent().resources().isEmpty() && plan.intent().rewriteSource() == null
                && ids.matches(registered) && registered.deadline().equals(validated.deadline())
                && Objects.equals(registered.releaseRef(), validated.releaseRef()) && plan.equals(registered.plan());
    }

    private Mono<Status> continueCommand(Conversation c, CommandRecord record,
                                         ToolManagementAccess.Session session, ExecutionContext current) {
        return continueCommand(c, record, session, current, null);
    }

    private Mono<Status> continueCommand(Conversation c, CommandRecord record,
                                         ToolManagementAccess.Session session, ExecutionContext current, Prepared sameSend) {
        var status = record.status();
        if (status.state() != State.PENDING || !newSends) return Mono.just(status);
        var original = record.command();
        return closeCommand(c, status.operationKey(), AI_DEADLINE_EXCEEDED.name(), true, null).flatMap(latest -> {
            if (latest.status().state() != State.PENDING) return Mono.just(latest.status());
            // 仅复用同一次登记的不可变输入，提交仍为固定身份重新准备当前权限并走原子受理。
            if (sameSend != null) {
                return sameSend.submit().get().then(find(c, status.operationKey())).map(CommandRecord::status);
            }
            return authorization.prepare(current, SEND_SCOPES, true, trusted -> {
                require(Objects.equals(original.releaseRef(), trusted.releaseRef()), AI_CONFIGURATION_NOT_AVAILABLE);
                var intent = original.plan().intent();
                var fixed = new ExecutionContext(original.executionId(), trusted.traceId(), trusted.authorization(),
                        original.deadline(), null, null, original.releaseRef(), original.downstreamKey());
                var prepared = authorization.prepare(fixed, SEND_SCOPES, true, refreshed ->
                        prepare(intent, original.plan().settings(), session, refreshed, original.turnId(), false, original.plan()));
                return prepared.flatMap(plan -> {
                    // S1 pending plans lack the resource and candidate evidence required by this version.
                    require(original.plan().equals(plan.plan()), AI_VERSION_CONFLICT);
                    return authorization.prepare(fixed, SEND_SCOPES, true, refreshed -> plan.submit().get())
                            .then(find(c, status.operationKey())).map(CommandRecord::status);
                });
            }).onErrorResume(error -> {
                String reason = rejection(error);
                if (reason != null)
                    return closeCommand(c, status.operationKey(), reason, false, null).map(CommandRecord::status);
                return find(c, status.operationKey()).map(CommandRecord::status)
                        .filter(actual -> actual.state() != State.PENDING).switchIfEmpty(Mono.error(error));
            });
        });
    }

    private record Prepared(Plan plan, Materials previewMaterials, java.time.Instant snapshotExpiry,
                            boolean requiresImageConfirmation,
                            Supplier<Mono<AcceptedExecution>> submit, String originalTurnId) {
        private Prepared(Plan plan, Materials previewMaterials, Instant snapshotExpiry, boolean requiresImageConfirmation,
                         Supplier<Mono<AcceptedExecution>> submit) {
            this(plan, previewMaterials, snapshotExpiry, requiresImageConfirmation, submit, null);
        }
    }

    private static String preparationBudget(Intent intent, Settings settings) {
        return !intent.imageGeneration() && settings.assistant() == null && settings.tools().isEmpty()
                && intent.resources().isEmpty() && !intent.hasImages() && intent.rewriteSource() == null
                ? intent.modelBudgetRef() : null;
    }

    private Mono<Prepared> prepare(Intent intent, Settings settings, ToolManagementAccess.Session session,
                                   ExecutionContext current, String turnId, boolean preview, Plan fixedPlan) {
        if (intent.imageGeneration()) {
            return imageGeneration(intent, settings, current, turnId);
        }
        return policies.current(current).map(policy -> policy.intersect(ExecutionPolicies.from(limits))).flatMap(policy -> {
            Function<AiEntitlement, Mono<Prepared>> quoteModel = entitlement ->
                    catalog.rate(entitlement.binding().rate(), current).zipWith(egressRevision(entitlement.connection())).flatMap(quote -> {
                        var rate = quote.getT1();
                        Money maximum = GenerationPricing.amount(rate, intent.maxInputTokens(), intent.generation().maxOutputTokens());
                        var limit = new ExecutionOptions.SpendLimit(ExecutionOptions.SpendLimit.destination(entitlement.binding(), entitlement.connection()),
                                CanonicalJson.digest(policy), quote.getT2(), rate.definition(), maximum);
                        String scope = CanonicalJson.digest(CanonicalJson.fields("model", intent.binding(), "capability", intent.capability(),
                                "destination", limit.destinationDigest(), "rate", rate, "release", current.releaseRef(),
                                "policy", policy, "egressRevision", quote.getT2(), "modelBudget", intent.modelBudgetRef(), "settings", settings,
                                "toolLimits", settings.tools().isEmpty() ? null : intent.toolLimits(),
                                "toolBudgets", settings.tools().isEmpty() ? java.util.Map.of() : intent.toolBudgetRefs(),
                                "thinkingEffort", intent.generation().thinkingEffort(), "historyPolicy", "recent-v1"));
                        if (intent.generation().thinkingEffort() != null)
                            require(settings.tools().isEmpty()
                                            ? configured(gateways).supportsThinking(entitlement.binding(), entitlement.connection(), intent.generation(), false)
                                            : configured(tools).supportsThinking(entitlement.binding(), entitlement.connection(), intent.generation()),
                                    AI_CHAT_SELECTION_NOT_SUPPORTED);
                        if (settings.tools().isEmpty()) {
                            if (intent.hasImages()) {
                                require(configured(gateways).supportsImageChat(entitlement.binding(), entitlement.connection()),
                                        AI_UNSUPPORTED_CAPABILITY);
                            }
                            require(!Boolean.TRUE.equals(intent.readOnlyTools()), AI_CHAT_SELECTION_NOT_SUPPORTED);
                            require(configured(gateways).supportsTextChat(entitlement.binding(), entitlement.connection()), AI_UNSUPPORTED_CAPABILITY);
                            return text(intent, settings, current, turnId, entitlement.binding(), limit, scope, policy.maxOutputBytes(), preview, fixedPlan);
                        }
                        require(intent.content().isEmpty() && intent.resources().isEmpty()
                                && intent.rewriteSource() == null, AI_CONTEXT_SELECTION_NOT_SUPPORTED);
                        require(intent.toolLimits() != null
                                && intent.toolLimits().timeout().compareTo(policy.maximumTimeout()) <= 0, AI_EXECUTION_LIMIT_EXCEEDED);
                        return run(intent, settings, session, current, turnId, limit, scope, policy.maxOutputBytes());
                    });
            var budget = preparationBudget(intent, settings);
            if (budget != null && budget.equals(current.budgetRef())) {
                // 报价、命令组装和资格检查使用同一个预算上下文及本次准备的模型证明。
                return entitlements.withResolved(intent.binding(), intent.capability(), current, quoteModel);
            }
            return entitlements.resolve(intent.binding(), intent.capability(), current).flatMap(quoteModel);
        }).switchIfEmpty(Mono.error(new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE)));
    }

    private Mono<Prepared> imageGeneration(Intent intent, Settings settings, ExecutionContext current, String turnId) {
        require(media != null, AI_UNSUPPORTED_CAPABILITY);
        if (intent.regeneratesImage()) {
            return media.original(intent, current).switchIfEmpty(Mono.error(new AdmissionException(AI_CHAT_SELECTION_NOT_SUPPORTED)))
                    .flatMap(original -> quoteImage(intent, settings, current, original.conversation().turnId(), original));
        }
        return quoteImage(intent, settings, current, turnId, null);
    }

    private Mono<Prepared> quoteImage(Intent intent, Settings settings, ExecutionContext current, String turnId,
                                      com.arte.ai.pojo.execution.Invocation original) {
        String accountRef = original == null ? intent.modelBudgetRef() : original.request().context().budgetRef();
        return entitlements.resolve(original == null ? intent.binding() : original.request().binding(),
                original == null ? intent.capability() : original.request().capability(), current).flatMap(entitlement -> {
            require(media.supports(entitlement.binding(), entitlement.connection()), AI_UNSUPPORTED_CAPABILITY);
            return catalog.rate(entitlement.binding().rate(), current).flatMap(rate -> {
                require(rate.image() != null && ((rate.image().perImage() != null) == "qwen".equals(entitlement.connection().providerId())),
                        AI_RATE_MISMATCH);
                Money maximum = rate.image().maximum();
                return egressRevision(entitlement.connection()).flatMap(revision ->
                        budgets.account(ExecutionOwners.from(current), accountRef)
                                .switchIfEmpty(Mono.error(new AdmissionException(AI_BUDGET_NOT_AVAILABLE))).map(account -> {
                                    require(account.rateVersion().equals(rate.definition()) && account.limit().currency().equals(maximum.currency()), AI_RATE_MISMATCH);
                                    require(account.available().compareTo(maximum.amount()) >= 0, AI_INSUFFICIENT_BUDGET);
                                    String policy = CanonicalJson.digest(CanonicalJson.fields("media", "image-v1", "executionSeconds", 3600));
                                    ExecutionOptions.SpendLimit spend = new ExecutionOptions.SpendLimit(
                                            ExecutionOptions.SpendLimit.destination(entitlement.binding(), entitlement.connection()),
                                            policy, revision, rate.definition(), maximum);
                                    Plan plan = new Plan(intent, settings, AcceptedExecution.Kind.INVOCATION,
                                            original == null ? CanonicalJson.digest(intent.mediaRequest()) : CanonicalJson.digest(CanonicalJson.fields(
                                                    "input", original.request().input(), "id", intent.originalInvocationId(), "version", original.version())),
                                            CanonicalJson.digest(CanonicalJson.fields("spend", spend, "rate", rate)),
                                            List.of(maximum), List.of(accountRef), 0, null, List.of(), null);
                                    return new Prepared(plan, null, current.deadline(), true,
                                            () -> media.accept(intent, turnId, current, entitlement.connection().providerId(), spend, original),
                                            original == null ? null : turnId);
                                }));
            });
        });
    }

    private Mono<Long> egressRevision(com.arte.ai.pojo.control.ConnectionDefinition connection) {
        if (egress == null) return Mono.just(0L);
        return egress.requireAllowedRevision(connection.endpoint(), persistenceScheduler,
                () -> new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE), () -> new AdmissionException(AI_VERSION_CONFLICT));
    }

    private Mono<Prepared> text(Intent intent, Settings settings, ExecutionContext current, String turnId,
                                ResolvedBinding model, ExecutionOptions.SpendLimit limit,
                                String scope, long maxOutputBytes, boolean preview, Plan fixedPlan) {
        var context = new ExecutionContext(current.executionId(), current.traceId(), current.authorization(), current.deadline(),
                null, intent.modelBudgetRef(), current.releaseRef(), current.idempotencyKey());
        boolean sharesPreparation = context.equals(current);
        require(intent.maxInputTokens() <= model.contextWindowTokens() - intent.generation().maxOutputTokens(),
                AI_CONTEXT_CAPACITY_EXCEEDED);
        var budget = new ContextBudget(model.contextWindowTokens(), intent.maxInputTokens(), intent.generation().maxOutputTokens(), 0);
        var timeout = Duration.ofSeconds(intent.timeoutSeconds());
        var end = clock.instant().plus(timeout);
        var options = new ExecutionOptions(context.deadline().isBefore(end) ? context.deadline() : end,
                1, maxOutputBytes, 0, 0, timeout, limit);
        var resources = authorization.resourceContexts();
        var dynamic = intent.resources().stream().filter(resources::discoversMaterials).toList();
        return com.arte.ai.application.context.ChatMaterialPreparation.within(intent.conversationId(), intent.binding(), intent.capability(),
                intent.resources(), intent.conversationVersion(), historyMode(intent),
                budgets.account(ExecutionOwners.from(current), intent.modelBudgetRef())
                .switchIfEmpty(Mono.error(new AdmissionException(AI_BUDGET_NOT_AVAILABLE))).flatMap(account -> {
                    require(account.rateVersion().equals(limit.rate()) && account.limit().currency().equals(limit.maximum().currency()), AI_RATE_MISMATCH);
                    require(account.available().compareTo(limit.maximum().amount()) >= 0, AI_INSUFFICIENT_BUDGET);
                    Function<ExecutionContext, Mono<Prepared>> assemble = trusted ->
                            Mono.defer(() -> {
                                if (dynamic.isEmpty()) return resources.pin(intent.resources(), trusted);
                                if (preview) return resources.prepare(intent.resources(), intent.text(), trusted);
                                return Mono.just(fixedPlan.materials().resolved());
                            }).flatMap(refs ->
                                    content(intent, trusted).flatMap(parts -> {
                                        ChatMessage message = new ChatMessage(turnId, ChatMessage.Role.USER, parts, List.of(), null);
                                        ContextRequest selection = new ContextRequest(List.of(message), null, List.of(), refs, null, budget, historyMode(intent), intent.rewriteSource());
                                        EntryRequests.Chat request = new EntryRequests.Chat(intent.conversationId(), intent.conversationVersion(), null, null,
                                                selection, intent.capability(), intent.binding(), intent.generation(), options);
                                        Function<InvocationSubmission<GenerationRequest>, Mono<Prepared>> qualify = submission -> {
                                            for (var material : dynamic) {
                                                if (resources.mayOmitDiscovery(material)) continue;
                                                require(submission.snapshot().fragments().stream().anyMatch(fragment -> {
                                                    var ref = fragment.source().resource();
                                                    return material.resourceType().equals(ref.resourceType())
                                                            && material.resourceId().equals(ref.resourceId())
                                                            && material.version().equals(ref.version());
                                                }), AI_CONTEXT_CAPACITY_EXCEEDED);
                                            }
                                            for (ResourceVersionRef ref : refs) {
                                                if (com.arte.ai.pojo.context.ResourceSelection.CHAT_DOCUMENT.equals(ref.resourceType())) {
                                                    require(submission.snapshot().fragments().stream().anyMatch(fragment ->
                                                            ref.equals(fragment.source().resource())), AI_CONTEXT_CAPACITY_EXCEEDED);
                                                }
                                            }
                                            ChatLineage lineage = submission.snapshot().lineage();
                                            require(intent.generation().thinkingEffort() == null || lineage != null && !lineage.unknown(),
                                                    AI_CHAT_SELECTION_NOT_SUPPORTED);
                                            AiAdmissionAuthorizationGuard.Check check = new AiAdmissionAuthorizationGuard.Check(submission.request(), model, submission.snapshot(),
                                                    null, AiAdmissionAuthorizationGuard.Boundary.ADMISSION);
                                            VisionInput vision = submission.request().input().vision();
                                            String configuration = vision == null ? CanonicalJson.digest(CanonicalJson.fields("limit", limit, "scope", scope))
                                                    : CanonicalJson.digest(CanonicalJson.fields("limit", limit, "scope", scope, "vision", vision));
                                            Supplier<Mono<AcceptedExecution>> submit = () -> {
                                                var fixed = submission.request().context();
                                                Function<ExecutionContext, Mono<AcceptedExecution>> accept = ignored -> coordinator.submit(submission);
                                                if (reactiveChatStore != null && !preview && sharesPreparation
                                                        && preparationBudget(intent, settings) != null && vision == null
                                                        && !submission.snapshot().hasSystemMessage() && submission.snapshot().sources().isEmpty()) {
                                                    // 主库只读准备结束后才进入受理，写事务内仍复核当前资格。
                                                    return authorization.preparePreview(fixed, SEND_SCOPES, accept);
                                                }
                                                return authorization.prepare(fixed, SEND_SCOPES, true, accept);
                                            };
                                            return guard.authorize(check)
                                                    .then(authorization.resourceContexts().verifyForAdmission(submission.snapshot(), trusted))
                                                    .thenReturn(prepared(intent, settings, AcceptedExecution.Kind.INVOCATION, submission.snapshot(),
                                                            configuration, List.of(limit.maximum()), List.of(intent.modelBudgetRef()),
                                                            scope, refs, vision, submit));
                                        };
                                        var command = Mono.defer(() -> chat.prepareCommand(request, trusted, turnId, settings.assistant()).flatMap(qualify));
                                        if (!sharesPreparation && settings.assistant() == null && refs.isEmpty() && !intent.hasImages()
                                                && intent.rewriteSource() == null) {
                                            // 绑定和后续校验共享预算上下文的模型资格。正式写事务仍重新授权。
                                            return entitlements.withResolved(intent.binding(), intent.capability(), trusted, ignored -> command);
                                        }
                                        return command;
                                    }));
                    if (sharesPreparation) return assemble.apply(current);
                    return preview ? authorization.preparePreview(context, SEND_SCOPES, assemble)
                            : authorization.prepare(context, SEND_SCOPES, true, assemble);
                }));
    }

    private Mono<Prepared> run(Intent intent, Settings settings, ToolManagementAccess.Session session, ExecutionContext current,
                               String turnId, ExecutionOptions.SpendLimit limit, String scope, long maxOutputBytes) {
        require(session != null, AI_CONFIGURATION_NOT_AVAILABLE);
        require(intent.toolLimits() != null, AI_CHAT_SELECTION_NOT_SUPPORTED);
        var service = configured(tools);
        var input = new ToolChatSubmission(intent.conversationId(), intent.conversationVersion(), intent.text(), intent.binding(),
                intent.capability(), intent.modelBudgetRef(), intent.maxInputTokens(), intent.generation(),
                settings.tools().stream().map(ref -> ref.id()).toList(), intent.toolLimits(), intent.runBudgets(), intent.toolBudgetRefs());
        return service.prepareCommand(input, session, current, settings, limit, historyMode(intent), Boolean.TRUE.equals(intent.readOnlyTools())).flatMap(snapshot ->
                Mono.fromRunnable(() -> {
                            ContextSnapshot history = snapshot.initialContext();
                            require(history.lineage() == null || history.lineage().images().isEmpty(), AI_CHAT_SELECTION_NOT_SUPPORTED);
                            require(history.messages().stream().flatMap(message -> message.content().stream())
                                    .noneMatch(ChatMessage.Artifact.class::isInstance), AI_CHAT_SELECTION_NOT_SUPPORTED);
                        }).then(guard.authorize(ToolChatAdmissionChecks.of(snapshot, current, maxOutputBytes, clock)))
                        .map(permit -> {
                            var plan = snapshot.budgetPlan();
                            var accounts = plan.selections().stream().map(s -> s.budgetRef()).filter(Objects::nonNull).distinct().toList();
                            var toolScope = CanonicalJson.digest(CanonicalJson.fields("scope", scope,
                                    "tools", ToolChatRunDigests.tools(snapshot.tools()), "selections", plan.selections()));
                            if (Boolean.TRUE.equals(intent.readOnlyTools()))
                                toolScope = CanonicalJson.digest(CanonicalJson.fields("scope", toolScope, "readOnly", true));
                            var configuration = CanonicalJson.digest(CanonicalJson.fields("modelLimit", limit,
                                    "toolScope", toolScope, "budgetPlan", plan));
                            return prepared(intent, settings, AcceptedExecution.Kind.RUN, snapshot.initialContext(),
                                    configuration, plan.limits(), accounts, toolScope, List.of(), null,
                                    () -> service.submitPrepared(input, snapshot, turnId, current));
                        }));
    }

    private static Prepared prepared(Intent intent, Settings settings, AcceptedExecution.Kind kind, ContextSnapshot snapshot,
                                     String configuration, List<Money> fees, List<String> accounts, String scope,
                                     List<ResourceVersionRef> resolved, VisionInput vision,
                                     Supplier<Mono<AcceptedExecution>> submit) {
        String digest = CanonicalJson.digest(CanonicalJson.fields("messages", TextInputs.semanticMessages(snapshot.messages()),
                "history", snapshot.history(), "fragments", snapshot.fragments(), "historySources", snapshot.historySources(),
                "assistant", snapshot.assistant(), "budget", snapshot.budget(), "truncations", snapshot.truncations(),
                "lineage", snapshot.lineage(), "resolved", resolved));
        var history = snapshot.history() == null ? List.<String>of() : snapshot.history().turnIds();
        var lineage = snapshot.lineage();
        var coverage = resolved.stream().map(ref -> {
            var fragment = snapshot.fragments().stream().filter(value -> ref.equals(value.source().resource())).findFirst().orElse(null);
            String id = CanonicalJson.digest(CanonicalJson.fields("resource", ref, "role", ContextSnapshot.Origin.USER_SELECTED));
            long omitted = snapshot.truncations().stream().filter(value -> id.equals(value.selectionId()))
                    .mapToLong(ContextSnapshot.Truncation::omittedCharacters).sum();
            var preview = fragment == null ? null : fragment.text().substring(0, fragment.text().offsetByCodePoints(0,
                    Math.min(512, fragment.text().codePointCount(0, fragment.text().length()))));
            return new MaterialCoverage(ref, fragment == null ? null : fragment.source().citationId(),
                    fragment == null ? 0 : fragment.text().length(), omitted, preview);
        }).toList();
        var materials = new Materials(resolved, snapshot.sources(), snapshot.truncations(), coverage, historyMode(intent),
                lineage == null ? 0 : lineage.excluded(), lineage == null || lineage.unknown(), intent.rewriteSource());
        var persistedMaterials = new Materials(resolved, snapshot.sources(), snapshot.truncations(),
                coverage.stream().map(value -> new MaterialCoverage(value.reference(), value.citationId(),
                        value.includedCharacters(), value.omittedCharacters(), null)).toList(),
                materials.historyMode(), materials.excludedHistory(), materials.historyEvidenceIncomplete(), materials.rewriteSource());
        boolean hasDocument = resolved.stream().anyMatch(ref ->
                com.arte.ai.pojo.context.ResourceSelection.CHAT_DOCUMENT.equals(ref.resourceType()));
        String reusable = vision == null && !hasDocument ? reusableScope(intent, snapshot, resolved, scope) : null;
        long imageTokens = vision == null ? 0 : vision.imageTokens();
        return new Prepared(new Plan(intent, settings, kind, digest, configuration, fees, accounts, Math.addExact(snapshot.inputTokens(), imageTokens),
                reusable, history, persistedMaterials), materials, snapshot.expiresAt(), vision != null, submit);
    }

    private static String reusableScope(Intent intent, ContextSnapshot snapshot,
                                        List<com.arte.core.pojo.reference.ResourceVersionRef> resolved, String scope) {
        var lineage = snapshot.lineage();
        if (scope == null || intent.rewriteSource() != null || historyMode(intent) != ContextRequest.HistoryMode.DEFAULT
                || lineage == null || lineage.unknown() || lineage.truncated() || !snapshot.truncations().isEmpty()) {
            return null;
        }
        var sources = snapshot.sources().stream().map(source -> source.resource()).distinct()
                .sorted(java.util.Comparator.comparing(CanonicalJson::encode)).toList();
        if (resolved.isEmpty() && sources.isEmpty() && !lineage.toolRestricted()) return scope;
        return CanonicalJson.digest(CanonicalJson.fields("scope", scope, "resolved", resolved,
                "sources", sources, "toolOutcomes", lineage.tools(), "toolRestricted", lineage.toolRestricted()));
    }

    private static ContextRequest.HistoryMode historyMode(Intent intent) {
        return intent.historyMode() == null ? ContextRequest.HistoryMode.DEFAULT : intent.historyMode();
    }

    private static Status original(CommandRecord record, String digest) {
        require(record.command().requestDigest().equals(digest), AI_IDEMPOTENCY_CONFLICT);
        return record.status();
    }

    private static String requestDigest(Intent intent, String confirmation, Confirmation mode) {
        com.arte.ai.common.validation.ContractChecks.id(confirmation, "confirmation");
        return CanonicalJson.digest(CanonicalJson.fields("intent", intent, "confirmation", confirmation, "mode", mode));
    }

    private static String rejection(Throwable error) {
        if (error instanceof AdmissionException rejected && DEFINITIVE_REJECTIONS.contains(rejected.getResultCode()))
            return rejected.getResultCode().name();
        if (error instanceof AccessDeniedException) return "ACCESS_DENIED";
        return null;
    }

    private static <T> T configured(ObjectProvider<T> provider) {
        var component = provider.getIfAvailable();
        require(component != null, AI_CONFIGURATION_NOT_AVAILABLE);
        return component;
    }

    private static void require(boolean condition, ResultCodeEnum code) {
        if (!condition) throw new AdmissionException(code);
    }
}
