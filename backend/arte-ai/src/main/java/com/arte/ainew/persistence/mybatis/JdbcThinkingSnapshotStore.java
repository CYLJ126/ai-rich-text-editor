package com.arte.ainew.persistence.mybatis;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionCommands.Guard;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.thinking.ThinkingContracts.Snapshot;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ThinkingSnapshotStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.util.Objects;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 思考保存独立提交，沿用与执行账本相同的调用、尝试行锁顺序。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 15:52 ✾
 */
public final class JdbcThinkingSnapshotStore implements ThinkingSnapshotStore {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;
    private final ExecutionRecordCodec codec;
    private final Scheduler scheduler;

    public JdbcThinkingSnapshotStore(DataSource source, ExecutionRecordCodec codec, Scheduler scheduler) {
        jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(1);
        write = new TransactionTemplate(new DataSourceTransactionManager(source));
        write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        write.setTimeout(1);
        this.codec = codec;
        this.scheduler = scheduler;
    }

    @Override
    public Mono<StoreOutcome<Long>> save(Guard guard, long version, Snapshot snapshot) {
        if (version <= 0 || !guard.invocation().invocationId().equals(snapshot.executionId())
                || !guard.attemptId().equals(snapshot.attemptId())) {
            return Mono.error(new IllegalArgumentException("Invalid thinking snapshot identity"));
        }
        return Mono.fromCallable(() -> {
            String encoded = codec.encode(snapshot);
            return write.execute(status -> saveLocked(guard, version, encoded));
        }).subscribeOn(scheduler);
    }

    private StoreOutcome<Long> saveLocked(Guard guard, long version, String encoded) {
        String invocationKey = key(guard.invocation().invocationId());
        String attemptKey = key(guard.attemptId());
        var invocations = jdbc.query("""
                SELECT workspace_snapshot FROM arte_ai_invocation WHERE id_key=? FOR UPDATE NOWAIT
                """, (row, index) -> codec.decode(row.getString(1), Invocation.class), invocationKey);
        if (invocations.isEmpty()) return StoreOutcome.rejected(NOT_FOUND);
        var invocation = invocations.getFirst();
        if (!ExecutionOwners.from(invocation.request().context()).equals(guard.invocation().owner()))
            return StoreOutcome.rejected(OWNER_MISMATCH);
        if (invocation.version() != guard.invocation().expectedVersion())
            return StoreOutcome.rejected(VERSION_CONFLICT);
        if (!guard.attemptId().equals(invocation.activeAttemptId()))
            return StoreOutcome.rejected(LEASE_LOST);
        if (invocation.state() != Invocation.State.RUNNING || invocation.conversation() == null
                || invocation.request().context().parentExecutionId() != null
                || !(invocation.request().input() instanceof GenerationRequest generation)
                || generation.options().thinkingEffort() == null)
            return StoreOutcome.rejected(INVALID_STATE);

        var attempts = jdbc.query("""
                SELECT workspace_snapshot FROM arte_ai_attempt WHERE id_key=? AND invocation_key=? AND purpose='EXECUTE'
                FOR UPDATE NOWAIT
                """, (row, index) -> codec.decode(row.getString(1), Attempt.class), attemptKey, invocationKey);
        if (attempts.isEmpty()) return StoreOutcome.rejected(LEASE_LOST);
        var attempt = attempts.getFirst();
        if (attempt.version() != guard.expectedAttemptVersion()) return StoreOutcome.rejected(VERSION_CONFLICT);
        var now = Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class)).toInstant();
        if (!guard.workerId().equals(attempt.workerId()) || guard.fencingToken() != attempt.fencingToken()
                || !attempt.leaseExpiresAt().isAfter(now)) return StoreOutcome.rejected(LEASE_LOST);
        if (attempt.state() != Attempt.State.RUNNING || attempt.dispatch() == Attempt.Dispatch.NOT_STARTED)
            return StoreOutcome.rejected(INVALID_STATE);

        String ownerKey = ownerKey(guard.invocation().owner());
        var previous = jdbc.query("""
                SELECT version_no FROM arte_ai_thinking_snapshot WHERE invocation_key=? AND attempt_key=? AND owner_key=?
                """, (row, index) -> row.getLong(1), invocationKey, attemptKey, ownerKey);
        if (previous.isEmpty()) {
            jdbc.update("""
                    INSERT INTO arte_ai_thinking_snapshot (invocation_key,attempt_key,owner_key,version_no,workspace_snapshot)
                    VALUES (?,?,?,?,?)
                    """, invocationKey, attemptKey, ownerKey, version, encoded);
        } else if (previous.getFirst() < version) {
            jdbc.update("""
                    UPDATE arte_ai_thinking_snapshot SET version_no=?,workspace_snapshot=?
                    WHERE invocation_key=? AND attempt_key=? AND owner_key=?
                    """, version, encoded, invocationKey, attemptKey, ownerKey);
        } else {
            return StoreOutcome.replayed(previous.getFirst());
        }
        return StoreOutcome.applied(version);
    }

    @Override
    public Mono<Snapshot> find(ExecutionOwner owner, String invocationId, String attemptId) {
        return Mono.fromCallable(() -> jdbc.query("""
                        SELECT workspace_snapshot FROM arte_ai_thinking_snapshot WHERE invocation_key=? AND attempt_key=? AND owner_key=?
                        """, (row, index) -> codec.decode(row.getString(1), Snapshot.class), key(invocationId), key(attemptId), ownerKey(owner))
                .stream().findFirst().map(snapshot -> {
                    if (!invocationId.equals(snapshot.executionId()) || !attemptId.equals(snapshot.attemptId()))
                        throw new IllegalStateException("Thinking snapshot identity mismatch");
                    return snapshot;
                }).orElse(null)).subscribeOn(scheduler);
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
