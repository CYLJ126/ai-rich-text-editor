package com.arte.app.platform.ai;

import com.arte.ainew.persistence.mybatis.MybatisExecutionPersistence;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationResult;
import com.arte.ainew.pojo.execution.OutboxMessage;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.ToolInvocation;
import com.arte.ainew.pojo.tool.ToolResult;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolRecoveryStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Objects;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.LEASE_LOST;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.VERSION_CONFLICT;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 在原 Attempt 上原子恢复已保存且结果已知的工具调用终态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 18:48 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcToolRecovery implements ToolRecoveryStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcExecutionOutboxStore outbox;
    private final ExecutionRecordCodec codec;
    private final MybatisExecutionPersistence legacy;

    public R2dbcToolRecovery(DatabaseClient database, PublicTransactionRunner transactions, R2dbcBudgetSettlementService executions,
                             R2dbcExecutionOutboxStore outbox, ExecutionRecordCodec codec, MybatisExecutionPersistence legacy) {
        this.database = database;
        this.transactions = transactions;
        this.executions = executions;
        this.outbox = outbox;
        this.codec = codec;
        this.legacy = legacy;
    }

    @Override
    public Mono<StoreOutcome<Invocation>> completeStoredToolResult(CompleteStored command) {
        if (command.terminal().state() == Invocation.State.UNKNOWN) {
            // UNKNOWN 同时产生原工具结果核对工作项，二者沿用同一个事务。
            return transactions.isTransactionActive().flatMap(active -> active
                    ? Mono.error(new IllegalStateException("UNKNOWN tool recovery requires its own transaction boundary"))
                    : legacy.completeStoredToolResult(command));
        }
        var expected = command.invocation();
        return transactions.required(() -> executions.lockInvocation(expected.owner(), expected.invocationId())
                        .flatMap(fact -> recover(command, fact)))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, error -> Mono.just(StoreOutcome.rejected(error.code)));
    }

    private Mono<StoreOutcome<Invocation>> recover(CompleteStored command, R2dbcBudgetSettlementService.ExecutionFact fact) {
        var invocation = fact.invocation();
        var owner = command.invocation().owner();
        var claim = command.claim();
        require(invocation.version() == command.invocation().expectedVersion(), VERSION_CONFLICT);
        require(invocation.request().kind() == CapabilityDescriptor.Kind.TOOL
                && !invocation.state().terminal() && invocation.activeAttemptId() != null, INVALID_STATE);
        require(claim.kind() == OutboxMessage.Kind.DISPATCH && owner.equals(claim.owner())
                && fact.executionId().equals(claim.invocationId()), INVALID_STATE);
        return outbox.validateClaim(claim)
                .doOnNext(result -> require(result.successful(), result.code() == NOT_FOUND ? INVALID_STATE : result.code()))
                .then(executions.lockAttempt(invocation.activeAttemptId()))
                .filter(attempt -> fact.executionId().equals(attempt.invocationId()) && invocation.activeAttemptId().equals(attempt.attemptId()))
                .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(attempt -> executions.databaseTime().flatMap(now -> {
                    var terminal = command.terminal();
                    var ref = terminal.result();
                    require(!attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
                    require(attempt.dispatch() != Attempt.Dispatch.NOT_STARTED && invocation.state().canTransitionTo(terminal.state())
                            && ref.resultId().equals(key(ownerKey(owner), fact.executionId(), attempt.attemptId(), "tool-result"))
                            && ref.resultType().equals("tool-result") && ref.schemaVersion() == 1, INVALID_STATE);
                    return verifyResult(command, fact, attempt)
                            .then(Mono.defer(() -> saveRecovery(command, fact, attempt, now)));
                }));
    }

    private Mono<Void> verifyResult(CompleteStored command, R2dbcBudgetSettlementService.ExecutionFact fact, Attempt attempt) {
        var terminal = command.terminal();
        var ref = terminal.result();
        return database.sql("""
                        SELECT owner_key, invocation_key, attempt_key, result_type, schema_version, partial,
                            payload_digest, workspace_snapshot FROM arte_ai_result WHERE id_key = :id
                        """).bind("id", ref.resultId()).map((row, metadata) -> {
                    String digest = row.get("payload_digest", String.class);
                    String encoded = row.get("workspace_snapshot", String.class);
                    require(ownerKey(command.invocation().owner()).equals(row.get("owner_key", String.class))
                            && key(fact.executionId()).equals(row.get("invocation_key", String.class))
                            && key(attempt.attemptId()).equals(row.get("attempt_key", String.class))
                            && ref.resultType().equals(row.get("result_type", String.class))
                            && ref.schemaVersion() == row.get("schema_version", Integer.class)
                            && ref.partial() == (row.get("partial", Integer.class) == 1)
                            && ref.contentDigest().equals(digest), INVALID_STATE);
                    return executions.decode(encoded, digest, InvocationResult.class);
                }).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .doOnNext(result -> {
                    require(result instanceof InvocationResult.Tool && fact.invocation().request().input() instanceof ToolInvocation, INVALID_STATE);
                    var value = ((InvocationResult.Tool) result).value();
                    var input = (ToolInvocation) fact.invocation().request().input();
                    var outcome = terminal.state() == Invocation.State.SUCCEEDED ? ToolResult.Outcome.SUCCEEDED : ToolResult.Outcome.FAILED;
                    require(value.callId().equals(input.callId()) && Objects.equals(value.error(), terminal.error())
                            && value.outcome() == outcome && ref.partial() == (outcome != ToolResult.Outcome.SUCCEEDED), INVALID_STATE);
                }).then();
    }

    private Mono<StoreOutcome<Invocation>> saveRecovery(CompleteStored command, R2dbcBudgetSettlementService.ExecutionFact fact, Attempt attempt, Instant now) {
        var source = fact.invocation();
        var terminal = command.terminal();
        var completed = new Invocation(source.request(), source.requestDigest(), source.conversation(), source.contextSnapshotId(),
                source.replacesInvocationId(), terminal.state(), Math.incrementExact(source.version()), attempt.attemptId(),
                terminal.result(), terminal.error(), source.acceptedAt(), now);
        long fence = Math.incrementExact(fact.nextFence());
        var recovered = new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), command.claim().workerId(),
                fence, attempt.leaseExpiresAt(), Math.incrementExact(attempt.version()), Attempt.State.valueOf(terminal.state().name()),
                terminal.state() == Invocation.State.SUCCEEDED ? Attempt.Dispatch.CONFIRMED : attempt.dispatch(),
                attempt.remoteRequestId(), attempt.budgetReservationId(), attempt.usage(), terminal.error(), attempt.createdAt(), now);
        return executions.saveAttempt(recovered).then(executions.saveInvocation(completed, fence))
                .then(outbox.updateQueue(fact.executionId(), true))
                .then(executions.appendEvent(command.invocation().owner(), fact, attempt.attemptId(), terminal, "terminal", Mono.just(now)))
                .then(writeOne(database.sql("""
                        INSERT INTO arte_ai_operation (invocation_key, operation_key, digest, first_sequence, event_count, result_snapshot, evidence_ref)
                        VALUES (:id, :key, :digest, :sequence, 1, :snapshot, :evidence)
                        """).bind("id", key(fact.executionId())).bind("key", key("completion", "tool-stored-recovery"))
                        .bind("digest", key(attempt.attemptId(), terminal.toString())).bind("sequence", Math.incrementExact(fact.nextSequence()))
                        .bind("snapshot", codec.encode(completed)).bind("evidence", "tool-result:" + terminal.result().resultId())))
                .thenReturn(StoreOutcome.applied(completed));
    }

    private static String ownerKey(ExecutionOwner owner) {
        return CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
