package com.arte.article.application;

import com.arte.ainew.api.context.ContextService;
import com.arte.ainew.api.control.BindingManager;
import com.arte.ainew.api.conversation.ConversationService;
import com.arte.ainew.api.entry.*;
import com.arte.ainew.api.execution.ExecutionControl;
import com.arte.ainew.api.execution.ExecutionEventService;
import com.arte.ainew.application.entry.ChatCommandService;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.pojo.context.ContextRequest;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.conversation.ConversationList;
import com.arte.ainew.pojo.entry.EntryRequests;
import com.arte.ainew.pojo.execution.ExecutionOptions;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationResult;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.generation.ModelResult;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.ainew.spi.auth.ToolManagementAccess;
import com.arte.article.contract.ArticleAi.*;
import com.arte.article.contract.ArticleChatDirectory;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAiStore;
import com.arte.article.infrastructure.ArticleAiStore.Plan;
import com.arte.article.infrastructure.ArticleAiStore.Prepared;
import com.arte.article.infrastructure.ArticleAiStore.Row;
import com.arte.article.infrastructure.ArticleAiStore.TemplateSource;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.pojo.value.StructuredValue;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.utils.ContentDigests;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 发起文章 AI 调用、恢复原操作并读取写作提案。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
public final class ArticleAiService {

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(12);
    private static final DefinitionRef EXPLAIN_SELECTED_TEXT = new DefinitionRef("action", "explain", "2");

    private final ArticleAiStore operations;
    private final ArticleJdbcStore articles;
    private final ArticleWritingService writing;
    private final ArticleCollectionService collections;
    private final ArticleGovernanceService governance;
    private final AuthorizationService authorization;
    private final WorkspaceWriteGuard guard;
    private final JdbcTransactionRunner tx;
    private final ArticleAiExecutionContext contexts;
    private final ConversationService conversations;
    private final ChatService chat;
    private final AiActionService actions;
    private final BindingManager bindings;
    private final ExecutionReceiptService receipts;
    private final ExecutionControl execution;
    private final ExecutionEventService events;
    private final ContextService snapshots;
    private final NewAiProperties properties;
    private final Clock clock;
    private PreparedActionService preparedActions;
    private ArticleAiContextAdapter templateSources;
    private final ReactiveOperations reactiveOperations;

    /**
     * 文章 AI 操作登记、回执关联及读取使用的响应式存储入口。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 03:48 ✾
     */
    public interface ReactiveOperations {
        Mono<Row> find(TrustedActor actor, Target target, String key);

        Mono<Row> invocation(TrustedActor actor, Target target, String invocation);

        Mono<List<Row>> recent(TrustedActor actor, Target target);

        Mono<Row> registerPrepared(TrustedActor actor, Submit request, String key, String digest);

        Mono<Row> register(TrustedActor actor, String key, String digest, Plan plan);

        Mono<Operation> associate(TrustedActor actor, Row row, AcceptedExecution accepted);

        Mono<Void> savePreparation(TrustedActor actor, Plan plan, boolean requireEdit);

        Mono<Void> requirePreparationBase(TrustedActor actor, Plan plan);

        Mono<TemplateSource> saveTemplateSource(String sourceId, TemplateSource source, ExecutionContext context);

        Mono<TemplateSource> templateSource(TrustedActor actor, String sourceId);

        Mono<Void> requireRead(TrustedActor actor, Target target);

        Mono<Void> link(TrustedActor actor, Target target, String conversation);

        Mono<List<String>> conversationIds(TrustedActor actor, Target target);

        Mono<String> linkedArticle(TrustedActor actor, Scope scope, String conversation);

        Mono<String> articleTitle(TrustedActor actor, Target target);

        Mono<ConversationList.Page> publicPage(TrustedActor actor, ArticleChatDirectory.Page query);

        Mono<ConversationList.Window> publicWindow(TrustedActor actor, ArticleChatDirectory.Window query);

        Mono<SelectionInputs> selectionInputs(TrustedActor actor, Target target, Selection selection, String conversationId,
                                              CollectionInput collection, List<Reference> references, boolean includeGuidance, boolean personalGuidance);
    }

    /**
     * 文章 AI 选区计算所需的正文、固定资料摘要和写作约定。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 07:34 ✾
     */
    public record SelectionInputs(String canonical, List<ResourceVersionRef> references, String guidance) {
    }

    public ArticleAiService templateTrials(ArticleAiContextAdapter sources) {
        this.templateSources = Objects.requireNonNull(sources);
        return this;
    }

    public ArticleAiService preparedActions(PreparedActionService service) {
        if (reactiveOperations == null) operations.verifyActionPreparationSchema();
        this.preparedActions = Objects.requireNonNull(service);
        return this;
    }

    public Mono<List<TaskAvailability>> tasks(TrustedActor actor, Authentication auth, Target target) {
        return requireReadable(actor, target).then(Mono.defer(() -> {
            if (preparedActions == null) return Mono.just(List.of());
            return readContext(auth, target, false, current -> {
                sameActor(actor, current);
                return Flux.fromArray(Task.values()).concatMap(task -> preparedActions.activeTask(task.action().id(), current)
                        .map(value -> new TaskAvailability(task, value.action().enabledForUse(),
                                value.action().enabledForUse() ? null : "任务已停用，请在 AI 任务配置中启用。", value.action(),
                                task.editsRange() && value.values().getOrDefault("includeBefore", tools.jackson.databind.node.BooleanNode.FALSE).asBoolean(),
                                task.editsRange() && value.values().getOrDefault("includeAfter", tools.jackson.databind.node.BooleanNode.FALSE).asBoolean(),
                                task == Task.CONTINUE && templateSources != null))
                        .onErrorResume(AdmissionException.class, error -> error.getResultCode() == ResultCodeEnum.AI_VERSION_CONFLICT
                                ? Mono.just(new TaskAvailability(task, false, "生效版本需重新配置", null, false, false))
                                : Mono.error(error))).collectList();
            });
        }));
    }

    public Mono<TaskPreview> prepareTask(TrustedActor actor, Authentication auth, Submit request) {
        return Mono.defer(() -> {
            requireNewPreparation(request.task());
            if (request.prepareId() != null
                    || (request.task() == Task.TITLE || request.task() == Task.SUMMARIZE) && request.selection().base().draftId() != null
                    || !request.task().editsRange() && request.task() != Task.WRITE_AT_CURSOR && (request.selection().before() || request.selection().after())
                    || (request.task() == Task.REWRITE || request.task() == Task.TRANSLATE || request.task() == Task.WRITE_AT_CURSOR) && request.text().isBlank()
                    || request.generation().temperature() != null || request.generation().topP() != null
                    || !request.generation().stopSequences().isEmpty()
                    || Duration.ofSeconds(request.timeoutSeconds()).compareTo(properties.limits().maximumTimeout()) > 0) {
                throw new IllegalArgumentException("Invalid prepared article task");
            }
            return selections(actor, request, true).flatMap(fixed -> {
                String guidance = fixed.guidance();
                var nodes = JsonNodeFactory.instance;
                String instruction = guidance == null || guidance.isBlank() ? request.text()
                        : String.join("\n", guidance, request.text()).strip();
                var overrides = (request.task().editsRange() || request.task() == Task.WRITE_AT_CURSOR) ? Map.<String, tools.jackson.databind.JsonNode>of(
                        "includeBefore", nodes.booleanNode(request.selection().before()), "includeAfter", nodes.booleanNode(request.selection().after())) : Map.<String, tools.jackson.databind.JsonNode>of();
                var intent = new PreparedActionService.Intent(request.task().action().id(), fixed.target(), fixed.before(), fixed.after(), fixed.references(),
                        overrides, instruction, request.capability(), request.binding(), request.maxInputTokens(), request.generation().maxOutputTokens());
                return contexts.prepare(auth, request.target(), ArticleAiExecutionContext.Operation.ACTION, Duration.ofSeconds(request.timeoutSeconds()),
                        request.budgetRef(), properties.releaseRef(), null, current -> {
                            sameActor(actor, current);
                            return preparedActions.prepare(intent, current).flatMap(preview -> {
                                var prepared = new Prepared(preview.prepareId(), preview.expiresAt(), preview.action(), preview.contentDigest());
                                var plan = new Plan(request.withPrepareId(preview.prepareId()), fixed.target(), fixed.references(),
                                        preview.contentDigest(), current.executionId(), current.deadline(), guidance, prepared);
                                return savePreparation(actor, plan, request.task().insertsAtCursor())
                                        .thenReturn(new TaskPreview(request.selection(), preview));
                            });
                        });
            });
        });
    }

    public record TemplateSourceRequest(String entryId, Target target, Selection selection, List<Reference> references) {
        public TemplateSourceRequest {
            if (!"continue".equals(entryId) || target == null || selection == null || selection.material() != Material.RANGE)
                throw new ArticleFailure(STALE_ANCHOR);
            references = references == null ? List.of() : ContractChecks.list(references, "references", 0, 8);
            ContractChecks.unique(references, "references");
        }
    }

    public record TrialSourceView(String sourceId, Scope scope, String title, Selection selection, Instant expiresAt) {
    }

    public record PrepareTemplateTrial(String sourceId, ActionTemplateTrial.Options options) {
    }

    public Mono<TrialSourceView> templateTrialSource(TrustedActor actor, Authentication auth, TemplateSourceRequest body) {
        requireTemplateTrials();
        var selected = reactiveOperations == null
                ? database(() -> selections(actor, body.target(), body.selection(), null, null, body.references(), Task.CONTINUE, true))
                : reactiveOperations.selectionInputs(actor, body.target(), body.selection(), null, null, body.references(), false, false)
                        .map(input -> selection(body.target(), body.selection(), Task.CONTINUE, true, input));
        return selected
                .flatMap(fixed -> contexts.prepare(auth, body.target(), ArticleAiExecutionContext.Operation.ACTION,
                        READ_TIMEOUT, null, properties.releaseRef(), null, current -> {
                            sameActor(actor, current);
                            var now = clock.instant();
                            var id = UUID.randomUUID().toString();
                            var source = new TemplateSource(body.target(), body.selection(), fixed.target(), fixed.before(),
                                    fixed.after(), fixed.references(), null, now.plus(Duration.ofMinutes(5)));
                            var saved = reactiveOperations == null ? database(() -> tx.required(() -> {
                                var title = articles.revision(body.target(), body.selection().base().revisionNo())
                                        .orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view().summary().title();
                                var finalized = source.withTitle(title);
                                templateSources.requireInCurrentTransaction(finalized.fixedReferences(), Purpose.PREPARE, current);
                                operations.saveTemplateSource(subject(actor), id, finalized, now);
                                return finalized;
                            })) : reactiveOperations.saveTemplateSource(id, source, current);
                            return saved.map(result -> new TrialSourceView(id, body.target().scope(), result.title(), body.selection(), result.expiresAt()));
                        }));
    }

    public Mono<ActionTemplateTrial.Comparison> prepareTemplateTrial(TrustedActor actor, Authentication auth, PrepareTemplateTrial body) {
        requireTemplateTrials();
        ContractChecks.id(body.sourceId(), "sourceId");
        var options = Objects.requireNonNull(body.options());
        if (options.timeoutSeconds() < 1 || Duration.ofSeconds(options.timeoutSeconds()).compareTo(properties.limits().maximumTimeout()) > 0)
            throw new IllegalArgumentException("Invalid trial timeout");
        var sourceLookup = reactiveOperations == null
                ? database(() -> operations.templateSource(subject(actor), body.sourceId(), clock.instant()).orElse(null))
                : reactiveOperations.templateSource(actor, body.sourceId());
        return sourceLookup.switchIfEmpty(Mono.error(() -> new ArticleFailure(AI_OPERATION_EXPIRED)))
                .flatMap(source -> contexts.prepare(auth, source.target(), ArticleAiExecutionContext.Operation.ACTION,
                        Duration.ofSeconds(options.timeoutSeconds()), options.budgetRef(), properties.releaseRef(), null, current -> {
                            sameActor(actor, current);
                            var nodes = JsonNodeFactory.instance;
                            var intent = new PreparedActionService.Intent("continue", source.selected(), source.before(), source.after(),
                                    source.references(), Map.of("includeBefore", nodes.booleanNode(source.selection().before()),
                                    "includeAfter", nodes.booleanNode(source.selection().after())), options.instruction(),
                                    options.capability(), options.binding(), options.maxInputTokens(), options.maxOutputTokens());
                            return templateSources.authorize(source.fixedReferences(), Purpose.PREPARE, current)
                                    .then(preparedActions.prepareTemplateTrial(intent, options.variant(), options.compareWithDefault(), source.expiresAt(), current))
                                    .map(value -> value.withSource(new ActionTemplateTrial.Source("ARTICLE", source.title(),
                                            source.selection().base().draftId() == null ? source.selected().version()
                                                    : "草稿 " + source.selected().draftRevision(),
                                            source.selection().range().from() + "–" + source.selection().range().to())));
                        }));
    }

    private void requireTemplateTrials() {
        if (templateSources == null || preparedActions == null) throw new ArticleFailure(CAPABILITY_NOT_READY);
    }

    public Mono<TaskPreview> prepareRepeat(TrustedActor actor, Authentication auth, Target target, String invocationId) {
        return findInvocation(actor, target, invocationId).filter(row -> row.plan().prepared() != null)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(row -> {
                    var plan = row.plan();
                    requireNewPreparation(plan.request().task());
                    if (reactiveOperations != null) return reactiveOperations.requirePreparationBase(actor, plan).thenReturn(plan);
                    return database(() -> {
                        requireBase(actor, plan, false);
                        return plan;
                    });
                }).flatMap(original -> contexts.prepare(auth, target, ArticleAiExecutionContext.Operation.AUTOMATION,
                Duration.ofSeconds(original.request().timeoutSeconds()), original.request().budgetRef(),
                properties.releaseRef(), null, current -> {
                    sameActor(actor, current);
                    return preparedActions.prepareRepeat(invocationId, current).flatMap(preview -> {
                        var request = original.request().withPrepareId(preview.prepareId());
                        var prepared = new Prepared(preview.prepareId(), preview.expiresAt(), preview.action(), preview.contentDigest());
                        var plan = new Plan(request, original.target(), original.references(), preview.contentDigest(),
                                current.executionId(), current.deadline(), original.writingGuidance(), prepared);
                        return savePreparation(actor, plan, false).thenReturn(new TaskPreview(request.selection(), preview, request));
                    });
                }));
    }

    private Mono<Void> savePreparation(TrustedActor actor, Plan plan, boolean requireEdit) {
        if (reactiveOperations != null) return reactiveOperations.savePreparation(actor, plan, requireEdit);
        var request = plan.request();
        var access = requireEdit ? taskAccess(request) : List.of(read(request.target()));
        return database(() -> tx.required(() -> guard.inCurrentTransaction(actor, access, () -> {
            requireBase(actor, plan, true);
            operations.savePreparation(subject(actor), plan, clock.instant());
            return Boolean.TRUE;
        }))).then();
    }

    private String guidance(TrustedActor actor, Submit request) {
        boolean personal = Boolean.TRUE.equals(request.usePreferences());
        if (governance == null && personal) throw new ArticleFailure(CAPABILITY_NOT_READY);
        return governance == null ? null : governance.guidance(actor, request.target().scope(), personal);
    }

    private void requirePreparedActions() {
        if (preparedActions == null) throw new ArticleFailure(CAPABILITY_NOT_READY);
    }

    private void requireNewPreparation(Task task) {
        requirePreparedActions();
        if (task == null || !task.supportsPreparation()) throw new ArticleFailure(CAPABILITY_NOT_READY);
    }

    private void requireBase(TrustedActor actor, Plan plan, boolean current) {
        Submit request = plan.request();
        String canonical = base(actor, request.target(), request.selection().base(), current);
        if (!plan.target().contentDigest().equals(ContentDigests.sha256(canonical)))
            throw new ArticleFailure(STALE_ANCHOR);
    }

    public ArticleAiService(ArticleAiStore operations, ArticleJdbcStore articles, ArticleWritingService writing,
                            AuthorizationService authorization, WorkspaceWriteGuard guard, JdbcTransactionRunner tx,
                            ArticleAiExecutionContext contexts, ConversationService conversations, ChatService chat, AiActionService actions,
                            BindingManager bindings, ExecutionReceiptService receipts, ExecutionControl execution,
                            ExecutionEventService events, ContextService snapshots, NewAiProperties properties, Clock clock,
                            ArticleCollectionService collections) {
        this(operations, articles, writing, authorization, guard, tx, contexts, conversations, chat, actions, bindings,
                receipts, execution, events, snapshots, properties, clock, collections, null);
    }

    public ArticleAiService(ArticleAiStore operations, ArticleJdbcStore articles, ArticleWritingService writing,
                            AuthorizationService authorization, WorkspaceWriteGuard guard, JdbcTransactionRunner tx,
                            ArticleAiExecutionContext contexts, ConversationService conversations, ChatService chat, AiActionService actions,
                            BindingManager bindings, ExecutionReceiptService receipts, ExecutionControl execution,
                            ExecutionEventService events, ContextService snapshots, NewAiProperties properties, Clock clock,
                            ArticleCollectionService collections, ArticleGovernanceService governance) {
        this(operations, articles, writing, authorization, guard, tx, contexts, conversations, chat, actions, bindings,
                receipts, execution, events, snapshots, properties, clock, collections, governance, null);
    }

    public ArticleAiService(ReactiveOperations operations, ArticleAiExecutionContext contexts,
                            ConversationService conversations, ChatService chat, AiActionService actions, BindingManager bindings,
                            ExecutionReceiptService receipts, ExecutionControl execution, ExecutionEventService events,
                            ContextService snapshots, NewAiProperties properties, Clock clock) {
        this(null, null, null, null, null, null, contexts, conversations, chat, actions, bindings, receipts, execution,
                events, snapshots, properties, clock, null, null, Objects.requireNonNull(operations));
    }

    private ArticleAiService(ArticleAiStore operations, ArticleJdbcStore articles, ArticleWritingService writing,
                             AuthorizationService authorization, WorkspaceWriteGuard guard, JdbcTransactionRunner tx,
                             ArticleAiExecutionContext contexts, ConversationService conversations, ChatService chat, AiActionService actions,
                             BindingManager bindings, ExecutionReceiptService receipts, ExecutionControl execution,
                             ExecutionEventService events, ContextService snapshots, NewAiProperties properties, Clock clock,
                             ArticleCollectionService collections, ArticleGovernanceService governance, ReactiveOperations reactiveOperations) {
        this.operations = operations;
        this.articles = articles;
        this.writing = writing;
        this.collections = collections;
        this.governance = governance;
        this.authorization = authorization;
        this.guard = guard;
        this.tx = tx;
        this.contexts = contexts;
        this.conversations = conversations;
        this.chat = chat;
        this.actions = actions;
        this.bindings = bindings;
        this.receipts = receipts;
        this.execution = execution;
        this.events = events;
        this.snapshots = snapshots;
        this.properties = properties;
        this.clock = clock;
        this.reactiveOperations = reactiveOperations;
    }

    public Mono<ConversationLink> createConversation(TrustedActor actor, Authentication auth, CreateConversation request, String key) {
        ContractChecks.id(key, "operationKey");
        Target target = request.target();
        String aiKey = ContentDigests.key("article-conversation", target.articleId(), key);
        return requireReadable(actor, target).then(contexts.prepare(auth, target, ArticleAiExecutionContext.Operation.CHAT,
                READ_TIMEOUT, null, properties.releaseRef(), aiKey, current ->
                        conversations.create("文章会话", request.chatProfile(), List.of(), current).flatMap(conversation -> {
                            sameActor(actor, current);
                            var directoryLink = reactiveOperations == null ? database(() -> tx.required(() ->
                                    guard.inCurrentTransaction(actor, List.of(read(target)), () -> {
                                        operations.link(subject(actor), target, conversation.conversationId(), clock.instant());
                                        return Boolean.TRUE;
                                    }))).then() : reactiveOperations.link(actor, target, conversation.conversationId());
                            return directoryLink.thenReturn(new ConversationLink(conversation.conversationId(), target, conversation.title(), conversation.chatProfile()));
                        })));
    }

    public Mono<ConversationLink> createPublicConversation(TrustedActor actor, Authentication auth,
                                                           ArticleChatDirectory.Create request, String key, ChatCommandService commands, ToolManagementAccess.Session session) {
        ContractChecks.id(key, "operationKey");
        Target target = request.target();
        String aiKey = ContentDigests.key("article-public-conversation", target.articleId(), key);
        return requireReadable(actor, target).then(contexts.prepare(auth, target, ArticleAiExecutionContext.Operation.CHAT,
                READ_TIMEOUT, null, properties.releaseRef(), aiKey, current -> {
                    sameActor(actor, current);
                    String digest = CanonicalJson.digest(request);
                    if (reactiveOperations != null) {
                        if (!commands.supportsReactiveLinkedCreation()) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
                        return commands.createLinkedReactive(request.title(), digest, request.settings(), session, current,
                                        conversation -> reactiveOperations.link(actor, target, conversation.conversationId()))
                                .map(conversation -> new ConversationLink(conversation.conversationId(), target, conversation.title(), null));
                    }
                    return commands.createLinked(request.title(), digest, request.settings(), session, current,
                            conversation -> {
                                operations.requireConversationTransaction();
                                guard.inCurrentTransaction(actor, List.of(read(target)), () -> {
                                    operations.link(subject(actor), target, conversation.conversationId(), clock.instant());
                                    return Boolean.TRUE;
                                });
                            }).map(conversation -> new ConversationLink(conversation.conversationId(), target, conversation.title(), null));
                }));
    }

    public Mono<ConversationList.Window> publicWindow(TrustedActor actor, Authentication auth, ArticleChatDirectory.Window query) {
        return directory(actor, auth, query.target(), () -> reactiveOperations == null
                ? legacyDirectory(actor, query.target(), () -> operations.publicWindow(subject(actor), query))
                : reactiveOperations.publicWindow(actor, query));
    }

    public Mono<ConversationList.Page> publicPage(TrustedActor actor, Authentication auth, ArticleChatDirectory.Page query) {
        return directory(actor, auth, query.target(), () -> reactiveOperations == null
                ? legacyDirectory(actor, query.target(), () -> operations.publicPage(subject(actor), query))
                : reactiveOperations.publicPage(actor, query));
    }

    private <T> Mono<T> directory(TrustedActor actor, Authentication auth, Target target, Supplier<Mono<T>> query) {
        return readContext(auth, target, true, current -> {
            sameActor(actor, current);
            return query.get();
        });
    }

    private <T> Mono<T> legacyDirectory(TrustedActor actor, Target target, Supplier<T> query) {
        return database(() -> tx.readOnly(() -> {
            authorization.require(actor, read(target));
            return query.get();
        }));
    }

    public Mono<List<ConversationLink>> conversations(TrustedActor actor, Authentication auth, Target target) {
        var linked = reactiveOperations == null ? database(() -> {
            writing.get(actor, target);
            return operations.conversations(subject(actor), target);
        }) : reactiveOperations.conversationIds(actor, target);
        return linked.flatMap(ids -> readContext(auth, target, true, current -> {
            sameActor(actor, current);
            return Flux.fromIterable(ids).concatMap(id -> conversations.find(id, current)
                    .map(value -> new ConversationLink(id, target, value.title(), value.chatProfile()))
                    .onErrorResume(AdmissionException.class, error ->
                            error.getResultCode() == ResultCodeEnum.AI_CONVERSATION_NOT_FOUND ? Mono.empty() : Mono.error(error))).collectList();
        }));
    }

    public Mono<ConversationLink> origin(TrustedActor actor, Authentication auth, Scope scope, String id) {
        ContractChecks.id(id, "conversationId");
        var linked = reactiveOperations == null ? database(() -> operations.linkedArticle(subject(actor), scope, id, false).orElse(null))
                : reactiveOperations.linkedArticle(actor, scope, id);
        return linked.flatMap(articleId -> {
                    Target target = new Target(scope, articleId);
                    return readContext(auth, target, true, current -> {
                        sameActor(actor, current);
                        return conversations.find(id, current).flatMap(conversation -> {
                            var title = reactiveOperations == null ? database(() -> writing.get(actor, target).article().title())
                                    : reactiveOperations.articleTitle(actor, target);
                            return title.map(value -> new ConversationLink(id, target, value, conversation.chatProfile()));
                        });
                    });
                }).onErrorResume(ArticleFailure.class, error -> error.code() == NOT_FOUND || error.code() == ACCESS_DENIED
                        ? Mono.empty() : Mono.error(error));
    }

    private Mono<Void> requireReadable(TrustedActor actor, Target target) {
        return reactiveOperations == null ? database(() -> writing.get(actor, target)).then() : reactiveOperations.requireRead(actor, target);
    }

    public Mono<List<Operation>> recent(TrustedActor actor, Target target) {
        if (reactiveOperations != null) {
            return reactiveOperations.recent(actor, target).map(rows -> rows.stream().map(Row::view).toList());
        }
        return database(() -> {
            writing.get(actor, target);
            return operations.operations(subject(actor), target).stream().map(Row::view).toList();
        });
    }

    public Mono<Operation> submit(TrustedActor actor, Authentication auth, Submit request, String key) {
        ContractChecks.id(key, "operationKey");
        if (request.task() != null && request.task().insertsAtCursor() && request.prepareId() == null) {
            throw new ArticleFailure(CAPABILITY_NOT_READY);
        }
        if (Duration.ofSeconds(request.timeoutSeconds()).compareTo(properties.limits().maximumTimeout()) > 0) {
            throw new IllegalArgumentException("Invalid timeout");
        }
        String digest = CanonicalJson.digest(request);
        return findOperation(actor, request.target(), key).singleOptional().flatMap(existing -> {
            if (existing.isPresent()) {
                Row row = existing.get();
                if (!row.digest().equals(digest)) {
                    return Mono.error(new ArticleFailure(IDEMPOTENCY_CONFLICT));
                }
                return recover(actor, auth, request.target(), row).switchIfEmpty(Mono.defer(() -> dispatch(actor, auth, row)));
            }
            return request.prepareId() == null ? prepare(actor, auth, request, key, digest)
                    : registerPrepared(actor, request, key, digest)
                    .flatMap(row -> recover(actor, auth, request.target(), row).switchIfEmpty(Mono.defer(() -> dispatch(actor, auth, row))));
        });
    }

    private Mono<Row> registerPrepared(TrustedActor actor, Submit request, String key, String digest) {
        requireNewPreparation(request.task());
        if (reactiveOperations != null) return reactiveOperations.registerPrepared(actor, request, key, digest);
        return database(() -> tx.required(() -> guard.inCurrentTransaction(actor, taskAccess(request), () -> {
            var existing = operations.operation(subject(actor), request.target().scope(), key, true);
            if (existing.isPresent()) {
                if (!existing.get().digest().equals(digest)) throw new ArticleFailure(IDEMPOTENCY_CONFLICT);
                return existing.get();
            }
            var plan = operations.preparation(subject(actor), request.target(), request.prepareId())
                    .filter(value -> value.prepared().expiresAt().isAfter(clock.instant()))
                    .orElseThrow(() -> new ArticleFailure(AI_OPERATION_EXPIRED));
            if (!CanonicalJson.digest(plan.request()).equals(digest)) throw new ArticleFailure(IDEMPOTENCY_CONFLICT);
            requireBase(actor, plan, true);
            operations.insert(subject(actor), key, digest, plan, clock.instant());
            return new Row(key, digest, plan, null, null);
        })));
    }

    private Mono<Operation> prepare(TrustedActor actor, Authentication auth, Submit request, String key, String digest) {
        return selections(actor, request, false).flatMap(fixed ->
                executionContext(auth, request, key, null, current -> {
                    sameActor(actor, current);
                    DefinitionRef action = request.task() == Task.EXPLAIN ? EXPLAIN_SELECTED_TEXT : null;
                    Plan plan = new Plan(request, fixed.target(), fixed.references(), null,
                            current.executionId(), current.deadline(), fixed.guidance(), null, action);
                    Mono<Void> enabled = request.task() != null && preparedActions != null
                            ? preparedActions.requireEnabled(request.task().action().id(), current) : Mono.empty();
                    return enabled.then(Mono.defer(() -> requestDigest(plan, current))).flatMap(hash -> {
                        Plan recorded = new Plan(request, plan.target(), plan.references(), hash,
                                current.executionId(), current.deadline(), plan.writingGuidance(), null, plan.selectedAction());
                        return register(actor, key, digest, recorded).flatMap(row -> current.executionId().equals(row.plan().preparedExecutionId())
                                ? execute(actor, row, current)
                                : recover(actor, auth, request.target(), row).switchIfEmpty(Mono.defer(() -> dispatch(actor, auth, row))));
                    });
                }));
    }

    private Mono<Row> register(TrustedActor actor, String key, String digest, Plan plan) {
        if (reactiveOperations != null) return reactiveOperations.register(actor, key, digest, plan);
        Target target = plan.request().target();
        return database(() -> tx.required(() -> guard.inCurrentTransaction(actor, List.of(read(target)), () -> {
            Optional<Row> existing = operations.operation(subject(actor), target.scope(), key, true);
            if (existing.isPresent()) {
                if (!existing.get().digest().equals(digest)) throw new ArticleFailure(IDEMPOTENCY_CONFLICT);
                return existing.get();
            }
            operations.insert(subject(actor), key, digest, plan, clock.instant());
            return new Row(key, digest, plan, null, null);
        })));
    }

    private Mono<Row> findOperation(TrustedActor actor, Target target, String key) {
        if (reactiveOperations != null) return reactiveOperations.find(actor, target, key);
        return database(() -> {
            writing.get(actor, target);
            return operations.operation(subject(actor), target.scope(), key, false).orElse(null);
        });
    }

    private Mono<Row> findInvocation(TrustedActor actor, Target target, String invocation) {
        if (reactiveOperations != null) return reactiveOperations.invocation(actor, target, invocation);
        return database(() -> {
            writing.get(actor, target);
            return operations.invocation(subject(actor), target, invocation).orElse(null);
        });
    }

    public Mono<Operation> lookup(TrustedActor actor, Authentication auth, Target target, String key) {
        ContractChecks.id(key, "operationKey");
        return findOperation(actor, target, key).filter(row -> row.plan().request().target().equals(target))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(row -> recover(actor, auth, target, row).defaultIfEmpty(row.view()));
    }

    public Mono<Operation> resume(TrustedActor actor, Authentication auth, Target target, String key) {
        ContractChecks.id(key, "operationKey");
        return findOperation(actor, target, key).filter(row -> row.plan().request().target().equals(target))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(row -> recover(actor, auth, target, row).switchIfEmpty(Mono.defer(() -> dispatch(actor, auth, row))));
    }

    public Mono<Operation> repeat(TrustedActor actor, Authentication auth, Target target, String invocationId, String key) {
        return findInvocation(actor, target, invocationId).filter(row -> row.plan().request().task() != null)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(row -> readContext(auth, target, false, current -> {
            sameActor(actor, current);
            return execution.status(invocationId, current).map(value -> {
                if (!value.state().terminal() || value.state() == Invocation.State.UNKNOWN) {
                    throw new ArticleFailure(AI_PROPOSAL_NOT_READY);
                }
                if (row.plan().prepared() != null) throw new ArticleFailure(AI_OPERATION_EXPIRED);
                return row.plan().request();
            });
        })).flatMap(request -> submit(actor, auth, request, key));
    }

    private Mono<Operation> recover(TrustedActor actor, Authentication auth, Target target, Row row) {
        Submit request = row.plan().request();
        if (row.plan().prepared() != null) {
            requirePreparedActions();
            return contexts.prepare(auth, target, ArticleAiExecutionContext.Operation.PREPARED_ACTION_RECEIPT, READ_TIMEOUT,
                    null, properties.releaseRef(), aiKey(row.key()), current -> {
                        sameActor(actor, current);
                        return preparedActions.receipt(row.plan().prepared().prepareId(), current)
                                .flatMap(accepted -> associate(actor, row, accepted));
                    });
        }
        return readContext(auth, target, request.conversationId() != null, current -> {
            sameActor(actor, current);
            return receipts.find(new ExecutionReceiptService.Query(request.capability(), row.plan().action(),
                            request.conversationId(), aiKey(row.key()), row.plan().requestDigest()), current)
                    .flatMap(accepted -> associate(actor, row, accepted));
        });
    }

    private Mono<Operation> dispatch(TrustedActor actor, Authentication auth, Row row) {
        if (!row.plan().deadline().isAfter(clock.instant())) {
            return Mono.error(new ArticleFailure(AI_OPERATION_EXPIRED));
        }
        return executionContext(auth, row.plan().request(), row.key(), row.plan().deadline(), current -> execute(actor, row, current));
    }

    private Mono<Operation> execute(TrustedActor actor, Row row, ExecutionContext current) {
        sameActor(actor, current);
        Plan plan = row.plan();
        if (!plan.deadline().isAfter(clock.instant())) {
            return Mono.error(new ArticleFailure(AI_OPERATION_EXPIRED));
        }
        if (plan.prepared() != null) {
            requirePreparedActions();
            if (templateSources != null && templateSources.hasReactiveSources()) {
                return preparedActions.submitPreparedReactive(plan.prepared().prepareId(), current,
                                () -> templateSources.requireCurrentTarget(plan.request(), plan.target(), current))
                        .flatMap(accepted -> associate(actor, row, accepted));
            }
            if (reactiveOperations != null) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
            return preparedActions.submitPrepared(plan.prepared().prepareId(), current, () -> {
                tx.requireWritable();
                guard.inCurrentTransaction(actor, taskAccess(plan.request()), () -> {
                    requireBase(actor, plan, true);
                    return null;
                });
            }).flatMap(accepted -> associate(actor, row, accepted));
        }
        // 重算语义摘要以拒绝历史、政策或固定资料在原操作登记后变化。
        return requestDigest(plan, current).flatMap(digest -> {
            if (!plan.requestDigest().equals(digest)) {
                return Mono.error(new ArticleFailure(IDEMPOTENCY_CONFLICT));
            }
            Mono<AcceptedExecution> accepted = plan.request().task() == null
                    ? chatRequest(plan, current).flatMap(request -> chat.submit(request, current))
                    : actions.execute(actionRequest(plan, current), current);
            return accepted.flatMap(value -> associate(actor, row, value));
        });
    }

    private Mono<Operation> associate(TrustedActor actor, Row row, AcceptedExecution accepted) {
        if (reactiveOperations != null) return reactiveOperations.associate(actor, row, accepted);
        Target target = row.plan().request().target();
        return database(() -> tx.required(() -> guard.inCurrentTransaction(actor, List.of(read(target)), () -> {
            operations.associate(subject(actor), target.scope(), row.key(), accepted.executionId(), accepted.acceptedAt());
            return new Row(row.key(), row.digest(), row.plan(), accepted.executionId(), accepted.acceptedAt()).view();
        })));
    }

    private Mono<String> requestDigest(Plan plan, ExecutionContext current) {
        return plan.request().task() == null
                ? chatRequest(plan, current).flatMap(request -> chat.requestDigest(request, current))
                : actions.requestDigest(actionRequest(plan, current), current);
    }

    private Mono<EntryRequests.Chat> chatRequest(Plan plan, ExecutionContext current) {
        Submit request = plan.request();
        return bindings.resolve(request.binding(), request.capability(), current).map(binding -> {
            int output = request.generation().maxOutputTokens();
            if (request.maxInputTokens() > binding.contextWindowTokens() - output) {
                throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
            }
            ChatMessage message = new ChatMessage(ContentDigests.key(current.idempotencyKey(), "user"), ChatMessage.Role.USER,
                    List.of(new ChatMessage.Text(instruction(plan))), List.of(), null);
            ContextRequest context = new ContextRequest(List.of(message), null, List.of(), plan.references(), plan.target(),
                    new ContextBudget(binding.contextWindowTokens(), request.maxInputTokens(), output, 0));
            return new EntryRequests.Chat(request.conversationId(), request.expectedVersion(), null, null, context,
                    request.capability(), request.binding(), request.generation(), options(request, current));
        });
    }

    private EntryRequests.Action actionRequest(Plan plan, ExecutionContext current) {
        Submit request = plan.request();
        String instruction = instruction(plan);
        if (request.text().isEmpty() && (request.task() == Task.REWRITE || request.task() == Task.TRANSLATE)) {
            throw new IllegalArgumentException("Task instruction required");
        }
        StructuredValue.ObjectValue input = new StructuredValue.ObjectValue(instruction.isEmpty() ? Map.of()
                : Map.of("instruction", new StructuredValue.StringValue(instruction)));
        return new EntryRequests.Action(plan.action(), input, plan.target(), plan.references(), request.capability(),
                request.binding(), request.maxInputTokens(), request.generation().maxOutputTokens(), options(request, current));
    }

    private static String instruction(Plan plan) {
        String text = plan.request().text();
        if (plan.writingGuidance() == null) {
            return text;
        }
        String combined = text + "\n\n写作约定\n" + plan.writingGuidance();
        if (combined.length() > (plan.request().task() == null ? 64_000 : 4_096)) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        return combined;
    }

    private ExecutionOptions options(Submit request, ExecutionContext current) {
        return new ExecutionOptions(current.deadline(), 1, properties.limits().maxOutputBytes(), 0, 0,
                Duration.ofSeconds(request.timeoutSeconds()));
    }

    /**
     * 本次调用选定的固定目标、资料和写作约定。
     *
     * @param target     本次操作的目标文章或资源
     * @param references 参与本次操作的固定资料引用
     * @param guidance   本次采用的写作约定
     */
    private record Fixed(ResourceVersionRef target, List<ResourceVersionRef> references, String guidance,
                         ResourceVersionRef before, ResourceVersionRef after) {
        private Fixed(ResourceVersionRef target, List<ResourceVersionRef> references) {
            this(target, references, null, null, null);
        }
    }

    private Mono<Fixed> selections(TrustedActor actor, Submit request, boolean prepared) {
        if (reactiveOperations != null) {
            return reactiveOperations.selectionInputs(actor, request.target(), request.selection(), request.conversationId(),
                            request.collection(), request.references(), true, Boolean.TRUE.equals(request.usePreferences()))
                    .map(input -> selection(request.target(), request.selection(), request.task(), prepared, input));
        }
        return database(() -> {
            var fixed = selections(actor, request.target(), request.selection(), request.conversationId(), request.collection(),
                    request.references(), request.task(), prepared);
            return new Fixed(fixed.target(), fixed.references(), guidance(actor, request), fixed.before(), fixed.after());
        });
    }

    private Fixed selections(TrustedActor actor, Target target, Selection selection, String conversationId,
                             CollectionInput collection, List<Reference> references, Task task, boolean prepared) {
        return tx.readOnly(() -> {
            authorization.require(actor, read(target));
            if (conversationId != null && operations.linkedArticle(subject(actor), target.scope(), conversationId, false)
                    .filter(target.articleId()::equals).isEmpty()) {
                throw new ArticleFailure(NOT_FOUND);
            }
            if (collection != null) {
                if (collections == null) {
                    throw new ArticleFailure(CAPABILITY_NOT_READY);
                }
                return new Fixed(null, ArticleCollectionQa.select(actor, target.scope(), collection, collections, articles, authorization));
            }
            ArrayList<ResourceVersionRef> refs = new ArrayList<>();
            for (Reference reference : references) {
                Target other = new Target(target.scope(), reference.articleId());
                if (target.articleId().equals(other.articleId()) && selection.material() == Material.NONE) {
                    throw new ArticleFailure(SOURCE_UNAVAILABLE);
                }
                authorization.require(actor, read(other));
                ArticleJdbcStore.RevisionData revision = articles.revision(other, reference.revisionNo()).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                refs.add(new ResourceVersionRef(ARTICLE.value(), other.articleId(), Long.toString(reference.revisionNo()), null, null, revision.digest()));
            }
            String canonical = selection.material() == Material.NONE ? null : base(actor, target, selection.base(), false);
            return selection(target, selection, task, prepared, new SelectionInputs(canonical, List.copyOf(refs), null));
        });
    }

    private static Fixed selection(Target target, Selection selection, Task task, boolean prepared, SelectionInputs input) {
        var refs = input.references();
        if (selection.material() == Material.NONE) {
            return new Fixed(null, refs, input.guidance(), null, null);
        }
        String canonical = input.canonical();
        String digest = ContentDigests.sha256(canonical);
        Range range = selection.range();
        if (selection.material() == Material.INSERTION) {
            var insert = selection.insertion();
            boolean inline = task == Task.INLINE_COMPLETE;
            ArticleAiDocument.insertionMaterial(canonical, insert, inline);
            var fixed = new ResourceVersionRef(ARTICLE.value(), target.articleId(), Long.toString(selection.base().revisionNo()),
                    selection.base().draftId(), (inline ? "complete:" : "insert:") + insert.nodeId() + ":" + insert.offset(), digest);
            var adjacent = ArticleAiDocument.adjacentRanges(canonical, insert.nodeId());
            String text = ArticleAnchors.nodeText(canonical, insert.nodeId());
            Range before = insert.offset() > 0 && !text.substring(0, insert.offset()).isBlank()
                    ? new Range(insert.nodeId(), 0, insert.offset()) : adjacent.before();
            Range after = insert.offset() < text.length() && !text.substring(insert.offset()).isBlank()
                    ? new Range(insert.nodeId(), insert.offset(), text.length()) : adjacent.after();
            return new Fixed(fixed, refs, input.guidance(),
                    selection.before() && before != null ? reference(target, selection.base(), before, digest) : null,
                    selection.after() && after != null ? reference(target, selection.base(), after, digest) : null);
        }
        if (selection.material() == Material.CHAPTER) {
            if (ArticleSections.canonical(canonical, selection.headingId()) == null) {
                throw new ArticleFailure(STALE_ANCHOR);
            }
            ResourceVersionRef chapter = new ResourceVersionRef(ARTICLE.value(), target.articleId(), Long.toString(selection.base().revisionNo()),
                    selection.base().draftId(), ArticleSections.reference(selection.headingId()), digest);
            return new Fixed(chapter, refs, input.guidance(), null, null);
        }
        if (range == null) {
            ResourceVersionRef fixed = reference(target, selection.base(), null, digest);
            return new Fixed(fixed, refs.stream().filter(ref -> !fixed.equals(ref)).toList(), input.guidance(), null, null);
        }
        if (task != null && task.editsRange() && !ArticleAiDocument.supportsRange(canonical, range.nodeId())) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        String text = ArticleAnchors.nodeText(canonical, range.nodeId());
        String selected = ArticleAnchors.rangeText(canonical, range.nodeId(), range.from(), range.to());
        if (selected == null || selected.isBlank()) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        ResourceVersionRef before = selection.before() && range.from() > 0 && !text.substring(0, range.from()).isBlank()
                ? reference(target, selection.base(), new Range(range.nodeId(), 0, range.from()), digest) : null;
        ResourceVersionRef after = selection.after() && range.to() < text.length() && !text.substring(range.to()).isBlank()
                ? reference(target, selection.base(), new Range(range.nodeId(), range.to(), text.length()), digest) : null;
        var fixed = reference(target, selection.base(), range, digest);
        if (prepared) {
            if (selection.before() && before == null || selection.after() && after == null) {
                var adjacent = ArticleAiDocument.adjacentRanges(canonical, range.nodeId());
                if (selection.before() && before == null && adjacent.before() != null) {
                    before = reference(target, selection.base(), adjacent.before(), digest);
                }
                if (selection.after() && after == null && adjacent.after() != null) {
                    after = reference(target, selection.base(), adjacent.after(), digest);
                }
            }
            return new Fixed(fixed, refs, input.guidance(), before, after);
        }
        var withContext = new ArrayList<>(refs);
        if (before != null) withContext.add(before);
        if (after != null) withContext.add(after);
        return new Fixed(fixed, List.copyOf(withContext), input.guidance(), null, null);
    }

    String base(TrustedActor actor, Target target, Base base, boolean current) {
        return base(articles, actor, target, base, current);
    }

    static String base(ArticleJdbcStore articles, TrustedActor actor, Target target, Base base, boolean current) {
        if (base == null) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        ArticleWriting.Summary head = articles.head(target.scope().tenantId(), target.articleId(), current)
                .filter(value -> value.view().scope().equals(target.scope())).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view();
        if ((current || base.draftId() == null) && (head.articleVersion() != base.articleVersion() || head.revisionNo() != base.revisionNo())) {
            throw new ArticleFailure(VERSION_CONFLICT);
        }
        if (base.draftId() == null) {
            return articles.revision(target, base.revisionNo()).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view().document().canonicalJson();
        }
        ArticleWriting.Draft draft = articles.draft(target, base.draftId(), subject(actor), current)
                .filter(value -> "EDITING".equals(value.draft().state()) && value.draft().draftRevision() == base.draftRevision()
                        && value.draft().baseArticleVersion() == base.articleVersion() && value.draft().baseRevision() == base.revisionNo())
                .orElseThrow(() -> new ArticleFailure(DRAFT_CONFLICT));
        return draft.document().canonicalJson();
    }

    /**
     * 可预览并采纳的 AI 写作结果。
     *
     * @param invocationId       AI 调用标识
     * @param resultVersion      本次提案或步骤结果的版本
     * @param resultDigest       用于确认提案或步骤结果的摘要
     * @param text               正文、选区或模型输出的文本
     * @param originalText       目标选区修改前的文本
     * @param selection          本次固定的文章、范围或资料选择
     * @param task               本次执行的写作任务类型
     * @param sources            本次涉及的来源引用
     * @param truncations        本次调用中资料被截断或省略的记录
     * @param collectionCoverage 集合资料实际选入情况
     */
    public record Proposal(String invocationId, long resultVersion, String resultDigest, String text,
                           String originalText,
                           Selection selection, Task task, List<SourceRef> sources,
                           List<ContextSnapshot.Truncation> truncations, CollectionCoverage collectionCoverage,
                           @JsonInclude(JsonInclude.Include.NON_NULL) PreparedActionService.Status resultStatus,
                           @JsonInclude(JsonInclude.Include.NON_NULL) PreparedActionService.InvalidReason invalidReason,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String rawResult,
                           @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> titles,
                           @JsonInclude(JsonInclude.Include.NON_EMPTY) List<PreparedActionService.OutlineSection> sections) {
        public Proposal(String invocationId, long resultVersion, String resultDigest, String text, String originalText,
                        Selection selection, Task task, List<SourceRef> sources, List<ContextSnapshot.Truncation> truncations,
                        CollectionCoverage collectionCoverage) {
            this(invocationId, resultVersion, resultDigest, text, originalText, selection, task, sources, truncations,
                    collectionCoverage, null, null, null, List.of(), List.of());
        }
    }

    /**
     * 集合资料实际进入本次调用的情况。
     *
     * @param membershipVersion 集合成员关系的版本
     * @param articlesIncluded 选入本次处理的文章数
     */
    public record CollectionCoverage(long membershipVersion, int articlesIncluded) {
    }

    /**
     * 采纳 AI 提案时需要核对的原调用和上下文。
     *
     * @param proposal 可预览和确认的 AI 写作结果
     * @param row 与当前业务对象对应的持久化记录
     * @param context 操作使用的可信上下文
     */
    public record Evidence(Proposal proposal, Row row, ExecutionContext context) {
    }

    public Mono<Proposal> proposal(TrustedActor actor, Authentication auth, Target target, String id) {
        return evidence(actor, auth, target, id).map(Evidence::proposal);
    }

    Mono<Evidence> evidence(TrustedActor actor, Authentication auth, Target target, String id) {
        return findInvocation(actor, target, id).singleOptional().flatMap(registered -> readContext(auth, target,
                registered.map(row -> row.plan().request().conversationId() != null).orElse(true), current -> {
                    sameActor(actor, current);
                    return execution.status(id, current).flatMap(value -> registered
                            .map(row -> matches(value, row) ? Mono.just(row) : Mono.<Row>empty())
                            .orElseGet(() -> regenerationPlan(actor, target, value, current))
                            .switchIfEmpty(Mono.error(new ArticleFailure(AI_PROPOSAL_NOT_READY)))
                            .flatMap(row -> {
                                if (!(value.request().input() instanceof GenerationRequest generation)
                                        || !Objects.equals(generation.action(), row.plan().action())) {
                                    return Mono.error(new ArticleFailure(AI_PROPOSAL_NOT_READY));
                                }
                                if (row.plan().prepared() != null) return preparedProposal(id, value, row, current);
                                if (value.state() != Invocation.State.SUCCEEDED || value.result() == null || value.result().partial()) {
                                    return Mono.error(new ArticleFailure(AI_PROPOSAL_NOT_READY));
                                }
                                return proposalResult(id, value, row, current);
                            }));
                }));
    }

    private static boolean matches(Invocation value, Row row) {
        var prepared = row.plan().prepared();
        return prepared == null ? value.requestDigest().equals(row.plan().requestDigest())
                : prepared.prepareId().equals(value.contextSnapshotId());
    }

    private Mono<Evidence> preparedProposal(String id, Invocation invocation, Row row, ExecutionContext current) {
        requirePreparedActions();
        return preparedActions.result(id, current).zipWith(snapshots.find(invocation.contextSnapshotId(), current)).flatMap(pair -> {
            var result = pair.getT1();
            var snapshot = pair.getT2();
            if (!row.plan().prepared().contentDigest().equals(snapshot.contentDigest())
                    || !row.plan().action().equals(result.definitionRef())
                    || !Objects.equals(invocation.result() == null ? null : invocation.result().contentDigest(), result.resultDigest())) {
                return Mono.error(new ArticleFailure(SOURCE_CHANGED));
            }
            var original = snapshot.fragments().stream().filter(fragment -> fragment.origin() == ContextSnapshot.Origin.TARGET
                    && fragment.source().resource().equals(row.plan().target())).findFirst().orElseThrow(() -> new ArticleFailure(SOURCE_CHANGED));
            var raw = result.status() == PreparedActionService.Status.INVALID_OUTPUT && invocation.state() == Invocation.State.SUCCEEDED
                    && result.reason() != PreparedActionService.InvalidReason.INCOMPLETE
                    ? events.result(id, current).ofType(InvocationResult.Generation.class)
                    .map(value -> generationText(value.value())).filter(text -> !text.isBlank() && text.length() <= 128_000)
                    : Mono.<String>empty();
            var request = row.plan().request();
            var text = switch (result.value()) {
                case PreparedActionService.WritingText writing when request.task() != Task.OUTLINE -> writing.text();
                case PreparedActionService.WritingOutline outline when request.task() == Task.OUTLINE -> ArticleAiDocument.outlineText(outline);
                case null, default -> null;
            };
            if (result.status() == PreparedActionService.Status.VALID && request.task() == Task.INLINE_COMPLETE
                    && !ArticleAiDocument.validInlineCompletion(text)) {
                return Mono.error(new ArticleFailure(AI_PROPOSAL_NOT_READY));
            }
            var titles = result.value() instanceof PreparedActionService.WritingTitles candidates ? candidates.titles() : List.<String>of();
            var sections = result.value() instanceof PreparedActionService.WritingOutline outline ? outline.sections() : List.<PreparedActionService.OutlineSection>of();
            if (result.status() == PreparedActionService.Status.VALID && (request.task() == Task.TITLE ? titles.isEmpty() : text == null))
                return Mono.error(new ArticleFailure(SOURCE_CHANGED));
            return raw.map(Optional::of).defaultIfEmpty(Optional.empty()).map(output ->
                    new Evidence(new Proposal(id, invocation.version(), result.resultDigest(), text,
                            request.selection().material() == Material.RANGE ? original.text() : null, request.selection(),
                            request.task(), result.sources(), snapshot.truncations(), null,
                            result.status(), result.reason(), output.orElse(null), titles, sections), row, current));
        });
    }

    private static String generationText(ModelResult value) {
        return value.outputs().stream().flatMap(message -> message.content().stream())
                .filter(ChatMessage.Text.class::isInstance).map(ChatMessage.Text.class::cast)
                .map(ChatMessage.Text::text).collect(Collectors.joining("\n"));
    }

    /**
     * 同一轮的重新生成候选沿用首个文章调用的固定基准，并核对实际输入。
     */
    private Mono<Row> regenerationPlan(TrustedActor actor, Target target, Invocation candidate, ExecutionContext current) {
        Invocation.ConversationLink link = candidate.conversation();
        if (link == null || candidate.replacesInvocationId() == null) {
            return Mono.empty();
        }
        return conversations.turn(link.conversationId(), link.turnId(), current)
                .flatMap(turn -> Mono.justOrEmpty(turn.invocationIds().stream().findFirst()))
                .flatMap(originalId -> findInvocation(actor, target, originalId))
                .filter(row -> link.conversationId().equals(row.plan().request().conversationId()))
                .flatMap(row -> execution.status(row.invocationId(), current)
                        .filter(original -> original.requestDigest().equals(row.plan().requestDigest())
                                && candidate.request().input().equals(original.request().input()))
                        .map(original -> row));
    }

    private Mono<Evidence> proposalResult(String id, Invocation value, Row row, ExecutionContext current) {
        return events.result(id, current).zipWith(snapshots.find(value.contextSnapshotId(), current)).map(pair -> {
            if (!(pair.getT1() instanceof InvocationResult.Generation result) || !result.value().complete()
                    || result.value().structuredOutput() != null || result.value().finishReason() != ModelResult.FinishReason.STOP) {
                throw new ArticleFailure(AI_PROPOSAL_NOT_READY);
            }
            String output = generationText(result.value());
            if (output.isBlank() || output.length() > 128_000) {
                throw new ArticleFailure(LIMIT_EXCEEDED);
            }
            Submit request = row.plan().request();
            String text = request.task() == null ? output : ArticleAiDocument.modelText(output);
            if (request.task() == Task.CONTINUE || request.task() == Task.REWRITE) {
                text = ArticleAiDocument.finalWritingText(text);
            }
            if (text.isBlank()) {
                throw new ArticleFailure(AI_PROPOSAL_NOT_READY);
            }
            ContextSnapshot snapshot = pair.getT2();
            String originalText = request.selection().material() != Material.RANGE ? null
                    : snapshot.fragments().stream().filter(fragment -> fragment.source().resource().equals(row.plan().target()))
                    .findFirst().map(ContextSnapshot.Fragment::text).orElse(null);
            CollectionInput collection = request.collection();
            CollectionCoverage coverage = collection == null ? null : new CollectionCoverage(collection.membershipVersion(),
                    (int) snapshot.fragments().stream().map(fragment -> fragment.source().resource())
                            .filter(ref -> collection.equals(ArticleCollectionQa.qualifier(ref.rangeRef())))
                            .map(ResourceVersionRef::resourceId).distinct().count());
            Proposal proposal = new Proposal(id, value.version(), value.result().contentDigest(), text, originalText, request.selection(),
                    request.task(), snapshot.sources(), snapshot.truncations(), coverage);
            return new Evidence(proposal, row, current);
        });
    }

    private static List<AccessRequest> taskAccess(Submit request) {
        var target = request.target();
        return request.task().insertsAtCursor() ? List.of(read(target), new AccessRequest(target.scope(),
                new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId()), ARTICLE_EDIT, "article-ai-writing"))
                : List.of(read(target));
    }

    static AccessRequest read(Target target) {
        return new AccessRequest(target.scope(), new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId()),
                ARTICLE_READ, "article-ai-writing");
    }

    private static ResourceVersionRef reference(Target target, Base base, Range range, String digest) {
        return new ResourceVersionRef(ARTICLE.value(), target.articleId(), Long.toString(base.revisionNo()), base.draftId(),
                range == null ? null : ArticleAiContextAdapter.range(range.nodeId(), range.from(), range.to()), digest);
    }

    private <T> Mono<T> executionContext(Authentication auth, Submit request, String key, Instant deadline,
                                         java.util.function.Function<ExecutionContext, Mono<T>> work) {
        ArticleAiExecutionContext.Operation operation = request.task() == null ? ArticleAiExecutionContext.Operation.CHAT : ArticleAiExecutionContext.Operation.ACTION;
        return contexts.prepare(auth, request.target(), operation, Duration.ofSeconds(request.timeoutSeconds()), request.budgetRef(),
                properties.releaseRef(), aiKey(key), deadline, work);
    }

    <T> Mono<T> readContext(Authentication auth, Target target, boolean conversation,
                                    java.util.function.Function<ExecutionContext, Mono<T>> work) {
        ArticleAiExecutionContext.Operation operation = conversation ? ArticleAiExecutionContext.Operation.CHAT_RECEIPT : ArticleAiExecutionContext.Operation.ACTION_RECEIPT;
        return contexts.prepare(auth, target, operation, READ_TIMEOUT, null, properties.releaseRef(), null, work);
    }

    private static String aiKey(String key) {
        return ContentDigests.key("article-ai-operation", key);
    }

    static String subject(TrustedActor actor) {
        return actor.principal().subjectId();
    }

    static void sameActor(TrustedActor actor, ExecutionContext current) {
        if (!Objects.equals(subject(actor), current.authorization().principal().subjectId())) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
    }

    static <T> Mono<T> database(Supplier<T> work) {
        return Mono.fromCallable(work::get).subscribeOn(Schedulers.boundedElastic());
    }
}
