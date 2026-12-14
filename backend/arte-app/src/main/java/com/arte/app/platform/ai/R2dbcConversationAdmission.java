package com.arte.app.platform.ai;

import com.arte.ai.application.conversation.ConversationExecutionPolicy;
import com.arte.ai.application.conversation.ConversationText;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.entry.ChatCommands;
import com.arte.ai.pojo.execution.ExecutionCommands.Accept;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationResult;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.ModelResult;
import com.arte.ai.pojo.tool.ToolChatCommands;
import com.arte.ai.pojo.tool.ToolChatRun;
import com.arte.ai.pojo.tool.ToolChatRunSnapshot;
import com.arte.ai.pojo.tool.ToolChatStep;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuples;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.arte.ai.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ai.serialization.CanonicalJson.key;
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
        boolean media = candidate.request().kind() == CapabilityDescriptor.Kind.MEDIA;
        return lockConversation(link.conversationId(), owner, link.conversationVersion(), OWNER_MISMATCH, media)
                .flatMap(conversation -> execution.databaseTime().flatMap(acceptedAt ->
                        confirmCommand(actor, command.turn().turnId(), AcceptedExecution.Kind.INVOCATION, conversation, acceptedAt)
                                .then(saveTurn(command, conversation))
                                .flatMap(title -> setExecution(conversation, title, actor.executionId(),
                                        media ? "MEDIA" : "INVOCATION")).thenReturn(acceptedAt)));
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
                        })).flatMap(title -> setExecution(conversation, title, run.runId(), "TOOL_CHAT_RUN")));
    }

    private Mono<Conversation> lockConversation(String conversationId, ExecutionOwner owner, long version, StoreOutcome.Code scopeMismatch) {
        return lockConversation(conversationId, owner, version, scopeMismatch, false);
    }

    private Mono<Conversation> lockConversation(String conversationId, ExecutionOwner owner, long version,
                                                StoreOutcome.Code scopeMismatch, boolean media) {
        return database.sql("""
                SELECT c.owner_key, c.version_no, c.active_invocation, c.active_media_invocation, c.workspace_snapshot,
                       (SELECT m.purpose FROM arte_ai_conversation_metadata m WHERE m.id_key = c.id_key) AS purpose
                FROM arte_ai_conversation c WHERE c.id_key = :id FOR UPDATE
                """).bind("id", key(conversationId)).map((row, metadata) -> {
                    var conversation = codec.decode(row.get("workspace_snapshot", String.class), Conversation.class);
                    require(conversationId.equals(conversation.conversationId())
                            && owner.equals(conversation.owner()) && ownerKey(owner).equals(row.get("owner_key", String.class)), scopeMismatch);
                    require(conversation.state() == Conversation.State.ACTIVE, INVALID_STATE);
                    require(media || !"ARTICLE_IMAGE".equals(row.get("purpose", String.class)), INVALID_STATE);
                    require(conversation.version() == version && row.get("version_no", Long.class) == version, VERSION_CONFLICT);
                    require(row.get(media ? "active_media_invocation" : "active_invocation", String.class) == null, CONVERSATION_BUSY);
                    return conversation;
                }).one().switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)));
    }

    private Mono<Void> setExecution(Conversation conversation, String title, String executionId, String kind) {
        return execution.databaseTime().flatMap(now -> {
            var advanced = new Conversation(conversation.conversationId(), conversation.owner(), title,
                    Math.incrementExact(conversation.version()), conversation.chatProfile(), conversation.resources(),
                    conversation.state(), conversation.createdAt(),
                    now.isBefore(conversation.updatedAt()) ? conversation.updatedAt() : now);
            if ("MEDIA".equals(kind)) {
                return writeOne(database.sql("""
                                UPDATE arte_ai_conversation SET version_no = :version, active_media_invocation = :active,
                                  workspace_snapshot = :snapshot WHERE id_key = :id
                                """).bind("id", key(conversation.conversationId())).bind("version", advanced.version())
                        .bind("active", key(executionId)).bind("snapshot", codec.encode(advanced)));
            }
            var update = database.sql("""
                    UPDATE arte_ai_conversation SET version_no = :version, active_invocation = :active,
                        active_kind = :kind, workspace_snapshot = :snapshot WHERE id_key = :id
                    """).bind("id", key(conversation.conversationId())).bind("version", advanced.version())
                    .bind("kind", kind).bind("snapshot", codec.encode(advanced));
            return writeOne(executionId == null ? update.bindNull("active", String.class) : update.bind("active", key(executionId)));
        });
    }

    Mono<Void> finishRun(ToolChatCommands.Guard guard, ToolChatRun next, List<ToolChatStep> steps, String runKey) {
        if (!next.state().terminal()) return Mono.empty();
        return database.sql("""
                SELECT conversation_id, turn_id FROM arte_ai_tool_chat_link WHERE run_key = :run FOR UPDATE
                """).bind("run", runKey).map((row, metadata) -> Tuples.of(row.get("conversation_id", String.class),
                        row.get("turn_id", String.class))).one().flatMap(link -> database.sql("""
                                SELECT owner_key, active_invocation, active_kind, workspace_snapshot FROM arte_ai_conversation
                                WHERE id_key = :id FOR UPDATE
                                """).bind("id", key(link.getT1())).map((row, metadata) -> {
                            var conversation = codec.decode(row.get("workspace_snapshot", String.class), Conversation.class);
                            require(conversation.conversationId().equals(link.getT1()) && conversation.owner().equals(next.owner())
                                    && ownerKey(next.owner()).equals(row.get("owner_key", String.class)), NOT_FOUND);
                            require(runKey.equals(row.get("active_invocation", String.class))
                                    && "TOOL_CHAT_RUN".equals(row.get("active_kind", String.class)), INVALID_STATE);
                            return conversation;
                        }).one().switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                        .flatMap(conversation -> loadTurn(key(link.getT2()), true).switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                                .flatMap(turn -> {
                                    var answer = AnswerCandidate.run(next.runId());
                                    require(turn.conversationId().equals(link.getT1()) && turn.turnId().equals(link.getT2())
                                            && !turn.candidates().isEmpty() && answer.equals(turn.candidates().getLast()), INVALID_STATE);
                                    Mono<Void> save = next.state() == ToolChatRun.State.SUCCEEDED
                                            ? publishRunAnswer(guard, next, steps, runKey, conversation, turn, answer) : Mono.empty();
                                    return save.then(setExecution(conversation, conversation.title(), null, "TOOL_CHAT_RUN"));
                                })));
    }

    private Mono<Void> publishRunAnswer(ToolChatCommands.Guard guard, ToolChatRun next, List<ToolChatStep> steps,
                                        String runKey, Conversation conversation, Turn turn, AnswerCandidate answer) {
        var children = guard.run().checkpoint().children();
        require(children.size() == 1, INVALID_STATE);
        String child = children.getFirst();
        var step = steps.stream().filter(value -> value.childExecutionId().equals(child)).findFirst().orElseThrow();
        require(step.input() instanceof ToolChatStep.Model, INVALID_STATE);
        var context = ((ToolChatStep.Model) step.input()).context();
        return database.sql("SELECT workspace_snapshot FROM arte_ai_invocation WHERE id_key = :id AND owner_key = :owner")
                .bind("id", key(child)).bind("owner", ownerKey(next.owner())).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).publishOn(Schedulers.boundedElastic())
                .map(payload -> codec.decode(payload, Invocation.class)).flatMap(invocation -> {
                    var snapshot = guard.snapshot();
                    var request = invocation.request();
                    var actor = request.context();
                    require(child.equals(actor.executionId()) && next.runId().equals(actor.parentExecutionId())
                            && next.owner().equals(ExecutionOwners.from(actor)) && snapshot.context().traceId().equals(actor.traceId())
                            && !actor.deadline().isAfter(snapshot.context().deadline())
                            && snapshot.context().authorization().scopes().containsAll(actor.authorization().scopes())
                            && Objects.equals(invocation.contextSnapshotId(), context.snapshotId()) && request.input() instanceof GenerationRequest generation
                            && generation.messages().equals(context.messages()) && generation.options().equals(snapshot.generation())
                            && request.capability().equals(snapshot.model().capability().definition()) && invocation.conversation() == null
                            && invocation.state() == Invocation.State.SUCCEEDED && request.kind() == CapabilityDescriptor.Kind.GENERATION
                            && request.binding().equals(snapshot.model().definition()) && Objects.equals(invocation.result(), next.result()) && !next.result().partial(),
                            INVALID_STATE);
                    var selected = Turn.typed(turn.turnId(), turn.conversationId(), turn.sequence(), turn.parentTurnId(), turn.supersedesTurnId(),
                            turn.userMessage(), turn.candidates(), answer, Math.incrementExact(turn.version()), turn.createdAt(), next.updatedAt());
                    String conversationKey = key(conversation.conversationId());
                    Instant time = next.updatedAt();
                    long micros = Math.addExact(Math.multiplyExact(time.getEpochSecond(), 1_000_000L), time.getNano() / 1_000);
                    return requireCompleteRunResult(next, invocation).then(writeOne(database.sql("""
                            UPDATE arte_ai_tool_chat_link SET final_invocation_id = :child WHERE run_key = :run AND final_invocation_id IS NULL
                            """).bind("child", child).bind("run", runKey)))
                            .then(writeOne(database.sql("UPDATE arte_ai_turn SET workspace_snapshot = :snapshot WHERE id_key = :id")
                                    .bind("id", key(turn.turnId())).bind("snapshot", codec.encode(selected))))
                            .then(R2dbcExecutionEventStore.recordAssistantMessage(database, conversationKey, ownerKey(next.owner()),
                                    key("ASSISTANT", child, invocation.activeAttemptId()), micros));
                });
    }

    private Mono<Void> requireCompleteRunResult(ToolChatRun next, Invocation invocation) {
        var result = next.result();
        require("model-result".equals(result.resultType()), INVALID_STATE);
        return database.sql("""
                SELECT workspace_snapshot FROM arte_ai_result WHERE id_key = :id AND owner_key = :owner
                  AND invocation_key = :invocation AND attempt_key = :attempt AND result_type = :type
                  AND schema_version = :schema AND partial = 0 AND payload_digest = :digest
                """).bind("id", result.resultId()).bind("owner", ownerKey(next.owner())).bind("invocation", key(invocation.request().context().executionId()))
                .bind("attempt", key(invocation.activeAttemptId())).bind("type", result.resultType()).bind("schema", result.schemaVersion())
                .bind("digest", result.contentDigest()).mapValue(String.class).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .publishOn(Schedulers.boundedElastic()).map(payload -> execution.decode(payload, result.contentDigest(), InvocationResult.class))
                .doOnNext(payload -> {
                    require(payload instanceof InvocationResult.Generation, INVALID_STATE);
                    var model = ((InvocationResult.Generation) payload).value();
                    require(model.complete() && model.finishReason() == ModelResult.FinishReason.STOP && !model.outputs().isEmpty()
                            && model.outputs().stream().allMatch(message -> message.toolCalls().isEmpty() && message.toolCallId() == null
                            && !message.content().isEmpty() && message.content().stream().allMatch(ChatMessage.Text.class::isInstance)), INVALID_STATE);
                }).then();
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
                            .bind("payload", codec.encode(registered.acceptedWithoutInput()))).thenReturn(true);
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
                            return insertTurn(conversation, turn, conversationKey, turnKey,
                                    invocation.request().kind() == CapabilityDescriptor.Kind.MEDIA ? "MEDIA" : "CHAT");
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
        return insertTurn(conversation, turn, conversationKey, turnKey, "CHAT");
    }

    private Mono<String> insertTurn(Conversation conversation, Turn turn, String conversationKey, String turnKey, String kind) {
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_turn (id_key, conversation_key, sequence_no, workspace_snapshot, turn_kind)
                        VALUES (:id, :conversation, :sequence, :snapshot, :kind)
                """).bind("id", turnKey).bind("conversation", conversationKey).bind("sequence", turn.sequence())
                .bind("snapshot", codec.encode(turn)).bind("kind", kind)).then(userMessage(conversation, turn, conversationKey));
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
                                    || source.request().kind() == CapabilityDescriptor.Kind.MEDIA && candidate.request().kind() == CapabilityDescriptor.Kind.MEDIA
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
                                long imageCount = turn.userMessage().content().stream().filter(ChatMessage.Artifact.class::isInstance).count();
                                boolean pureImages = question.isBlank() && imageCount > 0;
                                String preview = pureImages ? imageCount + " 张图片" : ConversationText.shorten(question, 30);
                                String name = title.resolved() || title.manual() || question.isBlank()
                                        ? title.value() : ConversationText.shorten(question, 20);
                                var at = turn.createdAt();
                                long micros = Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000), at.getNano() / 1_000);
                                return writeOne(database.sql("""
                                                INSERT INTO arte_ai_conversation_message_fact (conversation_key, fact_key, message_role, generated_micros)
                                                VALUES (:id, :fact, 'USER', :at)
                                                """).bind("id", conversationKey).bind("fact", fact).bind("at", micros))
                                        .then(writeOne(database.sql("""
                                                UPDATE arte_ai_conversation_metadata SET title = :title, metadata_version = metadata_version + :increment,
                                                            auto_title_resolved = :resolved, preview_text = :preview, user_message_count = user_message_count + 1,
                                                    last_message_micros = GREATEST(COALESCE(last_message_micros, :at), :at),
                                                    sort_micros = GREATEST(COALESCE(last_message_micros, :at), :at)
                                                WHERE id_key = :id
                                                """).bind("id", conversationKey).bind("title", name).bind("increment", title.value().equals(name) ? 0 : 1)
                                                .bind("preview", preview).bind("resolved", title.resolved() || title.manual() || !pureImages).bind("at", micros))).thenReturn(name);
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
