package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.execution.Attempt;
import com.arte.ai.pojo.execution.ExecutionCommands.Complete;
import com.arte.ai.pojo.execution.ExecutionCommands.CompleteBeforeAttempt;
import com.arte.ai.pojo.execution.ExecutionCommands.Version;
import com.arte.ai.pojo.execution.ExecutionPayload.Terminal;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationResult;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.ai.pojo.tool.ToolApproval;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.persistence.ExecutionCompletionStore;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.*;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Objects;
import java.util.function.Function;

import static com.arte.ai.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 用 R2DBC 原子提交模型与工具终态、耐久事件、回执和会话占用变更。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:23 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcExecutionCompletionStore implements ExecutionCompletionStore {

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcExecutionAttemptStore attempts;
    private final R2dbcExecutionOutboxStore outbox;
    private final R2dbcExecutionResultStore results;
    private final ObjectProvider<R2dbcToolOutcomeRegistration> reviews;

    public R2dbcExecutionCompletionStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                         R2dbcBudgetSettlementService executions, R2dbcExecutionAttemptStore attempts, R2dbcExecutionOutboxStore outbox,
                                         R2dbcExecutionResultStore results, ObjectProvider<R2dbcToolOutcomeRegistration> reviews) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.executions = executions;
        this.attempts = attempts;
        this.outbox = outbox;
        this.results = results;
        this.reviews = reviews;
    }

    @Override
    public Mono<StoreOutcome<Invocation>> commitCompletion(Complete command) {
        return commitCompletion(command, false);
    }

    Mono<StoreOutcome<Invocation>> commitToolOutcome(Complete command) {
        return transactions.requireWritable().then(Mono.defer(() -> commitCompletion(command, true)));
    }

    private Mono<StoreOutcome<Invocation>> commitCompletion(Complete command, boolean reconcile) {
        String operation = key("completion", command.completionKey());
        String digest = key(command.guard().attemptId(), command.terminal().toString(), command.usage().toString(),
                Objects.toString(command.evidenceRef(), ""));
        return complete(command.guard().invocation(), fact -> replay(fact, operation, digest).switchIfEmpty(Mono.defer(() ->
                attempts.guardedAttempt(fact, command.guard()).flatMap(attempt -> complete(fact, attempt, command, operation, digest, reconcile)))));
    }

    private Mono<StoreOutcome<Invocation>> complete(ExecutionFact fact, Attempt attempt, Complete command, String operation, String digest,
                                                     boolean reconcile) {
        var invocation = fact.invocation();
        var terminal = command.terminal();
        return database.sql("SELECT purpose FROM arte_ai_attempt WHERE id_key = :id FOR UPDATE")
                .bind("id", key(attempt.attemptId())).mapValue(String.class).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(purpose -> executions.databaseTime().flatMap(now -> {
                    require(attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
                    if (reconcile) {
                        require("RECONCILE".equals(purpose) && invocation.state() == Invocation.State.UNKNOWN
                                && invocation.request().kind() == CapabilityDescriptor.Kind.TOOL
                                && attempt.state() == Attempt.State.UNKNOWN && terminal.result() != null
                                && command.evidenceRef() != null && command.evidenceRef().startsWith("tool-outcome-evidence:"), INVALID_STATE);
                    } else {
                        require(invocation.state() != Invocation.State.UNKNOWN, RECONCILIATION_REQUIRED);
                        require("EXECUTE".equals(purpose), INVALID_STATE);
                    }
                    require(invocation.state().canTransitionTo(terminal.state()), INVALID_STATE);
                    var dispatched = attempt.dispatch() != Attempt.Dispatch.NOT_STARTED;
                    require(terminal.state() != Invocation.State.SUCCEEDED || dispatched && (reconcile || attempt.state() == Attempt.State.RUNNING), INVALID_STATE);
                    require(terminal.state() != Invocation.State.UNKNOWN || dispatched, INVALID_STATE);
                    var owner = command.guard().invocation().owner();
                    var tool = invocation.request().kind() == CapabilityDescriptor.Kind.TOOL
                            ? results.requireToolResult(owner, invocation, attempt, terminal) : Mono.<Void>empty();
                    return (reconcile ? Mono.<Void>empty() : verifyResult(command, fact, attempt)).then(tool).then(Mono.defer(() -> {
                        var completed = completed(invocation, terminal, attempt.attemptId(), now);
                        var finalAttempt = terminalAttempt(attempt, command, now);
                        return executions.saveAttempt(finalAttempt).then(persist(owner, fact, completed, terminal, now, finalAttempt))
                                .then(writeReceipt(fact, completed, operation, digest, command.evidenceRef()))
                                .then(selectCandidate(completed, now)).thenReturn(StoreOutcome.applied(completed));
                    }));
                }));
    }

    @Override
    public Mono<StoreOutcome<Invocation>> commitCompletion(CompleteBeforeAttempt command) {
        String operation = key("completion", command.completionKey());
        String digest = key("before-attempt", command.terminal().toString());
        return complete(command.invocation(), fact -> replay(fact, operation, digest).switchIfEmpty(Mono.defer(() -> {
            var invocation = fact.invocation();
            require(invocation.version() == command.invocation().expectedVersion(), VERSION_CONFLICT);
            require(invocation.activeAttemptId() == null && invocation.state().canTransitionTo(command.terminal().state()), INVALID_STATE);
            return executions.databaseTime().flatMap(now -> {
                var completed = completed(invocation, command.terminal(), null, now);
                return closePendingApproval(command.invocation().owner(), invocation, completed.state(), now)
                        .then(persist(command.invocation().owner(), fact, completed, command.terminal(), now, null))
                        .then(writeReceipt(fact, completed, operation, digest, null)).thenReturn(StoreOutcome.applied(completed));
            });
        })));
    }

    @Override
    public Mono<StoreOutcome<Invocation>> stopQueued(Version target, Terminal terminal) {
        return complete(target, fact -> {
            var invocation = fact.invocation();
            require(invocation.version() == target.expectedVersion(), VERSION_CONFLICT);
            require(invocation.state() == Invocation.State.QUEUED && invocation.activeAttemptId() != null
                    && terminal.result() == null && terminal.error() != null && terminal.error().certainty() == ExecutionError.Certainty.KNOWN
                    && terminal.error().sideEffect() == ExecutionError.SideEffect.NONE
                    && (terminal.state() == Invocation.State.FAILED || terminal.state() == Invocation.State.TIMED_OUT
                    || terminal.state() == Invocation.State.CANCELLED), INVALID_STATE);
            return executions.lockAttempt(invocation.activeAttemptId()).switchIfEmpty(Mono.error(() -> rejected(RECONCILIATION_REQUIRED)))
                    .flatMap(attempt -> {
                        require(attempt.invocationId().equals(fact.executionId()) && R2dbcExecutionOutboxStore.safelyRejected(attempt),
                                RECONCILIATION_REQUIRED);
                        return executions.databaseTime().flatMap(now -> {
                            var completed = completed(invocation, terminal, attempt.attemptId(), now);
                            return persist(target.owner(), fact, completed, terminal, now, null).thenReturn(StoreOutcome.applied(completed));
                        });
                    });
        });
    }

    private Mono<StoreOutcome<Invocation>> complete(Version target, Function<ExecutionFact, Mono<StoreOutcome<Invocation>>> work) {
        return transactions.required(() -> executions.lockInvocation(target.owner(), target.invocationId()).flatMap(fact -> {
                    var kind = fact.invocation().request().kind();
            require(kind == CapabilityDescriptor.Kind.GENERATION || kind == CapabilityDescriptor.Kind.TOOL
                    || kind == CapabilityDescriptor.Kind.MEDIA, INVALID_STATE);
                    return work.apply(fact);
                })).onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    Mono<Void> closePendingApproval(ExecutionOwner owner, Invocation invocation, Invocation.State terminal, Instant now) {
        if (invocation.state() != Invocation.State.WAITING_APPROVAL) return Mono.empty();
        String id = key(invocation.request().context().executionId());
        String ownerKey = key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        return database.sql("""
                SELECT owner_key, approval_key, state, version_no, expires_at, payload_digest, snapshot
                FROM arte_ai_tool_approval WHERE invocation_key = :id FOR UPDATE
                """).bind("id", id).map((row, metadata) -> {
            var approval = executions.decode(row.get("snapshot", String.class), row.get("payload_digest", String.class), ToolApproval.class);
            if (!id.equals(key(approval.invocationId())) || !owner.equals(approval.owner()) || !ownerKey.equals(row.get("owner_key", String.class))
                    || !key(approval.approvalId()).equals(row.get("approval_key", String.class)) || !approval.state().name().equals(row.get("state", String.class))
                    || approval.version() != row.get("version_no", Long.class) || approval.plan().expiresAt().toEpochMilli() != row.get("expires_at", Long.class)) {
                throw new IllegalStateException("Approval snapshot projections mismatch");
            }
            return approval;
        }).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).flatMap(approval -> {
            if (approval.state() != ToolApproval.State.PENDING) return Mono.empty();
            var next = approval.decided(terminal == Invocation.State.TIMED_OUT ? ToolApproval.State.EXPIRED : ToolApproval.State.CANCELLED, null, now);
            String snapshot = CanonicalJson.normalize(codec.encode(next));
            return database.sql("""
                            UPDATE arte_ai_tool_approval SET state = :state, version_no = :version, payload_digest = :digest, snapshot = :snapshot
                            WHERE invocation_key = :id AND state = 'PENDING' AND version_no = :expected
                            """).bind("state", next.state().name()).bind("version", next.version()).bind("digest", CanonicalJson.sha256(snapshot))
                    .bind("snapshot", snapshot).bind("id", id).bind("expected", approval.version()).fetch().rowsUpdated()
                    .doOnNext(rows -> require(rows == 1L, VERSION_CONFLICT))
                    .then(database.sql("UPDATE arte_ai_tool_approval_audience SET pending = 0 WHERE invocation_key = :id AND pending = 1").bind("id", id).then());
        });
    }

    private Mono<Void> verifyResult(Complete command, ExecutionFact fact, Attempt attempt) {
        var terminal = command.terminal();
        if (fact.invocation().request().kind() == CapabilityDescriptor.Kind.MEDIA) {
            if (terminal.state() == Invocation.State.SUCCEEDED) {
                require(terminal.result() != null && "media-result".equals(terminal.result().resultType()), INVALID_STATE);
                return results.find(command.guard().invocation().owner(), fact.executionId(), terminal.result())
                        .filter(payload -> payload instanceof InvocationResult.Media media && media.value().artifacts().size() == 1)
                        .switchIfEmpty(Mono.error(() -> rejected(RECONCILIATION_REQUIRED))).then();
            }
            if (terminal.error() != null && terminal.error().sideEffect() == ExecutionError.SideEffect.CONFIRMED) {
                require(("media-outcome:" + attempt.attemptId()).equals(command.evidenceRef()), RECONCILIATION_REQUIRED);
                return Mono.empty();
            }
        }
        if (attempt.dispatch() == Attempt.Dispatch.NOT_STARTED || terminal.state() == Invocation.State.SUCCEEDED
                || terminal.state() == Invocation.State.UNKNOWN || terminal.error() != null && terminal.error().sideEffect() == ExecutionError.SideEffect.NONE) {
            return Mono.empty();
        }
        var result = terminal.result();
        var error = terminal.error();
        if (terminal.state() != Invocation.State.FAILED || result == null || !result.partial() || !"model-result".equals(result.resultType())
                || error == null || !fact.invocation().acceptsVerifiedModelFailure(error)
                || error.certainty() != ExecutionError.Certainty.KNOWN || error.sideEffect() != ExecutionError.SideEffect.CONFIRMED
                || !("model-result:" + result.resultId()).equals(command.evidenceRef())) return Mono.error(rejected(RECONCILIATION_REQUIRED));
        var owner = command.guard().invocation().owner();
        return database.sql("""
                SELECT owner_key, invocation_key, attempt_key, result_type, schema_version, partial, payload_digest, workspace_snapshot
                FROM arte_ai_result WHERE id_key = :id FOR UPDATE
                """).bind("id", result.resultId()).map((row, metadata) -> {
            var payload = row.get("workspace_snapshot", String.class);
            if (!key(owner.tenantId(), owner.workspaceId(), owner.subjectId()).equals(row.get("owner_key", String.class))
                    || !key(fact.executionId()).equals(row.get("invocation_key", String.class))
                    || !key(attempt.attemptId()).equals(row.get("attempt_key", String.class))
                    || !"model-result".equals(row.get("result_type", String.class))
                    || result.schemaVersion() != row.get("schema_version", Integer.class)
                    || row.get("partial", Integer.class) != 1 || !result.contentDigest().equals(row.get("payload_digest", String.class))
                    || !result.contentDigest().equals(CanonicalJson.sha256(payload))) return false;
            return codec.decode(payload, InvocationResult.class) instanceof InvocationResult.Generation generation
                    && !generation.value().complete() && command.usage().equals(generation.value().usage())
                    && (error.phase() != ExecutionError.Phase.PERSISTENCE
                    || generation.value().outputs().stream().allMatch(output -> output.toolCalls().isEmpty()));
        }).one().filter(Boolean::booleanValue).switchIfEmpty(Mono.error(() -> rejected(RECONCILIATION_REQUIRED))).then();
    }

    private Mono<StoreOutcome<Invocation>> replay(ExecutionFact fact, String operation, String digest) {
        return database.sql("""
                SELECT digest, result_snapshot FROM arte_ai_operation WHERE invocation_key = :id AND operation_key = :operation FOR UPDATE
                """).bind("id", key(fact.executionId())).bind("operation", operation).map((row, metadata) -> {
            require(digest.equals(row.get("digest", String.class)), IDEMPOTENCY_CONFLICT);
            var saved = codec.decode(row.get("result_snapshot", String.class), Invocation.class);
            require(saved.request().context().executionId().equals(fact.executionId()) && saved.request().equals(fact.invocation().request()), INVALID_STATE);
            return StoreOutcome.replayed(saved);
        }).one();
    }

    private Mono<Void> writeReceipt(ExecutionFact fact, Invocation completed, String operation, String digest, String evidence) {
        var statement = database.sql("""
                INSERT INTO arte_ai_operation (invocation_key, operation_key, digest, first_sequence, event_count, result_snapshot, evidence_ref)
                VALUES (:id, :operation, :digest, :sequence, 1, :snapshot, :evidence)
                """).bind("id", key(fact.executionId())).bind("operation", operation).bind("digest", digest)
                .bind("sequence", Math.incrementExact(fact.nextSequence())).bind("snapshot", codec.encode(completed));
        return writeOne(evidence == null ? statement.bindNull("evidence", String.class) : statement.bind("evidence", evidence));
    }

    private Mono<Void> persist(ExecutionOwner owner, ExecutionFact fact, Invocation completed, Terminal terminal, Instant now, Attempt attempt) {
        var register = attempt == null ? Mono.<Void>empty() : R2dbcToolOutcomeRegistration.registerIfUnknownTool(reviews, completed, attempt);
        return executions.saveInvocation(completed, fact.nextFence()).then(outbox.updateQueue(fact.executionId(), true))
                .then(register)
                .then(executions.appendEvent(owner, fact, completed.activeAttemptId(), terminal, "terminal", Mono.just(now)))
                .then(executions.releaseUnblockedConversation(completed));
    }

    private Mono<Void> selectCandidate(Invocation completed, Instant now) {
        if (completed.request().kind() == CapabilityDescriptor.Kind.MEDIA) {
            return Mono.empty();
        }
        if (completed.state() != Invocation.State.SUCCEEDED || completed.replacesInvocationId() == null) return Mono.empty();
        var link = completed.conversation();
        require(link != null, INVALID_STATE);
        var accepted = AnswerCandidate.invocation(completed.request().context().executionId());
        String conversationKey = key(link.conversationId());
        String turnKey = key(link.turnId());
        return database.sql("SELECT workspace_snapshot FROM arte_ai_conversation WHERE id_key = :id FOR UPDATE")
                .bind("id", conversationKey).mapValue(String.class).one()
                .map(data -> codec.decode(data, Conversation.class)).switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(conversation -> database.sql("SELECT workspace_snapshot FROM arte_ai_turn WHERE id_key = :id AND conversation_key = :conversation FOR UPDATE")
                        .bind("id", turnKey).bind("conversation", conversationKey).mapValue(String.class).one()
                        .map(data -> codec.decode(data, Turn.class)).switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                        .flatMap(turn -> {
                            require(turn.turnId().equals(link.turnId()) && conversation.conversationId().equals(link.conversationId())
                                    && accepted.equals(turn.candidates().getLast()), INVALID_STATE);
                            var updatedTurn = Turn.typed(turn.turnId(), turn.conversationId(), turn.sequence(), turn.parentTurnId(),
                                    turn.supersedesTurnId(), turn.userMessage(), turn.candidates(), accepted, Math.incrementExact(turn.version()),
                                    turn.createdAt(), nondecreasing(now, turn.updatedAt()));
                            var updatedConversation = new Conversation(conversation.conversationId(), conversation.owner(), conversation.title(),
                                    Math.incrementExact(conversation.version()), conversation.chatProfile(), conversation.resources(), conversation.state(),
                                    conversation.createdAt(), nondecreasing(now, conversation.updatedAt()));
                            return writeOne(database.sql("UPDATE arte_ai_turn SET workspace_snapshot = :payload WHERE id_key = :id")
                                    .bind("id", turnKey).bind("payload", codec.encode(updatedTurn)))
                                    .then(writeOne(database.sql("UPDATE arte_ai_conversation SET version_no = :version, workspace_snapshot = :payload WHERE id_key = :id")
                                            .bind("id", conversationKey).bind("version", updatedConversation.version()).bind("payload", codec.encode(updatedConversation))));
                        }));
    }

    private static Instant nondecreasing(Instant now, Instant previous) {
        return now.isBefore(previous) ? previous : now;
    }

    private static Invocation completed(Invocation before, Terminal terminal, String attemptId, Instant now) {
        return new Invocation(before.request(), before.requestDigest(), before.conversation(), before.contextSnapshotId(), before.replacesInvocationId(),
                terminal.state(), Math.incrementExact(before.version()), attemptId, terminal.result(), terminal.error(), before.acceptedAt(), now);
    }

    private static Attempt terminalAttempt(Attempt before, Complete command, Instant now) {
        var terminal = command.terminal();
        return new Attempt(before.attemptId(), before.invocationId(), before.attemptNumber(), before.workerId(), before.fencingToken(),
                before.leaseExpiresAt(), Math.incrementExact(before.version()), Attempt.State.valueOf(terminal.state().name()),
                terminal.state() == Invocation.State.SUCCEEDED ? Attempt.Dispatch.CONFIRMED : before.dispatch(), before.remoteRequestId(),
                before.budgetReservationId(), command.usage(), terminal.error(), before.createdAt(), now);
    }
}
