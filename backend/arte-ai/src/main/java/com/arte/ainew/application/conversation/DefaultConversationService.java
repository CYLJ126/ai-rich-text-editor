package com.arte.ainew.application.conversation;

import com.arte.ainew.api.conversation.ConversationService;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.support.AdmissionDigests;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.context.ContextRequest;
import com.arte.ainew.pojo.conversation.*;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.ainew.spi.conversation.ConversationArchiveReader;
import com.arte.ainew.spi.persistence.AdmissionCatalogStore;
import com.arte.ainew.spi.persistence.ConversationStateStore;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.PageParam;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 当前会话创建／归属读取门面
 * <p>
 * 创建幂等由数据库仲裁，不在 JVM 缓存命令或复制执行状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 16:22 ✾
 */
@Slf4j
public final class DefaultConversationService implements ConversationService {

    private final ConversationStateStore states;
    private final AdmissionAuthorization authorization;
    private final Clock clock;
    private final ConversationArchiveReader archives;
    private final com.arte.ainew.spi.assistant.AssistantContextAccess assistants;

    public DefaultConversationService(ConversationStateStore states, AdmissionAuthorization authorization, Clock clock) {
        this(states, authorization, clock, null);
    }

    public DefaultConversationService(ConversationStateStore states, AdmissionAuthorization authorization, Clock clock,
                                      ConversationArchiveReader archives) {
        this(states, authorization, clock, archives, null);
    }

    public DefaultConversationService(ConversationStateStore states, AdmissionAuthorization authorization, Clock clock,
                                      ConversationArchiveReader archives, com.arte.ainew.spi.assistant.AssistantContextAccess assistants) {
        this.assistants = assistants;
        this.states = java.util.Objects.requireNonNull(states);
        this.authorization = authorization;
        this.clock = clock;
        this.archives = archives;
    }

    @Override
    public Mono<Conversation> create(String title, DefinitionRef profile, List<ResourceVersionRef> resources, ExecutionContext context) {
        return create(title, profile, resources, context, AdmissionDigests.conversation(title, profile, resources));
    }

    private Mono<Conversation> create(String title, DefinitionRef profile, List<ResourceVersionRef> resources, ExecutionContext context, String digest) {
        return create(title, profile, resources, context, digest, null, null);
    }

    @Override
    public Mono<Conversation> createLinked(String title, String digest, ExecutionContext context,
                                           java.util.function.Consumer<Conversation> initialize) {
        return create(title, null, List.of(), context, digest, java.util.Objects.requireNonNull(initialize), null);
    }

    @Override
    public Mono<Conversation> createLinkedReactive(String title, String digest, ExecutionContext context,
                                                   java.util.function.Function<Conversation, Mono<Void>> initialize) {
        return create(title, null, List.of(), context, digest, null, java.util.Objects.requireNonNull(initialize));
    }

    @Override
    public Mono<Conversation> linkedCreation(String digest, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.CONVERSATION)
                .flatMap(current -> states.linkedCreation(ExecutionOwners.from(current), current.idempotencyKey(), digest))
                .map(receipt -> {
                    if (!receipt.successful()) throw AdmissionException.fromStoreRejection(receipt.code());
                    return receipt.value();
                });
    }

    private Mono<Conversation> create(String title, DefinitionRef profile, List<ResourceVersionRef> resources,
                                      ExecutionContext context, String digest, java.util.function.Consumer<Conversation> initialize,
                                      java.util.function.Function<Conversation, Mono<Void>> initializeReactive) {
        return authorization.requireWrite(context, AdmissionAuthorization.CONVERSATION).flatMap(current -> {
            ContractChecks.text(title, "title", 256);
            List<ResourceVersionRef> selections = ContractChecks.list(resources, "resources", 0, ContractChecks.MAX_ITEMS);
            if (profile != null && (assistants == null || !"chat-profile".equals(profile.type()))) {
                throw new AdmissionException(ResultCodeEnum.AI_CONVERSATION_CONFIGURATION_NOT_SUPPORTED);
            }
            ContractChecks.id(current.idempotencyKey(), "idempotencyKey");
            Instant now = clock.instant();
            Conversation conversation = new Conversation(UUID.randomUUID().toString(), ExecutionOwners.from(current), title, 0, profile,
                    selections, Conversation.State.ACTIVE, now, now);
            Mono<StoreOutcome<Conversation>> creation = initializeReactive != null
                    ? states.createLinkedConversation(conversation, current.idempotencyKey(), digest, () ->
                    authorization.requireInReactiveTransaction(current, AdmissionAuthorization.CONVERSATION), initializeReactive)
                    : initialize != null
                    ? legacyCreation().createConversationOnce(conversation, current.idempotencyKey(), digest, () ->
                    authorization.requireInCurrentTransaction(current, AdmissionAuthorization.CONVERSATION), initialize)
                    : profile == null && selections.isEmpty()
                    ? states.createConversationOnce(conversation, current.idempotencyKey(), digest)
                    : createConfigured(conversation, current, digest);
            return authorization.resourceContexts().authorizeReferences(selections, Purpose.CONVERSATION, current)
                    .then(creation).map(outcome -> {
                if (!outcome.successful()) {
                    log.warn("AI conversation creation rejected, invocationId={}, traceId={}, code={}", current.executionId(), current.traceId(), outcome.code());
                    throw AdmissionException.fromStoreRejection(outcome.code());
                }
                log.info("AI conversation creation committed, invocationId={}, traceId={}, conversationId={}, outcome={}",
                        current.executionId(), current.traceId(), outcome.value().conversationId(), outcome.code());
                return outcome.value();
            });
        });
    }

    private Mono<StoreOutcome<Conversation>> createConfigured(Conversation conversation, ExecutionContext current, String digest) {
        var profile = conversation.chatProfile();
        var resources = conversation.resources();
        if (states.supportsConfiguredCreation() && (profile == null || assistants.supportsReactiveNewConversation())) {
            return states.createConfiguredConversation(conversation, current.idempotencyKey(), digest, () ->
                    authorization.requireInReactiveTransaction(current, AdmissionAuthorization.CONVERSATION)
                            .then(profile == null ? Mono.empty() : Mono.defer(() -> assistants.requireNewConversationReactive(current, profile)))
                            .then(authorization.resourceContexts().requireInReactiveTransaction(resources, Purpose.CONVERSATION, current)));
        }
        return legacyCreation().createConversationOnce(conversation, current.idempotencyKey(), digest, () -> {
            if (profile != null) assistants.requireNewConversation(current, profile);
            authorization.resourceContexts().requireInCurrentTransaction(resources, Purpose.CONVERSATION, current);
        });
    }

    private AdmissionCatalogStore legacyCreation() {
        if (states instanceof AdmissionCatalogStore catalog) return catalog;
        throw new AdmissionException(ResultCodeEnum.AI_CONVERSATION_CONFIGURATION_NOT_SUPPORTED);
    }

    @Override
    public Mono<Conversation> createDefault(String localDate, ExecutionContext context) {
        java.time.LocalDate date;
        try {
            date = localDate == null
                    ? java.time.LocalDate.ofInstant(clock.instant(), java.time.ZoneId.of("Asia/Shanghai"))
                    : java.time.LocalDate.parse(localDate);
        } catch (java.time.format.DateTimeParseException error) {
            throw new IllegalArgumentException("localDate must be a valid yyyy-MM-dd date", error);
        }
        ContractChecks.require(localDate == null || (date.getYear() >= 1 && date.getYear() <= 9999
                && date.toString().equals(localDate)), "localDate must be a valid yyyy-MM-dd date");
        String title = "新会话" + date.format(DateTimeFormatter.BASIC_ISO_DATE);
        // 旧请求保留原摘要；新请求绑定点击日期，即使首次到达／首次落库已跨午夜也不变。
        List<String> digest = localDate == null ? List.of("create-default-conversation", "Asia/Shanghai")
                : List.of("create-default-conversation", "Asia/Shanghai", localDate);
        return create(title, null, List.of(), context,
                com.arte.ainew.serialization.CanonicalJson.digest(digest));
    }

    @Override
    public Mono<ConversationList.Item> metadata(String id, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.CONVERSATION)
                .flatMap(current -> states.conversationMetadata(ExecutionOwners.from(current), id))
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND)));
    }

    @Override
    public Mono<ConversationList.Page> listCursor(ConversationList.Query query, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.CONVERSATION)
                .flatMap(current -> states.conversationList(ExecutionOwners.from(current), query));
    }

    @Override
    public Mono<ConversationList.Window> listWindow(ConversationList.WindowQuery query, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.CONVERSATION)
                .flatMap(current -> states.conversationWindow(ExecutionOwners.from(current), query));
    }

    @Override
    public Mono<ConversationList.Receipt> changeMetadata(ConversationList.Command command, ExecutionContext context) {
        ContractChecks.require(command.idempotencyKey().equals(context.idempotencyKey()), "Command key must match context");
        return authorization.requireWrite(context, AdmissionAuthorization.CONVERSATION)
                .flatMap(current -> states.changeConversationMetadata(ExecutionOwners.from(current), command))
                .map(outcome -> {
                    if (!outcome.successful()) {
                        if (outcome.code() == com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND)
                            throw new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND);
                        throw AdmissionException.fromStoreRejection(outcome.code());
                    }
                    return outcome.value();
                });
    }

    @Override
    public Mono<ConversationList.CommandResult> metadataReceipt(String commandId, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.CONVERSATION)
                .flatMap(current -> states.conversationMetadataReceipt(ExecutionOwners.from(current), commandId))
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)));
    }

    @Override
    public Mono<Conversation> find(String id, ExecutionContext context) {
        // 搜索的普通打开入口复用详情，归档资格不能只在 PIT 或消息定位路径校验。
        return observe(authorization.require(context, AdmissionAuthorization.CONVERSATION)
                        .flatMap(current -> states.findConversation(ExecutionOwners.from(current), id)
                                .flatMap(value -> (archives == null ? Mono.just(value)
                                        : archives.findArchivedConversationIds(ExecutionOwners.from(current), java.util.Set.of(id))
                                        .switchIfEmpty(Mono.error(new IllegalStateException("Archive qualification is unavailable")))
                                        .flatMap(excluded -> excluded.contains(id) ? Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND)) : Mono.just(value)))
                                        .flatMap(visible -> authorization.resourceContexts().authorizeReferences(visible.resources(), Purpose.REPLAY, current)
                                                .thenReturn(visible))))
                        .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND))),
                context, "getConversation", id, null, null);
    }

    @Override
    public Mono<ConversationExecutionState> executionState(String id, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.CONVERSATION).flatMap(current -> {
            ExecutionOwner owner = ExecutionOwners.from(current);
            Mono<ConversationExecutionState> read = states.conversationExecutionState(owner, id);
            if (archives == null) {
                return read;
            }
            return archives.findArchivedConversationIds(owner, Set.of(id))
                    .switchIfEmpty(Mono.error(new IllegalStateException("Archive qualification is unavailable")))
                    .flatMap(excluded -> excluded.contains(id) ? Mono.empty() : read);
        }).switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND)));
    }

    @Override
    public Mono<ConversationPage<Conversation>> list(PageParam page, ExecutionContext context) {
        return observe(authorization.require(context, AdmissionAuthorization.CONVERSATION).flatMap(current -> {
            var pagination = pageQuery(page);
            return states.listConversations(ExecutionOwners.from(current), pagination.current(), pagination.size())
                    .flatMap(result -> Flux.fromIterable(result.records()).concatMap(conversation ->
                                    authorization.resourceContexts().authorizeReferences(conversation.resources(), Purpose.REPLAY, current)
                                            .thenReturn(conversation)
                                            .onErrorResume(org.springframework.security.access.AccessDeniedException.class, error -> Mono.empty()))
                            .collectList().map(visible -> new ConversationPage<>(result.current(), result.size(), result.total(), visible)));
        }), context, "listConversations", null, page, null);
    }

    @Override
    public Mono<ConversationPage<Turn>> turns(String conversationId, long expectedVersion, PageParam page, ExecutionContext context) {
        return observe(authorization.require(context, AdmissionAuthorization.CONVERSATION).flatMap(current -> {
            ContractChecks.id(conversationId, "conversationId");
            ContractChecks.range(expectedVersion, "expectedVersion", 0, Long.MAX_VALUE);
            var pagination = pageQuery(page);
            return states.listTurns(ExecutionOwners.from(current), conversationId, expectedVersion,
                    pagination.current(), pagination.size()).map(outcome -> {
                if (!outcome.successful()) {
                    if (outcome.code() == com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND) {
                        throw new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND);
                    }
                    throw AdmissionException.fromStoreRejection(outcome.code());
                }
                return outcome.value();
            });
        }), context, "queryTurnsOfConversation", conversationId, page, expectedVersion);
    }

    private static PageQuery pageQuery(PageParam page) {
        if (page == null || page.getCurrent() == null || page.getSize() == null)
            throw new IllegalArgumentException("分页参数不能为空");
        try {
            return new PageQuery(page.getCurrent(), page.getSize());
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("分页偏移量超出允许范围", overflow);
        }
    }

    private <T> Mono<T> observe(Mono<T> source, ExecutionContext context, String operation,
                                String conversationId, PageParam page, Long expectedVersion) {
        return Mono.defer(() -> {
            long started = System.nanoTime();
            ExecutionOwner owner = ExecutionOwners.from(context);
            String target = conversationId == null ? null : conversationId.replaceAll("\\p{Cntrl}", "_");
            log.debug("AI conversation query started, operation={}, traceId={}, executionId={}, tenantId={}, workspaceId={}, subjectId={}, conversationId={}, current={}, size={}, expectedVersion={}",
                    operation, context.traceId(), context.executionId(), owner.tenantId(), owner.workspaceId(), owner.subjectId(),
                    target, page == null ? null : page.getCurrent(), page == null ? null : page.getSize(), expectedVersion);
            return source.doOnSuccess(result -> log.debug("AI conversation query completed, operation={}, traceId={}, executionId={}, elapsedMs={}, total={}, records={}",
                            operation, context.traceId(), context.executionId(), (System.nanoTime() - started) / 1_000_000,
                            result instanceof ConversationPage<?> value ? value.total() : null,
                            result instanceof ConversationPage<?> value ? value.records().size() : null))
                    .doOnError(error -> log.warn("AI conversation query failed, operation={}, traceId={}, executionId={}, tenantId={}, workspaceId={}, subjectId={}, conversationId={}, current={}, size={}, expectedVersion={}, elapsedMs={}, type={}",
                            operation, context.traceId(), context.executionId(), owner.tenantId(), owner.workspaceId(), owner.subjectId(),
                            target, page == null ? null : page.getCurrent(), page == null ? null : page.getSize(), expectedVersion,
                            (System.nanoTime() - started) / 1_000_000, error.getClass().getName()));
        });
    }

    @Override
    public Mono<Turn> turn(String conversationId, String turnId, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.CONVERSATION)
                .flatMap(current -> states.findTurn(ExecutionOwners.from(current), conversationId, turnId))
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_TURN_NOT_FOUND)));
    }

    @Override
    public Mono<List<Turn>> history(ContextRequest.HistorySelection selection, ExecutionContext context) {
        return Mono.error(new AdmissionException(ResultCodeEnum.AI_HISTORY_NOT_SUPPORTED));
    }
}
