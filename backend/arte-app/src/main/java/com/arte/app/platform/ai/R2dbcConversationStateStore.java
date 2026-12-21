package com.arte.app.platform.ai;

import com.arte.ai.application.entry.ChatCommandService.ReactiveChatStore;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.conversation.*;
import com.arte.ai.pojo.entry.ChatCommands.*;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.ai.pojo.tool.ToolChatRun;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.persistence.ConversationStateStore;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.ai.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.*;
import static com.arte.core.enums.ResultCodeEnum.*;

/**
 * 响应式会话创建、执行状态和轮次快照读取。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:28 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcConversationStateStore implements ConversationStateStore, ReactiveChatStore {
    private static final String COMMAND_SELECT = """
            SELECT operation_key, state, accepted_ms, reason, payload FROM arte_ai_chat_command WHERE conversation_key = :conversation
            """;
    private final DatabaseClient database;
    private final R2dbcChatConfirmationStore confirmations;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcExecutionOutboxStore locks;
    private final R2dbcBudgetSettlementService execution;
    private final R2dbcConversationMetadataStore metadata;

    public R2dbcConversationStateStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                      R2dbcExecutionOutboxStore locks, R2dbcBudgetSettlementService execution) {
        this.database = database;
        this.confirmations = new R2dbcChatConfirmationStore(database, codec);
        this.transactions = transactions;
        this.codec = codec;
        this.locks = locks;
        this.execution = execution;
        this.metadata = new R2dbcConversationMetadataStore(database, transactions, codec, locks, execution);
    }

    @Override
    public Mono<Void> verifySchema() {
        return database.sql("SELECT payload FROM arte_ai_chat_defaults WHERE 1 = 0").then()
                .then(database.sql("SELECT request_digest, payload FROM arte_ai_chat_defaults_receipt WHERE 1 = 0").then())
                .then(database.sql("SELECT payload, claimed_by, expires_ms FROM arte_ai_chat_confirmation WHERE 1 = 0").then())
                .then(database.sql("SELECT version_no, payload FROM arte_ai_chat_confirmation_scope WHERE 1 = 0").then())
                .then(database.sql("""
                        SELECT operation_key, state, accepted_ms, reason, payload, registered_ms, expires_ms, active_key, execution_key
                        FROM arte_ai_chat_command WHERE 1 = 0
                        """).then());
    }

    @Override
    public Mono<StoreOutcome<Conversation>> createConversationOnce(Conversation conversation, String idempotency, String digest) {
        return createLinkedConversation(conversation, idempotency, digest, Mono::empty, ignored -> Mono.empty());
    }

    @Override
    public Mono<StoreOutcome<Conversation>> createLinkedConversation(Conversation conversation, String idempotency, String digest,
                                                                     Supplier<Mono<Void>> requireCurrent,
                                                                     Function<Conversation, Mono<Void>> initialize) {
        return createConversation(conversation, idempotency, digest, requireCurrent, initialize, false);
    }

    @Override
    public boolean supportsConfiguredCreation() {
        return true;
    }

    @Override
    public Mono<StoreOutcome<Conversation>> createConfiguredConversation(Conversation conversation, String idempotency, String digest,
                                                                         Supplier<Mono<Void>> requireCurrent) {
        return createConversation(conversation, idempotency, digest, requireCurrent, ignored -> Mono.empty(), !conversation.resources().isEmpty());
    }

    private Mono<StoreOutcome<Conversation>> createConversation(Conversation conversation, String idempotency, String digest,
                                                                 Supplier<Mono<Void>> requireCurrent,
                                                                 Function<Conversation, Mono<Void>> initialize, boolean checkOnReplay) {
        Objects.requireNonNull(requireCurrent);
        Objects.requireNonNull(initialize);
        ContractChecks.id(idempotency, "idempotencyKey");
        ContractChecks.digest(digest, "requestDigest");
        ContractChecks.require(conversation.state() == Conversation.State.ACTIVE && conversation.version() == 0, "Conversation must be pristine");
        var owner = conversation.owner();
        String ownerKey = ownerKey(owner);
        String command = key(idempotency);
        String id = key(conversation.conversationId());
        return transactions.required(() -> (checkOnReplay ? Mono.defer(requireCurrent) : Mono.<Void>empty())
                        .then(locks.lockKey(key("conversation-creation", ownerKey, command)))
                        .then(reserveCreation(ownerKey, command, digest, id))
                        .flatMap(reserved -> {
                            if (!reserved) {
                                return created(owner, command, digest, true)
                                        .switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)));
                            }
                            return (checkOnReplay ? Mono.<Void>empty() : Mono.defer(requireCurrent))
                                    .then(insertConversation(conversation, id, ownerKey))
                                    .then(Mono.defer(() -> initialize.apply(conversation)))
                                    .thenReturn(StoreOutcome.applied(conversation));
                        }))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    @Override
    public Mono<Void> initialize(Conversation conversation, Settings settings) {
        return transactions.requireWritable().then(Mono.defer(() -> writeDefaults(conversation.conversationId(), new Defaults(1, settings), true)));
    }

    @Override
    public Mono<Defaults> defaults(Conversation conversation) {
        return read(() -> defaults(conversation, false));
    }

    private Mono<Defaults> defaults(Conversation conversation, boolean lock) {
        return database.sql("SELECT payload FROM arte_ai_chat_defaults WHERE conversation_key = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", key(conversation.conversationId())).mapValue(String.class).one().map(payload -> codec.decode(payload, Defaults.class))
                .switchIfEmpty(Mono.fromSupplier(() -> new Defaults(0, new Settings(conversation.chatProfile(), List.of()))));
    }

    @Override
    public Mono<Defaults> appliedDefaults(Conversation conversation, String operation, ApplyDefaults request) {
        String id = commandKey(conversation, "defaults", operation);
        String digest = CanonicalJson.digest(request);
        return read(() -> defaultsReceipt(id, digest, false));
    }

    private Mono<Defaults> defaultsReceipt(String id, String digest, boolean lock) {
        return database.sql("SELECT request_digest, payload FROM arte_ai_chat_defaults_receipt WHERE command_key = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", id).map((row, metadata) -> {
                    if (!digest.equals(row.get("request_digest", String.class))) throw new AdmissionException(AI_IDEMPOTENCY_CONFLICT);
                    return codec.decode(row.get("payload", String.class), Defaults.class);
                }).one();
    }

    @Override
    public Mono<Defaults> applyDefaults(Conversation conversation, String operation, ApplyDefaults request, Supplier<Mono<Void>> requireCurrent) {
        String id = commandKey(conversation, "defaults", operation);
        String digest = CanonicalJson.digest(request);
        return transactions.required(() -> Mono.defer(requireCurrent)
                .then(findConversation(conversation.owner(), conversation.conversationId(), true))
                .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_CONVERSATION_NOT_FOUND)))
                .flatMap(current -> defaultsReceipt(id, digest, true).switchIfEmpty(Mono.defer(() -> {
                    if (current.state() != Conversation.State.ACTIVE) return Mono.error(new AdmissionException(AI_CONVERSATION_NOT_ACTIVE));
                    return defaults(current, true).flatMap(previous -> {
                        if (previous.version() != request.expectedVersion()) return Mono.error(new AdmissionException(AI_VERSION_CONFLICT));
                        var next = new Defaults(previous.version() + 1, request.settings());
                        return writeDefaults(current.conversationId(), next, previous.version() == 0)
                                .then(writeOne(database.sql("""
                                        INSERT INTO arte_ai_chat_defaults_receipt (command_key, request_digest, payload)
                                        VALUES (:id, :digest, :payload)
                                        """).bind("id", id).bind("digest", digest).bind("payload", codec.encode(next))))
                                .thenReturn(next);
                    });
                }))));
    }

    private Mono<Void> writeDefaults(String conversation, Defaults defaults, boolean insert) {
        String sql = insert ? "INSERT INTO arte_ai_chat_defaults (conversation_key, payload) VALUES (:id, :payload)"
                : "UPDATE arte_ai_chat_defaults SET payload = :payload WHERE conversation_key = :id";
        return writeOne(database.sql(sql).bind("id", key(conversation)).bind("payload", codec.encode(defaults)));
    }

    private static String commandKey(Conversation conversation, String domain, String operation) {
        return key("public-chat-v1", domain, ownerKey(conversation.owner()), conversation.conversationId(), ContractChecks.id(operation, "operationKey"));
    }

    @Override
    public Mono<Ticket> saveTicket(Conversation conversation, String ticketId, Plan plan, Instant limit) {
        return transactions.required(() -> execution.databaseTime().flatMap(now -> {
            Instant maximum = now.plusSeconds(120);
            Instant expires = limit.isBefore(maximum) ? limit : maximum;
            if (!expires.isAfter(now)) return Mono.error(new AdmissionException(AI_DEADLINE_EXCEEDED));
            return confirmations.scope(conversation.conversationId(), false).flatMap(scope -> {
                var ticket = new Ticket(ownerKey(conversation.owner()), plan, expires, scope.version());
                return confirmations.save(ticketId, ticket)
                        .thenReturn(ticket);
            });
        }));
    }

    @Override
    public Mono<Ticket> ticket(Conversation conversation, String ticketId) {
        ContractChecks.id(ticketId, "confirmation");
        String owner = ownerKey(conversation.owner());
        return read(() -> execution.databaseTime().flatMap(now -> confirmations.ticket(ticketId, now))
                .filter(ticket -> owner.equals(ticket.ownerKey()) && conversation.conversationId().equals(ticket.plan().intent().conversationId()))
                .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_VERSION_CONFLICT))));
    }

    @Override
    public Mono<ConfirmedScope> confirmedScope(Conversation conversation) {
        return read(() -> confirmations.scope(conversation.conversationId(), false).flatMap(scope -> Mono.justOrEmpty(scope.confirmed())));
    }

    @Override
    public Mono<Boolean> revokeScope(Conversation conversation, long expectedVersion, Supplier<Mono<Void>> requireCurrent) {
        String id = conversation.conversationId();
        return transactions.required(() -> Mono.defer(requireCurrent).then(findConversation(conversation.owner(), id, true))
                .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_CONVERSATION_NOT_FOUND)))
                .then(confirmations.scope(id, true)).flatMap(scope -> {
                    if (scope.confirmed() == null) return Mono.just(true);
                    if (scope.version() != expectedVersion) return Mono.error(new AdmissionException(AI_VERSION_CONFLICT));
                    return confirmations.writeScope(id, scope.version(), null).thenReturn(true);
                }));
    }

    @Override
    public Mono<CommandRecord> register(Conversation conversation, String operation, String digest, String confirmation,
                                         Ticket ticket, Confirmation mode, ExecutionContext context, RegistrationIds ids,
                                         Supplier<Mono<Void>> requireCurrent) {
        String id = commandKey(conversation, "send", operation);
        return transactions.required(() -> Mono.defer(requireCurrent)
                .then(gate(conversation.owner(), conversation.conversationId(), true))
                .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_CONVERSATION_NOT_FOUND)))
                .flatMap(current -> command(conversation, operation, true).doOnNext(previous -> {
                    if (!digest.equals(previous.command().requestDigest())) throw new AdmissionException(AI_IDEMPOTENCY_CONFLICT);
                }).switchIfEmpty(Mono.defer(() -> registerNew(current, id, operation, digest, confirmation, ticket, mode, context, ids)))));
    }

    private Mono<CommandRecord> registerNew(Gate gate, String id, String operation, String digest, String confirmation,
                                            Ticket ticket, Confirmation mode, ExecutionContext context, RegistrationIds ids) {
        var conversation = gate.conversation();
        var plan = ticket.plan();
        var intent = plan.intent();
        String conversationKey = key(conversation.conversationId());
        if (gate.articleImage() && !intent.imageGeneration()) {
            return Mono.error(new AdmissionException(AI_CHAT_SELECTION_NOT_SUPPORTED));
        }
        return execution.databaseTime().flatMap(now -> {
            if (!now.isBefore(ticket.expiresAt()) || !ownerKey(conversation.owner()).equals(ticket.ownerKey())
                    || !conversation.conversationId().equals(intent.conversationId())) return Mono.error(new AdmissionException(AI_VERSION_CONFLICT));
            if (conversation.state() != Conversation.State.ACTIVE) return Mono.error(new AdmissionException(AI_CONVERSATION_NOT_ACTIVE));
            return defaults(conversation, true).flatMap(defaults -> {
                if (conversation.version() != intent.conversationVersion() || defaults.version() != intent.defaultsVersion()) {
                    return Mono.error(new AdmissionException(AI_VERSION_CONFLICT));
                }
                if ((intent.imageGeneration() ? gate.activeMedia() : gate.active()) != null) {
                    return Mono.error(new AdmissionException(AI_CONVERSATION_BUSY));
                }
                return database.sql("SELECT command_key FROM arte_ai_chat_command WHERE active_key = :id FOR UPDATE")
                        .bind("id", conversationKey).mapValue(String.class).one().hasElement().flatMap(pending -> {
                            if (pending) return Mono.error(new AdmissionException(AI_CONVERSATION_BUSY));
                            Instant deadline = registrationDeadline(plan, now, context.deadline());
                            if (!deadline.isAfter(now)) return Mono.error(new AdmissionException(AI_DEADLINE_EXCEEDED));
                            return confirmations.claim(id, confirmation, now)
                                    .then(Mono.defer(() -> applyConfirmation(conversation, ticket, mode, now)))
                                    .then(Mono.defer(() -> insertCommand(conversation, id, operation, digest, plan, context, ids, now, deadline)));
                        });
            });
        });
    }

    private Mono<Void> applyConfirmation(Conversation conversation, Ticket ticket, Confirmation mode, Instant now) {
        if (mode == Confirmation.ONCE) return Mono.empty();
        return confirmations.scope(conversation.conversationId(), true).flatMap(scope -> {
            var plan = ticket.plan();
            if (scope.version() != ticket.scopeVersion()) return Mono.error(new AdmissionException(AI_VERSION_CONFLICT));
            if (plan.reusableScopeDigest() == null) return Mono.error(new AdmissionException(AI_CHAT_SELECTION_NOT_SUPPORTED));
            if (mode == Confirmation.REUSE) {
                return scope.confirmed() != null && scope.confirmed().matches(plan) ? Mono.empty() : Mono.error(new AdmissionException(AI_VERSION_CONFLICT));
            }
            var confirmed = new ConfirmedScope(Math.incrementExact(scope.version()), plan.reusableScopeDigest(), plan.settings(),
                    plan.intent().binding(), plan.fees(), plan.accountRefs(), now);
            return confirmations.writeScope(conversation.conversationId(), scope.version(), confirmed);
        });
    }

    private Mono<CommandRecord> insertCommand(Conversation conversation, String id, String operation, String digest, Plan plan,
                                               ExecutionContext context, RegistrationIds ids, Instant now, Instant deadline) {
        var registered = new Registered(conversation.conversationId(), plan.kind(), plan, digest, ids.executionId(),
                ids.turnId(), ids.downstreamKey(), context.releaseRef(), deadline);
        return writeOne(database.sql("""
                INSERT INTO arte_ai_chat_command (command_key, conversation_key, active_key, execution_key, operation_key,
                    expires_ms, registered_ms, state, payload)
                VALUES (:id, :conversation, :conversation, :execution, :operation, :expires, :registered, 'PENDING', :payload)
                """).bind("id", id).bind("conversation", key(conversation.conversationId())).bind("execution", key(registered.executionId()))
                .bind("operation", operation).bind("expires", deadline.toEpochMilli()).bind("registered", now.toEpochMilli())
                .bind("payload", codec.encode(registered))).thenReturn(CommandRecord.from(registered, operation, State.PENDING, null, null));
    }

    private static Instant registrationDeadline(Plan plan, Instant now, Instant maximum) {
        if (plan.intent().imageGeneration()) {
            return maximum;
        }
        var deadline = now.plusSeconds(plan.intent().timeoutSeconds());
        if (maximum.isBefore(deadline)) deadline = maximum;
        if (plan.kind() == AcceptedExecution.Kind.RUN) {
            var run = now.plus(plan.intent().toolLimits().timeout());
            if (run.isBefore(deadline)) deadline = run;
        }
        return deadline;
    }

    @Override
    public Mono<CommandRecord> readCommand(Conversation conversation, String operation) {
        return read(() -> command(conversation, operation, false));
    }

    private Mono<CommandRecord> command(Conversation conversation, String operation, boolean lock) {
        String keyColumn = operation == null ? "active_key" : "command_key";
        String id = operation == null ? key(conversation.conversationId()) : commandKey(conversation, "send", operation);
        return command(key(conversation.conversationId()), keyColumn, id, lock);
    }

    private Mono<CommandRecord> command(String conversation, String keyColumn, String id, boolean lock) {
        return database.sql(COMMAND_SELECT + " AND " + keyColumn + " = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("conversation", conversation).bind("id", id).map((row, metadata) -> command(row)).one();
    }

    @Override
    public Mono<Registered> acceptedExecution(Conversation conversation, String executionId) {
        return read(() -> command(key(conversation.conversationId()), "execution_key", key(executionId), false)
                .filter(record -> record.status().state() == State.ACCEPTED)
                .map(CommandRecord::command));
    }

    @Override
    public Mono<List<Status>> recentCommands(Conversation conversation) {
        return read(() -> database.sql(COMMAND_SELECT + " ORDER BY registered_ms DESC, command_key DESC LIMIT 10")
                .bind("conversation", key(conversation.conversationId())).map((row, metadata) -> command(row).status()).all().collectList());
    }

    private CommandRecord command(Row row) {
        var payload = codec.decode(row.get("payload", String.class), Registered.class);
        return CommandRecord.from(payload, row.get("operation_key", String.class), State.valueOf(row.get("state", String.class)),
                row.get("accepted_ms", Long.class), row.get("reason", String.class));
    }

    @Override
    public Mono<CommandRecord> close(Conversation conversation, String operation, String reason, boolean onlyExpired,
                                     Supplier<Mono<Void>> requireCurrent) {
        String id = commandKey(conversation, "send", operation);
        String conversationKey = key(conversation.conversationId());
        return transactions.required(() -> Mono.defer(requireCurrent)
                .then(gate(conversation.owner(), conversation.conversationId(), true))
                .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_CONVERSATION_NOT_FOUND)))
                .then(Mono.defer(() -> closeCommand(conversationKey, id, reason, onlyExpired))));
    }

    private Mono<CommandRecord> closeCommand(String conversation, String id, String reason, boolean onlyExpired) {
        return command(conversation, "command_key", id, true).flatMap(current -> {
            if (current.status().state() != State.PENDING) return Mono.just(current);
            var canClose = onlyExpired ? execution.databaseTime().map(now -> !now.isBefore(current.command().deadline())) : Mono.just(true);
            return canClose.flatMap(expired -> {
                if (!expired) return Mono.just(current);
                var closed = current.command().withoutInput();
                return writeOne(database.sql("""
                        UPDATE arte_ai_chat_command SET state = 'NOT_ACCEPTED', reason = :reason, active_key = NULL, payload = :payload
                        WHERE command_key = :id AND conversation_key = :conversation AND state = 'PENDING'
                        """).bind("id", id).bind("conversation", conversation).bind("reason", reason).bind("payload", codec.encode(closed)))
                        .thenReturn(CommandRecord.from(closed, current.status().operationKey(), State.NOT_ACCEPTED, null, reason));
            });
        });
    }

    @Override
    public Mono<Integer> expire(int batch) {
        return execution.databaseTime().flatMap(now -> database.sql("""
                        SELECT conversation_key, command_key FROM arte_ai_chat_command
                        WHERE state = 'PENDING' AND expires_ms <= :now ORDER BY expires_ms, command_key LIMIT :batch
                        """).bind("now", now.toEpochMilli()).bind("batch", batch).map((row, metadata) ->
                        new ExpiringCommand(row.get("conversation_key", String.class), row.get("command_key", String.class)))
                .all().collectList().flatMap(overdue -> Flux.fromIterable(overdue).concatMap(item -> transactions.required(() -> database.sql("""
                                        SELECT id_key FROM arte_ai_conversation WHERE id_key = :id FOR UPDATE
                                        """).bind("id", item.conversation()).mapValue(String.class).one()
                                .then(Mono.defer(() -> closeCommand(item.conversation(), item.command(), AI_DEADLINE_EXCEEDED.name(), true)))))
                        .then(Mono.defer(() -> confirmations.expireTickets(now, batch))).thenReturn(overdue.size())));
    }

    /**
     * 扫描发现的候选命令与需要先锁定的会话行。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 04:58 ✾
     */
    private record ExpiringCommand(String conversation, String command) {
    }

    private Mono<Boolean> reserveCreation(String owner, String command, String digest, String id) {
        // 先插入幂等记录，重复时再锁定实存记录。查锁不存在的键会锁住相邻请求共用的主键间隙。
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_conversation_creation (owner_key, command_key, request_digest, conversation_key)
                        VALUES (:owner, :command, :digest, :id)
                        """).bind("owner", owner).bind("command", command).bind("digest", digest).bind("id", id))
                .thenReturn(true).onErrorReturn(DuplicateKeyException.class, false);
    }

    private Mono<Void> insertConversation(Conversation conversation, String id, String owner) {
        var at = conversation.createdAt();
        long micros = Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000), at.getNano() / 1_000);
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_conversation (id_key, owner_key, version_no, workspace_snapshot)
                        VALUES (:id, :owner, 0, :payload)
                        """).bind("id", id).bind("owner", owner).bind("payload", codec.encode(conversation)))
                .then(writeOne(database.sql("""
                        INSERT INTO arte_ai_conversation_metadata (id_key, owner_key, conversation_id, title, active,
                            metadata_version, pinned, title_manually_edited, auto_title_resolved,
                            user_message_count, sort_micros, created_micros, statistics_ready)
                        VALUES (:id, :owner, :conversation, :title, TRUE, 0, FALSE, FALSE, FALSE, 0, :at, :at, TRUE)
                        """).bind("id", id).bind("owner", owner).bind("conversation", conversation.conversationId())
                        .bind("title", conversation.title()).bind("at", micros)));
    }

    @Override
    public Mono<StoreOutcome<Conversation>> linkedCreation(ExecutionOwner owner, String idempotency, String digest) {
        ContractChecks.id(idempotency, "idempotencyKey");
        ContractChecks.digest(digest, "requestDigest");
        return created(owner, key(idempotency), digest, false)
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<StoreOutcome<Conversation>> created(ExecutionOwner owner, String command, String digest, boolean current) {
        String ownerKey = ownerKey(owner);
        return database.sql("""
                        SELECT r.request_digest, r.conversation_key, c.owner_key, c.workspace_snapshot
                        FROM arte_ai_conversation_creation r LEFT JOIN arte_ai_conversation c ON c.id_key = r.conversation_key
                        WHERE r.owner_key = :owner AND r.command_key = :command
                        """ + (current ? " FOR UPDATE" : "")).bind("owner", ownerKey).bind("command", command)
                .map((row, metadata) -> {
                    require(digest.equals(row.get("request_digest", String.class)), IDEMPOTENCY_CONFLICT);
                    var payload = row.get("workspace_snapshot", String.class);
                    require(payload != null && ownerKey.equals(row.get("owner_key", String.class)), NOT_FOUND);
                    var conversation = codec.decode(payload, Conversation.class);
                    require(owner.equals(conversation.owner()) && key(conversation.conversationId()).equals(row.get("conversation_key", String.class)), NOT_FOUND);
                    return StoreOutcome.replayed(conversation);
                }).one();
    }

    @Override
    public Mono<Conversation> findConversation(ExecutionOwner owner, String id) {
        return findConversation(owner, id, false);
    }

    @Override
    public Mono<ConversationList.Item> conversationMetadata(ExecutionOwner owner, String conversationId) {
        return metadata.find(owner, conversationId);
    }

    @Override
    public Mono<ConversationList.Page> conversationList(ExecutionOwner owner, ConversationList.Query query) {
        return metadata.list(owner, query);
    }

    @Override
    public Mono<ConversationList.Window> conversationWindow(ExecutionOwner owner, ConversationList.WindowQuery query) {
        return metadata.window(owner, query);
    }

    @Override
    public Mono<ConversationList.CommandResult> conversationMetadataReceipt(ExecutionOwner owner, String command) {
        return metadata.receipt(owner, command);
    }

    @Override
    public Mono<StoreOutcome<ConversationList.Receipt>> changeConversationMetadata(ExecutionOwner owner, ConversationList.Command command) {
        return metadata.change(owner, command);
    }

    private Mono<Conversation> findConversation(ExecutionOwner owner, String id, boolean lock) {
        ContractChecks.id(id, "conversationId");
        return database.sql("SELECT workspace_snapshot FROM arte_ai_conversation WHERE id_key = :id AND owner_key = :owner" + (lock ? " FOR UPDATE" : ""))
                .bind("id", key(id)).bind("owner", ownerKey(owner)).mapValue(String.class).one()
                .map(payload -> ownedConversation(owner, payload)).doOnNext(conversation -> {
                    if (!id.equals(conversation.conversationId())) throw new IllegalStateException("Conversation identity mismatch");
                });
    }

    @Override
    public Mono<ConversationExecutionState> conversationExecutionState(ExecutionOwner owner, String id) {
        return read(() -> gate(owner, id, false).flatMap(gate -> {
            Mono<java.util.Optional<ConversationExecutionState.ActiveExecution>> chat = gate.active() == null
                    ? Mono.just(java.util.Optional.empty()) : activeExecution(gate).singleOptional();
            Mono<MediaDisplay> media = gate.activeMedia() == null ? Mono.empty() : database.sql("""
                    SELECT i.workspace_snapshot, t.phase, t.observe_until, t.save_until, d.delivery_state, d.origin FROM arte_ai_invocation i
                    LEFT JOIN arte_ai_media_remote_task t ON t.invocation_key = i.id_key
                    LEFT JOIN arte_ai_media_delivery d ON d.invocation_key = i.id_key
                    WHERE i.id_key = :id AND i.owner_key = :owner
                    """).bind("id", gate.activeMedia()).bind("owner", ownerKey(owner)).map((row, metadata) -> {
                Invocation invocation = codec.decode(row.get("workspace_snapshot", String.class), Invocation.class);
                if (invocation.request().kind() != com.arte.ai.pojo.control.CapabilityDescriptor.Kind.MEDIA
                        || invocation.conversation() == null || !id.equals(invocation.conversation().conversationId())) {
                    throw new IllegalStateException("Media invocation scope mismatch");
                }
                return new MediaDisplay(invocation.request().context().executionId(), invocation.state(), row.get("phase", String.class),
                        row.get("observe_until", Long.class), row.get("delivery_state", String.class),
                        new ConversationExecutionState.MediaProgress(row.get("origin", String.class), row.get("save_until", Long.class),
                                invocation.acceptedAt().toEpochMilli()));
            }).one();
            return chat.flatMap(active -> media.singleOptional().flatMap(image -> {
                Mono<String> latest = gate.articleImage() ? image.map(value -> Mono.just(value.id()))
                        .orElseGet(() -> latestMediaInvocation(id)) : Mono.empty();
                return latest.singleOptional().flatMap(recent -> execution.databaseTime().map(now ->
                    new ConversationExecutionState(id, gate.conversation().version(), active.orElse(null), now,
                            image.map(MediaDisplay::id).orElse(null), image.map(value -> value.label(now)).orElse(null),
                            recent.orElse(null), image.map(MediaDisplay::progress).orElse(null))));
            }));
        }));
    }

    private Mono<String> latestMediaInvocation(String conversation) {
        return database.sql("""
                    SELECT workspace_snapshot FROM arte_ai_turn WHERE conversation_key = :id AND turn_kind = 'MEDIA'
                    ORDER BY sequence_no DESC LIMIT 1
                    """).bind("id", key(conversation)).mapValue(String.class).one()
                .map(payload -> decodeTurn(conversation, payload).invocationIds().getLast());
    }

    private record MediaDisplay(String id, Invocation.State state, String phase, Long observeUntil, String delivery,
                                ConversationExecutionState.MediaProgress progress) {
        private String label(Instant now) {
            if (delivery != null && ResultEgress.QUERY_STATES.contains(delivery)) return delivery;
            if ("SUCCEEDED".equals(phase)) {
                if ("WAITING_POLICY".equals(delivery)) return "WAITING_DOWNLOAD_POLICY";
                if ("RETRYING".equals(delivery)) return "RETRYING_DOWNLOAD";
                return "SAVING";
            }
            if (observeUntil != null && now.toEpochMilli() >= observeUntil) {
                return "REMOTE_RECONCILING";
            }
            return switch (phase == null ? "" : phase) {
                case "PENDING" -> "REMOTE_PENDING";
                case "RUNNING" -> "REMOTE_RUNNING";
                case "UNKNOWN" -> "REMOTE_RECONCILING";
                default -> state == Invocation.State.RUNNING ? "GENERATING" : "QUEUED";
            };
        }
    }

    @Override
    public Mono<List<Turn>> recentChatTurns(ExecutionOwner owner, String id, long version, int limit) {
        return read(() -> gate(owner, id, false).flatMap(gate -> {
            if (version != gate.conversation().version()) {
                return Mono.error(new AdmissionException(AI_VERSION_CONFLICT));
            }
            return database.sql("""
                            SELECT workspace_snapshot FROM arte_ai_turn WHERE conversation_key = :id AND turn_kind = 'CHAT'
                            ORDER BY sequence_no DESC LIMIT :limit
                            """).bind("id", key(id)).bind("limit", limit).mapValue(String.class).all()
                    .map(payload -> codec.decode(payload, Turn.class)).collectList();
        }));
    }

    private Mono<Gate> gate(ExecutionOwner owner, String id, boolean lock) {
        ContractChecks.id(id, "conversationId");
        return database.sql("""
                SELECT c.version_no, c.active_invocation, c.active_kind, c.active_media_invocation, c.workspace_snapshot,
                       (SELECT m.purpose FROM arte_ai_conversation_metadata m WHERE m.id_key = c.id_key) AS purpose
                        FROM arte_ai_conversation c WHERE c.id_key = :id AND c.owner_key = :owner
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", key(id)).bind("owner", ownerKey(owner)).map((row, metadata) -> {
                    var conversation = ownedConversation(owner, row.get("workspace_snapshot", String.class));
                    if (!id.equals(conversation.conversationId()) || conversation.version() != row.get("version_no", Long.class))
                        throw new IllegalStateException("Conversation execution version or identity mismatch");
            return new Gate(conversation, row.get("active_invocation", String.class), row.get("active_kind", String.class),
                    row.get("active_media_invocation", String.class), "ARTICLE_IMAGE".equals(row.get("purpose", String.class)));
                }).one();
    }

    private Mono<ConversationExecutionState.ActiveExecution> activeExecution(Gate gate) {
        String conversation = gate.conversation().conversationId();
        var owner = gate.conversation().owner();
        var candidate = switch (gate.kind() == null ? "" : gate.kind()) {
            case "INVOCATION" -> database.sql("SELECT workspace_snapshot FROM arte_ai_invocation WHERE id_key = :id")
                    .bind("id", gate.active()).mapValue(String.class).one().map(payload -> {
                        var invocation = codec.decode(payload, Invocation.class);
                        var context = invocation.request().context();
                        var link = invocation.conversation();
                        if (!gate.active().equals(key(context.executionId())) || !owner.equals(ExecutionOwners.from(context))
                                || context.parentExecutionId() != null || link == null || !conversation.equals(link.conversationId()))
                            throw new IllegalStateException("Conversation active invocation mismatch");
                        return new ActiveCandidate(AnswerCandidate.invocation(context.executionId()), link.turnId(), ConversationExecutionState.Kind.INVOCATION);
                    });
            case "TOOL_CHAT_RUN" -> database.sql("""
                            SELECT r.owner_key, r.state_digest, r.state_snapshot, r.version, l.conversation_id, l.turn_id
                            FROM arte_ai_tool_chat_run r JOIN arte_ai_tool_chat_link l ON l.run_key = r.run_key WHERE r.run_key = :id
                            """).bind("id", gate.active()).map((row, metadata) -> {
                        var run = execution.decode(row.get("state_snapshot", String.class), row.get("state_digest", String.class), ToolChatRun.class);
                        if (!gate.active().equals(key(run.runId())) || !owner.equals(run.owner()) || !ownerKey(owner).equals(row.get("owner_key", String.class))
                                || run.version() != row.get("version", Long.class) || !conversation.equals(row.get("conversation_id", String.class)))
                            throw new IllegalStateException("Conversation active run mismatch");
                        return new ActiveCandidate(AnswerCandidate.run(run.runId()), row.get("turn_id", String.class), ConversationExecutionState.Kind.RUN);
                    }).one();
            default -> Mono.<ActiveCandidate>error(new IllegalStateException("Unknown conversation active execution kind"));
        };
        return candidate.flatMap(active -> turn(conversation, active.turnId()).filter(turn -> turn.candidates().contains(active.answer()))
                        .map(turn -> new ConversationExecutionState.ActiveExecution(active.kind(), active.answer().executionId())))
                .switchIfEmpty(Mono.error(new IllegalStateException("Conversation active candidate is missing")));
    }

    @Override
    public Mono<ConversationPage<Conversation>> listConversations(ExecutionOwner owner, long current, long size) {
        long offset = pageOffset(current, size);
        String ownerKey = ownerKey(owner);
        String visible = """
                FROM arte_ai_conversation c WHERE c.owner_key = :owner AND NOT EXISTS (
                    SELECT 1 FROM arte_ai_conversation_metadata m WHERE m.id_key = c.id_key AND m.purpose = 'ARTICLE_IMAGE'
                )
                """;
        return read(() -> database.sql("SELECT COUNT(*) " + visible)
                .bind("owner", ownerKey).mapValue(Long.class).one()
                .flatMap(total -> (offset >= total ? Mono.just(List.<Conversation>of()) : database.sql(
                                "SELECT c.workspace_snapshot " + visible + " ORDER BY c.id_key LIMIT :size OFFSET :offset")
                        .bind("owner", ownerKey).bind("size", size).bind("offset", offset).mapValue(String.class)
                        .all().map(payload -> ownedConversation(owner, payload)).collectList())
                        .map(records -> new ConversationPage<>(current, size, total, records))));
    }

    @Override
    public Mono<StoreOutcome<ConversationPage<Turn>>> listTurns(ExecutionOwner owner, String conversation, long version, long current, long size) {
        ContractChecks.range(version, "expectedVersion", 0, Long.MAX_VALUE);
        long offset = pageOffset(current, size);
        String id = key(conversation);
        return read(() -> findConversation(owner, conversation).switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND))).flatMap(value -> {
                    require(value.version() == version, VERSION_CONFLICT);
                    return database.sql("SELECT COUNT(*) FROM arte_ai_turn WHERE conversation_key = :id").bind("id", id).mapValue(Long.class).one();
                }).flatMap(total -> (offset >= total ? Mono.just(List.<Turn>of()) : database.sql("""
                                SELECT workspace_snapshot FROM arte_ai_turn WHERE conversation_key = :id ORDER BY sequence_no LIMIT :size OFFSET :offset
                                """).bind("id", id).bind("size", size).bind("offset", offset).mapValue(String.class)
                        .all().map(payload -> decodeTurn(conversation, payload)).collectList())
                        .map(records -> StoreOutcome.applied(new ConversationPage<>(current, size, total, records)))))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    @Override
    public Mono<Long> nextTurnSequence(ExecutionOwner owner, String id) {
        return read(() -> findConversation(owner, id).flatMap(conversation ->
                database.sql("SELECT COALESCE(MAX(sequence_no), 0) FROM arte_ai_turn WHERE conversation_key = :id")
                        .bind("id", key(id)).mapValue(Long.class).one().map(Math::incrementExact)));
    }

    @Override
    public Mono<Turn> findTurn(ExecutionOwner owner, String conversation, String id) {
        ContractChecks.id(id, "turnId");
        return read(() -> findConversation(owner, conversation).flatMap(value -> turn(conversation, id, false)));
    }

    private Mono<Turn> turn(String conversation, String id) {
        return turn(conversation, id, false);
    }

    @Override
    public Mono<Turn> lockActiveTurn(ExecutionOwner owner, String conversation, String id) {
        ContractChecks.id(id, "turnId");
        return transactions.requireWritable().then(Mono.defer(() -> findConversation(owner, conversation, true)
                .filter(value -> value.state() == Conversation.State.ACTIVE).flatMap(value -> turn(conversation, id, true))));
    }

    private Mono<Turn> turn(String conversation, String id, boolean lock) {
        return database.sql("SELECT workspace_snapshot FROM arte_ai_turn WHERE id_key = :id AND conversation_key = :conversation"
                        + (lock ? " FOR UPDATE" : ""))
                .bind("id", key(id)).bind("conversation", key(conversation)).mapValue(String.class).one()
                .map(payload -> decodeTurn(conversation, payload)).doOnNext(turn -> {
                    if (!id.equals(turn.turnId())) throw new IllegalStateException("Turn identity mismatch");
                });
    }

    private Conversation ownedConversation(ExecutionOwner owner, String payload) {
        var conversation = codec.decode(payload, Conversation.class);
        if (!owner.equals(conversation.owner())) throw new IllegalStateException("Conversation owner mismatch");
        return conversation;
    }

    private Turn decodeTurn(String conversation, String payload) {
        var turn = codec.decode(payload, Turn.class);
        if (!conversation.equals(turn.conversationId())) throw new IllegalStateException("Turn does not match conversation");
        return turn;
    }

    private <T> Mono<T> read(Supplier<Mono<T>> work) {
        return transactions.isTransactionActive().flatMap(active -> active ? Mono.defer(work) : transactions.readOnly(work));
    }

    private static long pageOffset(long current, long size) {
        ContractChecks.range(current, "current", 1, Long.MAX_VALUE);
        ContractChecks.range(size, "size", 1, 100);
        try {
            return Math.multiplyExact(current - 1, size);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Pagination offset exceeds range", overflow);
        }
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    /**
     * 会话快照及该版本下保存的活动执行引用。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 00:28 ✾
     */
    private record Gate(Conversation conversation, String active, String kind, String activeMedia, boolean articleImage) {
    }

    /**
     * 从活动执行记录解析的候选及关联轮次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 00:28 ✾
     */
    private record ActiveCandidate(AnswerCandidate answer, String turnId, ConversationExecutionState.Kind kind) {}
}
