package com.arte.ainew.persistence.mybatis;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.persistence.mybatis.mapper.ExecutionMapper;
import com.arte.ainew.persistence.mybatis.mapper.PayloadMapper;
import com.arte.ainew.persistence.mybatis.mapper.PersistenceRows.PayloadRow;
import com.arte.ainew.persistence.mybatis.mapper.SystemMapper;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.*;
import com.arte.ainew.pojo.tool.ToolResult;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ContextSnapshotStore;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ExecutionResultStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.Supplier;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 隔离的不可变字节存储，数据库行锁防重；不推进执行状态，不执行 DDL，不持有跨响应式边界事务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 16:22 ✾
 */
public final class MybatisPayloadPersistence implements ContextSnapshotStore, ExecutionResultStore {

    private final DataSource source;
    private final PayloadMapper payloadMapper;
    private final ExecutionMapper executionMapper;
    private final SystemMapper systemMapper;
    private final ExecutionRecordCodec executionRecordCodec;
    private final TransactionTemplate transactionTemplate;
    private final Scheduler scheduler;

    public MybatisPayloadPersistence(DataSource dataSource, ExecutionRecordCodec executionRecordCodec, Scheduler scheduler) {
        this.source = dataSource;
        var sessions = new SqlSessionTemplate(ExecutionSqlSessionFactory.create(dataSource));
        payloadMapper = sessions.getMapper(PayloadMapper.class);
        executionMapper = sessions.getMapper(ExecutionMapper.class);
        systemMapper = sessions.getMapper(SystemMapper.class);
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transactionTemplate.setTimeout(30);
        this.executionRecordCodec = Objects.requireNonNull(executionRecordCodec);
        this.scheduler = Objects.requireNonNull(scheduler);
    }

    private <T> Mono<T> tx(Supplier<T> work) {
        return Mono.fromCallable(() -> {
            if (Schedulers.isInNonBlockingThread()) {
                throw new IllegalStateException("Blocking payload store requires a bounded worker");
            }
            return transactionTemplate.execute(status -> work.get());
        }).subscribeOn(scheduler);
    }

    private void lock(String id) {
        systemMapper.ensureLock(id);
        systemMapper.lock(id);
    }

    private static String ownerKey(ExecutionOwner owner) {
        Objects.requireNonNull(owner, "owner");
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    private String bytes(Object value) {
        return CanonicalJson.normalize(executionRecordCodec.encode(value));
    }

    private void integrity(PayloadRow row) {
        if (row.schemaVersion() != 1 || row.partial() < 0 || row.partial() > 1
                || !row.payloadDigest().equals(CanonicalJson.sha256(row.workspaceSnapshot()))) {
            throw new IllegalStateException("Payload integrity verification failed");
        }
    }

    @Override
    public Mono<StoreOutcome<ContextSnapshot>> put(ExecutionOwner owner, ContextSnapshot workspaceSnapshot) {
        return tx(() -> putInCurrentTransaction(owner, workspaceSnapshot));
    }

    @Override
    public StoreOutcome<ContextSnapshot> putInCurrentTransaction(ExecutionOwner owner, ContextSnapshot workspaceSnapshot) {
        requireTransaction();
        var ownerId = ownerKey(owner);
        Objects.requireNonNull(workspaceSnapshot, "workspaceSnapshot");
        var id = key(ownerId, workspaceSnapshot.snapshotId());
        lock(key("context-payload", id));
        var encoded = bytes(workspaceSnapshot);
        var digest = CanonicalJson.sha256(encoded);
        var existing = payloadMapper.context(id);
        if (existing != null) {
            integrity(existing);
            if (!ownerId.equals(existing.ownerKey()) || !digest.equals(existing.payloadDigest())) {
                return StoreOutcome.rejected(IDEMPOTENCY_CONFLICT);
            }
            return StoreOutcome.replayed(executionRecordCodec.decode(existing.workspaceSnapshot(), ContextSnapshot.class));
        }
        payloadMapper.insertContext(id, ownerId, digest, encoded);
        return StoreOutcome.applied(workspaceSnapshot);
    }

    @Override
    public Mono<ContextSnapshot> find(ExecutionOwner owner, String snapshotId) {
        return tx(() -> findInCurrentTransaction(owner, snapshotId));
    }

    public ContextSnapshot findInCurrentTransaction(ExecutionOwner owner, String snapshotId) {
        requireTransaction();
        var ownerId = ownerKey(owner);
        ContractChecks.id(snapshotId, "snapshotId");
        var row = payloadMapper.context(key(ownerId, snapshotId));
        if (row == null || !row.ownerKey().equals(ownerId)) {
            return null;
        }
        integrity(row);
        var workspaceSnapshot = executionRecordCodec.decode(row.workspaceSnapshot(), ContextSnapshot.class);
        if (!workspaceSnapshot.snapshotId().equals(snapshotId)) {
            throw new IllegalStateException("Snapshot identity mismatch");
        }
        return workspaceSnapshot;
    }

    private void requireTransaction() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || !org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(source)) {
            throw new IllegalStateException("Current AI payload transaction required");
        }
    }

    @Override
    public Mono<StoreOutcome<ResultRef>> put(ExecutionOwner owner, String invocationId, String attemptId,
                                             String resultKey, InvocationResult result) {
        var ownerId = ownerKey(owner);
        ContractChecks.id(invocationId, "invocationId");
        ContractChecks.id(attemptId, "attemptId");
        ContractChecks.id(resultKey, "resultKey");
        Objects.requireNonNull(result, "result");
        return tx(() -> {
            var id = key(ownerId, invocationId, attemptId, resultKey);
            lock(key("result-payload", id));
            var invocationBytes = executionMapper.invocationSnapshot(key(invocationId), true);
            var attemptBytes = executionMapper.attemptSnapshot(key(attemptId), false);
            if (invocationBytes == null || attemptBytes == null) {
                return StoreOutcome.rejected(NOT_FOUND);
            }
            var invocation = executionRecordCodec.decode(invocationBytes, Invocation.class);
            var attempt = executionRecordCodec.decode(attemptBytes, Attempt.class);
            if (!owner.equals(ExecutionOwners.from(invocation.request().context()))) {
                return StoreOutcome.rejected(OWNER_MISMATCH);
            }
            if (!attempt.invocationId().equals(invocationId)) {
                return StoreOutcome.rejected(INVALID_STATE);
            }
            var encoded = bytes(result);
            ContractChecks.require(encoded.getBytes(StandardCharsets.UTF_8).length <= invocation.request().options().maxOutputBytes(),
                    "Result exceeds invocation byte limit");
            var digest = CanonicalJson.sha256(encoded);
            var reference = new ResultRef(id, type(result), 1, digest, partial(result));
            var existing = payloadMapper.result(id);
            if (existing != null) {
                integrity(existing);
                if (!existing.ownerKey().equals(ownerId) || !existing.invocationKey().equals(key(invocationId))
                        || !existing.attemptKey().equals(key(attemptId))) {
                    throw new IllegalStateException("Result metadata mismatch");
                }
                return reference.equals(reference(id, existing))
                        ? StoreOutcome.replayed(reference) : StoreOutcome.rejected(IDEMPOTENCY_CONFLICT);
            }
            // 已保存的同内容仍可重放，但失租／已终态者不能新增字节作为新的执行证据。
            if (invocation.request().kind() == CapabilityDescriptor.Kind.TOOL
                    && (invocation.state() != Invocation.State.RUNNING || !attemptId.equals(invocation.activeAttemptId())
                    || !attempt.leaseExpiresAt().isAfter(systemMapper.databaseTime().toInstant())))
                return StoreOutcome.rejected(LEASE_LOST);
            payloadMapper.insertResult(id, ownerId, key(invocationId), key(attemptId), key(resultKey), reference.resultType(),
                    reference.partial() ? 1 : 0, digest, encoded);
            return StoreOutcome.applied(reference);
        });
    }

    @Override
    public Mono<InvocationResult> find(ExecutionOwner owner, String invocationId, ResultRef reference) {
        return tx(() -> resultInCurrentTransaction(owner, invocationId, reference));
    }

    public InvocationResult resultInCurrentTransaction(ExecutionOwner owner, String invocationId, ResultRef reference) {
        requireTransaction();
        var ownerId = ownerKey(owner);
        ContractChecks.id(invocationId, "invocationId");
        Objects.requireNonNull(reference, "reference");
        var row = payloadMapper.result(reference.resultId());
        if (row == null || !row.ownerKey().equals(ownerId) || !row.invocationKey().equals(key(invocationId))) {
            return null;
        }
        return verified(row, reference);
    }

    @Override
    public Mono<StagedResult> staged(ExecutionOwner owner, String invocationId, String attemptId, String resultKey) {
        var ownerId = ownerKey(owner);
        ContractChecks.id(invocationId, "invocationId");
        ContractChecks.id(attemptId, "attemptId");
        ContractChecks.id(resultKey, "resultKey");
        return tx(() -> {
            var id = key(ownerId, invocationId, attemptId, resultKey);
            var row = payloadMapper.result(id);
            if (row == null) return null;
            if (!row.ownerKey().equals(ownerId) || !row.invocationKey().equals(key(invocationId))
                    || !row.attemptKey().equals(key(attemptId)))
                throw new IllegalStateException("Staged result ownership mismatch");
            var ref = reference(id, row);
            return new StagedResult(ref, verified(row, ref));
        });
    }

    @Override
    public Mono<java.util.Map<String, InvocationResult>> findAll(ExecutionOwner owner, java.util.Map<String, ResultRef> references) {
        ContractChecks.require(references.size() <= 20, "Result batch exceeds limit");
        if (references.isEmpty()) return Mono.just(java.util.Map.of());
        var ownerId = ownerKey(owner);
        return tx(() -> {
            var rows = new java.util.HashMap<String, PayloadRow>();
            for (var row : payloadMapper.results(ownerId, references.values().stream().map(ResultRef::resultId).distinct().toList())) {
                rows.put(row.idKey(), row.payload());
            }
            var values = new java.util.HashMap<String, InvocationResult>();
            references.forEach((id, reference) -> {
                var row = rows.get(reference.resultId());
                if (row == null || !row.ownerKey().equals(ownerId) || !row.invocationKey().equals(key(id)))
                    throw new IllegalStateException("Committed result bytes are missing or mismatched");
                values.put(id, verified(row, reference));
            });
            return java.util.Map.copyOf(values);
        });
    }

    private InvocationResult verified(PayloadRow row, ResultRef reference) {
        integrity(row);
        if (!reference.equals(reference(reference.resultId(), row)))
            throw new IllegalStateException("Result reference mismatch");
        var value = executionRecordCodec.decode(row.workspaceSnapshot(), InvocationResult.class);
        if (!type(value).equals(reference.resultType()) || partial(value) != reference.partial())
            throw new IllegalStateException("Result type or completeness mismatch");
        return value;
    }

    private static ResultRef reference(String id, PayloadRow row) {
        return new ResultRef(id, row.resultType(), row.schemaVersion(), row.payloadDigest(), row.partial() == 1);
    }

    private static String type(InvocationResult value) {
        return switch (value) {
            case InvocationResult.Generation ignored -> "model-result";
            case InvocationResult.Embedding ignored -> "embedding-result";
            case InvocationResult.Tool ignored -> "tool-result";
            case InvocationResult.Media ignored -> "media-result";
            case InvocationResult.RemoteApplication ignored -> "remote-application-result";
        };
    }

    private static boolean partial(InvocationResult value) {
        return switch (value) {
            case InvocationResult.Generation generation -> !generation.value().complete();
            case InvocationResult.Tool tool -> tool.value().outcome() != ToolResult.Outcome.SUCCEEDED;
            default -> false;
        };
    }
}
