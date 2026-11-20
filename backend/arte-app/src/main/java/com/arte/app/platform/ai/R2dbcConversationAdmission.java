package com.arte.app.platform.ai;

import com.arte.ainew.application.conversation.ConversationExecutionPolicy;
import com.arte.ainew.application.conversation.ConversationText;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.conversation.AnswerCandidate;
import com.arte.ainew.pojo.conversation.Conversation;
import com.arte.ainew.pojo.conversation.Turn;
import com.arte.ainew.pojo.entry.ChatCommands;
import com.arte.ainew.pojo.execution.ExecutionCommands.Accept;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.ToolChatRun;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.*;
import static com.arte.core.enums.ResultCodeEnum.*;

/**
 * 在模型及工具 Run 的受理事务中接管会话占用、保存轮次并确认已注册的聊天命令。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:15 ✾
 */
final class R2dbcConversationAdmission {
    private final DatabaseClient database;
    private final ExecutionRecordCodec codec;
    private final R2dbcBudgetSettlementService execution;
    private final R2dbcExecutionOutboxStore locks;
    private final boolean commandGateEnabled;

    R2dbcConversationAdmission(DatabaseClient database, ExecutionRecordCodec codec, R2dbcBudgetSettlementService execution,
                               R2dbcExecutionOutboxStore locks, boolean commandGateEnabled) {
        this.database = database;
        this.codec = codec;
        this.execution = execution;
        this.locks = locks;
        this.commandGateEnabled = commandGateEnabled;
    }

    Mono<Instant> claim(Accept command, ExecutionOwner owner) {
        var candidate = command.invocation();
        var link = candidate.conversation();
        var actor = candidate.request().context();
        return lockConversation(link.conversationId(), owner, link.conversationVersion(), OWNER_MISMATCH)
                .flatMap(conversation -> execution.databaseTime().flatMap(acceptedAt ->
                        confirmCommand(actor, command.turn().turnId(), AcceptedExecution.Kind.INVOCATION, conversation, acceptedAt)
                                .then(saveTurn(command, conversation))
                                .flatMap(title -> occupy(conversation, title, actor.executionId(), "INVOCATION")).thenReturn(acceptedAt)));
    }

    Mono<Void> claimRun(ToolChatRunSnapshot snapshot, ToolChatRun run, Turn turn, long version) {
        var history = snapshot.initialContext().history();
        var answer = AnswerCandidate.run(run.runId());
        return lockConversation(turn.conversationId(), run.owner(), version, NOT_FOUND).flatMap(conversation ->
                confirmCommand(snapshot.context(), turn.turnId(), AcceptedExecution.Kind.RUN, conversation, run.acceptedAt())
                        .then(Mono.defer(() -> {
                            require(history == null || history.conversationId().equals(turn.conversationId()) && history.conversationVersion() == version,
                                    INVALID_STATE);
                            require(!turn.candidates().isEmpty() && turn.candidates().getLast().equals(answer), INVALID_STATE);
                            var messages = snapshot.initialContext().messages();
                            require(!messages.isEmpty() && turn.userMessage().equals(messages.getLast()), INVALID_STATE);
                            return saveRunTurn(conversation, turn, answer);
                        })).flatMap(title -> occupy(conversation, title, run.runId(), "TOOL_CHAT_RUN")));
    }

    private Mono<Conversation> lockConversation(String conversationId, ExecutionOwner owner, long version, StoreOutcome.Code scopeMismatch) {
        return database.sql("""
                SELECT owner_key, version_no, active_invocation, workspace_snapshot
                FROM arte_ai_conversation WHERE id_key = :id FOR UPDATE
                """).bind("id", key(conversationId)).map((row, metadata) -> {
                    var conversation = codec.decode(row.get("workspace_snapshot", String.class), Conversation.class);
                    require(conversationId.equals(conversation.conversationId())
                            && owner.equals(conversation.owner()) && ownerKey(owner).equals(row.get("owner_key", String.class)), scopeMismatch);
                    require(conversation.state() == Conversation.State.ACTIVE, INVALID_STATE);
                    require(conversation.version() == version && row.get("version_no", Long.class) == version, VERSION_CONFLICT);
                    require(row.get("active_invocation", String.class) == null, CONVERSATION_BUSY);
                    return conversation;
                }).one().switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)));
    }

    private Mono<Void> occupy(Conversation conversation, String title, String executionId, String kind) {
        return execution.databaseTime().flatMap(now -> {
            var advanced = new Conversation(conversation.conversationId(), conversation.owner(), title,
                    Math.incrementExact(conversation.version()), conversation.chatProfile(), conversation.resources(),
                    conversation.state(), conversation.createdAt(),
                    now.isBefore(conversation.updatedAt()) ? conversation.updatedAt() : now);
            return writeOne(database.sql("""
                    UPDATE arte_ai_conversation SET version_no = :version, active_invocation = :active,
                        active_kind = :kind, workspace_snapshot = :snapshot WHERE id_key = :id
                    """).bind("id", key(conversation.conversationId())).bind("version", advanced.version())
                    .bind("active", key(executionId)).bind("kind", kind).bind("snapshot", codec.encode(advanced)));
        });
    }

    private Mono<Void> confirmCommand(ExecutionContext actor, String turnId, AcceptedExecution.Kind kind, Conversation conversation, Instant acceptedAt) {
        if (!commandGateEnabled) return Mono.empty();
        String conversationKey = key(conversation.conversationId());
        String executionKey = key(actor.executionId());
        return database.sql("""
                        SELECT state, payload FROM arte_ai_chat_command
                        WHERE conversation_key = :conversation AND execution_key = :execution FOR UPDATE
                        """).bind("conversation", conversationKey).bind("execution", executionKey).map((row, metadata) -> {
                    var registered = codec.decode(row.get("payload", String.class), ChatCommands.Registered.class);
                    if (!conversation.conversationId().equals(registered.conversationId()) || !actor.executionId().equals(registered.executionId())
                            || !turnId.equals(registered.turnId()) || !actor.idempotencyKey().equals(registered.downstreamKey())
                            || registered.kind() != kind) throw new AdmissionException(AI_IDEMPOTENCY_CONFLICT);
                    if (!ChatCommands.State.PENDING.name().equals(row.get("state", String.class))) throw new AdmissionException(AI_DEADLINE_EXCEEDED);
                    return registered;
                }).one().flatMap(registered -> execution.databaseTime().flatMap(now -> {
                    if (!now.isBefore(registered.deadline())) return Mono.error(new AdmissionException(AI_DEADLINE_EXCEEDED));
                    return writeOne(database.sql("""
                            UPDATE arte_ai_chat_command SET state = 'ACCEPTED', accepted_ms = :time, active_key = NULL, payload = :payload
                            WHERE execution_key = :id AND state = 'PENDING'
                            """).bind("id", executionKey).bind("time", acceptedAt.toEpochMilli())
                            .bind("payload", codec.encode(registered.withoutInput()))).thenReturn(true);
                })).switchIfEmpty(Mono.defer(() -> requireLegacyChatSettings(conversation, conversationKey).thenReturn(true))).then();
    }

    private Mono<Void> requireLegacyChatSettings(Conversation conversation, String conversationKey) {
        var legacy = new ChatCommands.Settings(conversation.chatProfile(), List.of());
        return database.sql("SELECT active_key FROM arte_ai_chat_command WHERE active_key = :id FOR UPDATE")
                .bind("id", conversationKey).mapValue(String.class).one().hasElement().flatMap(pending -> {
                    if (pending) return Mono.error(new AdmissionException(AI_CONVERSATION_BUSY));
                    return database.sql("SELECT payload FROM arte_ai_chat_defaults WHERE conversation_key = :id FOR UPDATE")
                            .bind("id", conversationKey).mapValue(String.class).one()
                            .map(payload -> codec.decode(payload, ChatCommands.Defaults.class).settings()).defaultIfEmpty(legacy)
                            .doOnNext(settings -> {
                                if (!legacy.equals(settings)) throw new AdmissionException(AI_CONVERSATION_CONFIGURATION_NOT_SUPPORTED);
                            }).then();
                });
    }

    private Mono<String> saveTurn(Accept command, Conversation conversation) {
        var invocation = command.invocation();
        var turn = command.turn();
        String conversationKey = key(conversation.conversationId());
        String turnKey = key(turn.turnId());
        var answer = AnswerCandidate.invocation(invocation.request().context().executionId());
        return locks.lockKey(key("turn-id", turn.turnId()))
                .then(latestSequence(conversationKey))
                .flatMap(latest -> loadTurn(turnKey, true)
                        .flatMap(previous -> replaceTurn(invocation, conversation, turn, previous, latest, answer)
                                .then(writeOne(database.sql("UPDATE arte_ai_turn SET workspace_snapshot = :snapshot WHERE id_key = :id")
                                        .bind("id", turnKey).bind("snapshot", codec.encode(turn)))).thenReturn(conversation.title()))
                        .switchIfEmpty(Mono.defer(() -> {
                            require(invocation.replacesInvocationId() == null, INVALID_STATE);
                            require(turn.version() == 0 && turn.selectedCandidate() == null && turn.candidates().equals(List.of(answer))
                                    && turn.sequence() == Math.incrementExact(latest), VERSION_CONFLICT);
                            return insertTurn(conversation, turn, conversationKey, turnKey);
                        })));
    }

    private Mono<String> saveRunTurn(Conversation conversation, Turn turn, AnswerCandidate answer) {
        String conversationKey = key(conversation.conversationId());
        String turnKey = key(turn.turnId());
        return locks.lockKey(key("turn-id", turn.turnId())).then(loadTurn(turnKey, true)).flatMap(previous -> {
            var candidates = new ArrayList<>(previous.candidates());
            candidates.add(answer);
            require(turn.equals(Turn.typed(previous.turnId(), previous.conversationId(), previous.sequence(), previous.parentTurnId(),
                    previous.supersedesTurnId(), previous.userMessage(), candidates, previous.effectiveCandidate(),
                    Math.incrementExact(previous.version()), previous.createdAt(), turn.updatedAt())), VERSION_CONFLICT);
            return writeOne(database.sql("UPDATE arte_ai_turn SET workspace_snapshot = :snapshot WHERE id_key = :id")
                    .bind("id", turnKey).bind("snapshot", codec.encode(turn))).thenReturn(conversation.title());
        }).switchIfEmpty(Mono.defer(() -> {
            require(turn.version() == 0 && turn.selectedCandidate() == null && turn.candidates().equals(List.of(answer)), INVALID_STATE);
            return latestSequence(conversationKey).flatMap(latest -> {
                require(turn.sequence() == Math.incrementExact(latest), VERSION_CONFLICT);
                return requireSameConversation(turn.parentTurnId(), turn.conversationId())
                        .then(requireSameConversation(turn.supersedesTurnId(), turn.conversationId()))
                        .then(insertTurn(conversation, turn, conversationKey, turnKey));
            });
        }));
    }

    private Mono<Void> requireSameConversation(String turnId, String conversationId) {
        if (turnId == null) return Mono.empty();
        return loadTurn(key(turnId), false).filter(turn -> conversationId.equals(turn.conversationId()))
                .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).then();
    }

    private Mono<Turn> loadTurn(String turnKey, boolean lock) {
        return database.sql("SELECT workspace_snapshot FROM arte_ai_turn WHERE id_key = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", turnKey).mapValue(String.class).one().map(payload -> codec.decode(payload, Turn.class));
    }

    private Mono<Long> latestSequence(String conversationKey) {
        return database.sql("""
                SELECT sequence_no FROM arte_ai_turn WHERE conversation_key = :id ORDER BY sequence_no DESC LIMIT 1 FOR UPDATE
                """).bind("id", conversationKey).mapValue(Long.class).one().defaultIfEmpty(0L);
    }

    private Mono<String> insertTurn(Conversation conversation, Turn turn, String conversationKey, String turnKey) {
        return writeOne(database.sql("""
                INSERT INTO arte_ai_turn (id_key, conversation_key, sequence_no, workspace_snapshot)
                VALUES (:id, :conversation, :sequence, :snapshot)
                """).bind("id", turnKey).bind("conversation", conversationKey).bind("sequence", turn.sequence())
                .bind("snapshot", codec.encode(turn))).then(userMessage(conversation, turn, conversationKey));
    }

    private Mono<Void> replaceTurn(Invocation candidate, Conversation conversation, Turn next, Turn previous, long latest, AnswerCandidate answer) {
        String sourceId = candidate.replacesInvocationId();
        require(sourceId != null && previous.invocationIds().contains(sourceId) && previous.sequence() == latest, INVALID_STATE);
        return database.sql("SELECT workspace_snapshot FROM arte_ai_invocation WHERE id_key = :id")
                .bind("id", key(sourceId)).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> rejected(RECONCILIATION_REQUIRED)))
                .map(payload -> codec.decode(payload, Invocation.class)).doOnNext(source -> {
                    var link = source.conversation();
                    require(link != null && link.turnId().equals(previous.turnId()) && link.conversationId().equals(conversation.conversationId())
                            && conversation.owner().equals(ExecutionOwners.from(source.request().context()))
                            && source.state().terminal() && (source.state() != Invocation.State.UNKNOWN
                            || ConversationExecutionPolicy.ordinaryText(source, conversation, previous) && candidate.ordinaryTextRequest()),
                            RECONCILIATION_REQUIRED);
                    var input = source.request();
                    var request = candidate.request();
                    require(input.kind() == request.kind() && input.capability().equals(request.capability()) && input.binding().equals(request.binding())
                            && input.input().equals(request.input())
                            && Objects.equals(input.context().budgetRef(), request.context().budgetRef()), INVALID_STATE);
                    require(previous.conversationId().equals(next.conversationId()) && previous.sequence() == next.sequence()
                            && next.version() == Math.incrementExact(previous.version()) && previous.userMessage().equals(next.userMessage())
                            && Objects.equals(previous.parentTurnId(), next.parentTurnId()) && Objects.equals(previous.supersedesTurnId(), next.supersedesTurnId())
                            && next.candidates().size() == previous.candidates().size() + 1
                            && next.candidates().subList(0, previous.candidates().size()).equals(previous.candidates())
                            && next.candidates().getLast().equals(answer) && next.createdAt().equals(previous.createdAt())
                            && Objects.equals(next.selectedCandidate(), previous.effectiveCandidate()), VERSION_CONFLICT);
                }).then();
    }

    private Mono<String> userMessage(Conversation conversation, Turn turn, String conversationKey) {
        return database.sql("""
                        SELECT title, title_manually_edited, auto_title_resolved
                        FROM arte_ai_conversation_metadata WHERE id_key = :id AND owner_key = :owner FOR UPDATE
                        """).bind("id", conversationKey).bind("owner", ownerKey(conversation.owner())).map((row, metadata) ->
                        new Title(row.get("title", String.class), Boolean.TRUE.equals(row.get("title_manually_edited", Boolean.class)),
                                Boolean.TRUE.equals(row.get("auto_title_resolved", Boolean.class)))).one()
                .flatMap(title -> {
                    String fact = key("USER", turn.userMessage().messageId());
                    return database.sql("""
                                    SELECT generated_micros FROM arte_ai_conversation_message_fact
                                    WHERE conversation_key = :id AND fact_key = :fact FOR UPDATE
                                    """).bind("id", conversationKey).bind("fact", fact).mapValue(Long.class).one()
                            .map(ignored -> title.value()).switchIfEmpty(Mono.defer(() -> {
                                String question = ConversationText.question(turn.userMessage());
                                String name = title.resolved() || title.manual() || question.isBlank() ? title.value() : ConversationText.shorten(question, 20);
                                var at = turn.createdAt();
                                long micros = Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000), at.getNano() / 1_000);
                                return writeOne(database.sql("""
                                                INSERT INTO arte_ai_conversation_message_fact (conversation_key, fact_key, message_role, generated_micros)
                                                VALUES (:id, :fact, 'USER', :at)
                                                """).bind("id", conversationKey).bind("fact", fact).bind("at", micros))
                                        .then(writeOne(database.sql("""
                                                UPDATE arte_ai_conversation_metadata SET title = :title, metadata_version = metadata_version + :increment,
                                                    auto_title_resolved = TRUE, preview_text = :preview, user_message_count = user_message_count + 1,
                                                    last_message_micros = GREATEST(COALESCE(last_message_micros, :at), :at),
                                                    sort_micros = GREATEST(COALESCE(last_message_micros, :at), :at)
                                                WHERE id_key = :id
                                                """).bind("id", conversationKey).bind("title", name).bind("increment", title.value().equals(name) ? 0 : 1)
                                                .bind("preview", ConversationText.shorten(question, 30)).bind("at", micros))).thenReturn(name);
                            }));
                }).defaultIfEmpty(conversation.title());
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    /**
     * 列表投影中参与自动命名的当前标题状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 00:15 ✾
     */
    private record Title(String value, boolean manual, boolean resolved) {}
}
