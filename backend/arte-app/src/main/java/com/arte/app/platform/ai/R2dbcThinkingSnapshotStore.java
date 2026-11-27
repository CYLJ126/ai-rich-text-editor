package com.arte.app.platform.ai;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionCommands.Guard;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.thinking.ThinkingContracts.Snapshot;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ThinkingSnapshotStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import reactor.core.publisher.Mono;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 通过应用的 R2DBC 连接独立保存候选回答的思考快照。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 18:35 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcThinkingSnapshotStore implements ThinkingSnapshotStore {

    private final DatabaseClient database;
    private final TransactionalOperator write;
    private final ExecutionRecordCodec codec;
    private final R2dbcBudgetSettlementService executions;

    public R2dbcThinkingSnapshotStore(DatabaseClient database, R2dbcTransactionManager manager,
                                      ExecutionRecordCodec codec, R2dbcBudgetSettlementService executions) {
        this.database = database;
        var definition = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        definition.setTimeout(1);
        this.write = TransactionalOperator.create(manager, definition);
        this.codec = codec;
        this.executions = executions;
    }

    @Override
    public Mono<StoreOutcome<Long>> save(Guard guard, long version, Snapshot snapshot) {
        if (version <= 0 || !guard.invocation().invocationId().equals(snapshot.executionId())
                || !guard.attemptId().equals(snapshot.attemptId())) {
            return Mono.error(new IllegalArgumentException("Invalid thinking snapshot identity"));
        }
        String invocationKey = key(guard.invocation().invocationId());
        String attemptKey = key(guard.attemptId());
        var work = database.sql("""
                        SELECT workspace_snapshot FROM arte_ai_invocation WHERE id_key = :invocation FOR UPDATE NOWAIT
                        """).bind("invocation", invocationKey).mapValue(String.class).one()
                .map(payload -> codec.decode(payload, Invocation.class))
                .flatMap(invocation -> saveLocked(guard, invocation, invocationKey, attemptKey, version, snapshot))
                .switchIfEmpty(Mono.just(StoreOutcome.rejected(NOT_FOUND)));
        return write.transactional(work).onErrorResume(R2dbcBudgetSettlementService.Rejected.class,
                failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<StoreOutcome<Long>> saveLocked(Guard guard, Invocation invocation, String invocationKey,
                                                String attemptKey, long version, Snapshot snapshot) {
        require(ExecutionOwners.from(invocation.request().context()).equals(guard.invocation().owner()), OWNER_MISMATCH);
        require(invocation.version() == guard.invocation().expectedVersion(), VERSION_CONFLICT);
        require(guard.attemptId().equals(invocation.activeAttemptId()), LEASE_LOST);
        require(invocation.state() == Invocation.State.RUNNING && invocation.thinkingEnabled(), INVALID_STATE);
        return database.sql("""
                        SELECT workspace_snapshot FROM arte_ai_attempt
                        WHERE id_key = :attempt AND invocation_key = :invocation AND purpose = 'EXECUTE' FOR UPDATE NOWAIT
                        """).bind("attempt", attemptKey).bind("invocation", invocationKey).mapValue(String.class).one()
                .map(payload -> codec.decode(payload, Attempt.class))
                .flatMap(attempt -> {
                    require(attempt.version() == guard.expectedAttemptVersion(), VERSION_CONFLICT);
                    return executions.databaseTime().flatMap(now -> {
                        require(guard.workerId().equals(attempt.workerId()) && guard.fencingToken() == attempt.fencingToken()
                                        && attempt.leaseExpiresAt().isAfter(now) && invocation.request().options().deadline().isAfter(now),
                                LEASE_LOST);
                        require(attempt.state() == Attempt.State.RUNNING && attempt.dispatch() != Attempt.Dispatch.NOT_STARTED,
                                INVALID_STATE);
                        return persist(invocationKey, attemptKey, ownerKey(guard.invocation().owner()), version, snapshot);
                    });
                }).switchIfEmpty(Mono.just(StoreOutcome.rejected(LEASE_LOST)));
    }

    private Mono<StoreOutcome<Long>> persist(String invocation, String attempt, String owner, long version, Snapshot snapshot) {
        return database.sql("""
                        SELECT version_no FROM arte_ai_thinking_snapshot
                        WHERE invocation_key = :invocation AND attempt_key = :attempt AND owner_key = :owner
                        """).bind("invocation", invocation).bind("attempt", attempt).bind("owner", owner)
                .mapValue(Long.class).one().flatMap(previous -> {
                    if (previous >= version) return Mono.just(StoreOutcome.replayed(previous));
                    return writeOne(database.sql("""
                                    UPDATE arte_ai_thinking_snapshot SET version_no = :version, workspace_snapshot = :snapshot
                                    WHERE invocation_key = :invocation AND attempt_key = :attempt AND owner_key = :owner
                                    """).bind("version", version).bind("snapshot", codec.encode(snapshot))
                            .bind("invocation", invocation).bind("attempt", attempt).bind("owner", owner))
                            .thenReturn(StoreOutcome.applied(version));
                }).switchIfEmpty(Mono.defer(() -> writeOne(database.sql("""
                                INSERT INTO arte_ai_thinking_snapshot (invocation_key, attempt_key, owner_key, version_no, workspace_snapshot)
                                VALUES (:invocation, :attempt, :owner, :version, :snapshot)
                                """).bind("invocation", invocation).bind("attempt", attempt).bind("owner", owner)
                        .bind("version", version).bind("snapshot", codec.encode(snapshot)))
                        .thenReturn(StoreOutcome.applied(version))));
    }

    @Override
    public Mono<Snapshot> find(ExecutionOwner owner, String invocationId, String attemptId) {
        return database.sql("""
                        SELECT workspace_snapshot FROM arte_ai_thinking_snapshot
                        WHERE invocation_key = :invocation AND attempt_key = :attempt AND owner_key = :owner
                        """).bind("invocation", key(invocationId)).bind("attempt", key(attemptId)).bind("owner", ownerKey(owner))
                .mapValue(String.class).one().map(payload -> codec.decode(payload, Snapshot.class)).map(snapshot -> {
                    if (!invocationId.equals(snapshot.executionId()) || !attemptId.equals(snapshot.attemptId()))
                        throw new IllegalStateException("Thinking snapshot identity mismatch");
                    return snapshot;
                });
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
