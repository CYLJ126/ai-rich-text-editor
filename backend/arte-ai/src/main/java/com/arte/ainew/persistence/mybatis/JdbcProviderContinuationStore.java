package com.arte.ainew.persistence.mybatis;

import com.arte.ainew.config.NewAiContinuationProperties;
import com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords;
import com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords.Position;
import com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords.Row;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionCommands.Guard;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.generation.ProviderContinuationMaterial;
import com.arte.ainew.pojo.generation.ProviderContinuationRef;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ProviderContinuationStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords.TAG_BYTES;
import static com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords.currentAttempt;
import static com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords.matches;
import static com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords.rejected;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 在独立事务中加密保存完整模型轮次。续传只读取同一 Run 中已经成功完成的早期轮次。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 17:13 ✾
 */
public final class JdbcProviderContinuationStore implements ProviderContinuationStore {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;
    private final ExecutionRecordCodec codec;
    private final Scheduler scheduler;
    private final ProviderContinuationRecords records;

    public JdbcProviderContinuationStore(DataSource source, ExecutionRecordCodec codec, Scheduler scheduler,
                                         NewAiContinuationProperties properties) {
        this.jdbc = new JdbcTemplate(source);
        this.jdbc.setQueryTimeout(2);
        this.write = new TransactionTemplate(new DataSourceTransactionManager(source));
        this.write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.write.setTimeout(2);
        this.codec = codec;
        this.scheduler = scheduler;
        this.records = new ProviderContinuationRecords(codec, properties);
    }

    @Override
    public Mono<StoreOutcome<ProviderContinuationRef>> save(Guard guard, Scope source, ProviderContinuationMaterial material) {
        if (!source.owner().equals(guard.invocation().owner()) || !source.invocationId().equals(guard.invocation().invocationId())
                || !source.attemptId().equals(guard.attemptId()) || !source.workerId().equals(guard.workerId())
                || source.fencingToken() != guard.fencingToken())
            return Mono.just(StoreOutcome.rejected(OWNER_MISMATCH));
        return Mono.fromCallable(() -> write.execute(status -> saveLocked(guard, source, material))).subscribeOn(scheduler);
    }

    private StoreOutcome<ProviderContinuationRef> saveLocked(Guard guard, Scope source, ProviderContinuationMaterial material) {
        var invocation = invocation(source.invocationId(), true);
        if (invocation == null) return StoreOutcome.rejected(NOT_FOUND);
        if (!matches(source, invocation)) return StoreOutcome.rejected(OWNER_MISMATCH);
        if (invocation.version() != guard.invocation().expectedVersion())
            return StoreOutcome.rejected(VERSION_CONFLICT);
        var attempt = attempt(source.invocationId(), source.attemptId(), true);
        var now = databaseNow();
        if (!currentAttempt(source, invocation, attempt, now)) return StoreOutcome.rejected(LEASE_LOST);
        if (attempt.version() != guard.expectedAttemptVersion()) return StoreOutcome.rejected(VERSION_CONFLICT);
        var position = activeModel(source, invocation, now);
        var reference = ProviderContinuationRef.of(source.route(), source.invocationId(), source.attemptId());
        var previous = stored(source, reference);
        if (previous != null) return records.sameMaterial(source, reference, position, previous, material)
                ? StoreOutcome.replayed(reference) : StoreOutcome.rejected(IDEMPOTENCY_CONFLICT);
        long priorBytes = Objects.requireNonNull(jdbc.queryForObject("""
                SELECT COALESCE(SUM(GREATEST(OCTET_LENGTH(ciphertext)-?,0)),0)
                FROM arte_ai_provider_continuation WHERE run_key=? AND owner_key=? AND round_index<=?
                """, Long.class, TAG_BYTES, key(source.runId()), ownerKey(source.owner()), position.round()));
        if (priorBytes > ProviderContinuationMaterial.MAX_BYTES - material.size())
            throw rejected("PROVIDER_CONTINUATION_LIMIT_EXCEEDED");
        var sealed = records.seal(source, reference, position, material);
        jdbc.update("""
                        INSERT INTO arte_ai_provider_continuation
                        (material_key,owner_key,run_key,invocation_key,attempt_key,round_index,expires_at,message_digest,key_id,nonce,ciphertext)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?)
                        """, reference.material().id(), ownerKey(source.owner()), key(source.runId()), key(reference.invocationId()),
                key(reference.attemptId()), position.round(), position.expires(), sealed.messageDigest(), sealed.keyId(), sealed.nonce(), sealed.ciphertext());
        return StoreOutcome.applied(reference);
    }

    @Override
    public Mono<List<ProviderContinuationMaterial>> load(Scope target, List<ProviderContinuationRef> references) {
        var fixed = List.copyOf(references);
        if (fixed.size() > ProviderContinuationMaterial.MAX_PRIOR_ROUNDS)
            return Mono.error(rejected("PROVIDER_CONTINUATION_LIMIT_EXCEEDED"));
        return Mono.fromCallable(() -> loadChecked(target, fixed)).subscribeOn(scheduler);
    }

    private List<ProviderContinuationMaterial> loadChecked(Scope target, List<ProviderContinuationRef> references) {
        var now = databaseNow();
        var current = invocation(target.invocationId(), false);
        if (!matches(target, current) || !currentAttempt(target, current, attempt(target.invocationId(), target.attemptId(), false), now))
            throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
        var position = activeModel(target, current, now);
        if (references.size() != position.round()) throw rejected("PROVIDER_CONTINUATION_MISSING");
        if (references.stream().anyMatch(ref -> target.invocationId().equals(ref.invocationId())))
            throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
        return readVerified(target, references, position.expires(), null);
    }

    @Override
    public Mono<Void> verify(ToolChatRunSnapshot run, ConnectionDefinition connection,
                             List<ProviderContinuationRef> references, List<String> messageDigests) {
        var fixed = List.copyOf(references);
        var digests = List.copyOf(messageDigests);
        return Mono.fromRunnable(() -> {
            if (fixed.size() > ProviderContinuationMaterial.MAX_PRIOR_ROUNDS || fixed.size() != digests.size())
                throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
            long expires = run.context().deadline().toEpochMilli();
            if (databaseNow().toEpochMilli() >= expires) throw rejected("PROVIDER_CONTINUATION_EXPIRED");
            readVerified(Scope.forVerification(run, connection), fixed, expires, digests);
        }).subscribeOn(scheduler).then();
    }

    private List<ProviderContinuationMaterial> readVerified(Scope target, List<ProviderContinuationRef> references,
                                                            long expires, List<String> verifyDigests) {
        int bytes = 0;
        var materials = new ArrayList<ProviderContinuationMaterial>();
        for (int round = 0; round < references.size(); round++) {
            var reference = references.get(round);
            if (!reference.equals(ProviderContinuationRef.of(target.route(), reference.invocationId(), reference.attemptId())))
                throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
            var source = invocation(reference.invocationId(), false);
            var sourceAttempt = attempt(reference.invocationId(), reference.attemptId(), false);
            if (!matches(target, source) || source.state() != Invocation.State.SUCCEEDED
                    || !reference.invocationId().equals(source.request().context().executionId())
                    || !reference.attemptId().equals(source.activeAttemptId()) || sourceAttempt == null
                    || sourceAttempt.state() != Attempt.State.SUCCEEDED
                    || !reference.invocationId().equals(sourceAttempt.invocationId())
                    || !reference.attemptId().equals(sourceAttempt.attemptId()))
                throw rejected("PROVIDER_CONTINUATION_SOURCE_UNAVAILABLE");
            var row = stored(target, reference);
            if (row == null) throw rejected("PROVIDER_CONTINUATION_MISSING");
            if (row.round() != round || row.expires() != expires
                    || verifyDigests != null && !row.messageDigest().equals(verifyDigests.get(round)))
                throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
            int size = row.ciphertext().length - TAG_BYTES;
            if (size <= 0 || size > ProviderContinuationMaterial.MAX_BYTES - bytes)
                throw rejected("PROVIDER_CONTINUATION_LIMIT_EXCEEDED");
            byte[] payload = records.open(target, reference, row);
            try {
                if (verifyDigests == null)
                    materials.add(new ProviderContinuationMaterial(row.messageDigest(), payload));
                bytes += size;
            } finally {
                Arrays.fill(payload, (byte) 0);
            }
        }
        return List.copyOf(materials);
    }

    private Row stored(Scope scope, ProviderContinuationRef ref) {
        return jdbc.query("""
                        SELECT round_index,expires_at,message_digest,key_id,nonce,ciphertext FROM arte_ai_provider_continuation
                        WHERE material_key=? AND owner_key=? AND run_key=? AND invocation_key=? AND attempt_key=?
                        AND OCTET_LENGTH(ciphertext)<=?
                        """, (row, index) -> new Row(row.getInt(1), row.getLong(2), row.getString(3), row.getString(4),
                        row.getBytes(5), row.getBytes(6)), ref.material().id(), ownerKey(scope.owner()), key(scope.runId()), key(ref.invocationId()),
                key(ref.attemptId()), ProviderContinuationMaterial.MAX_BYTES + TAG_BYTES).stream().findFirst().orElse(null);
    }

    private Position activeModel(Scope scope, Invocation invocation, Instant now) {
        var positions = jdbc.query("""
                SELECT r.deadline,r.state_snapshot,r.state_digest,r.input_snapshot,r.input_digest,s.snapshot,s.payload_digest
                FROM arte_ai_tool_chat_run r JOIN arte_ai_tool_chat_run_step s ON s.run_key=r.run_key
                WHERE r.run_key=? AND r.owner_key=? AND s.child_key=?
                        """, (row, index) -> records.activeModel(scope, invocation, now, row.getLong(1), row.getString(2),
                        row.getString(3), row.getString(4), row.getString(5), row.getString(6), row.getString(7)),
                key(scope.runId()), ownerKey(scope.owner()), key(scope.invocationId()));
        if (positions.isEmpty()) throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
        return positions.getFirst();
    }

    private Invocation invocation(String id, boolean lock) {
        return jdbc.query("SELECT workspace_snapshot FROM arte_ai_invocation WHERE id_key=?" + (lock ? " FOR UPDATE NOWAIT" : ""),
                (row, index) -> codec.decode(row.getString(1), Invocation.class), key(id)).stream().findFirst().orElse(null);
    }

    private Attempt attempt(String invocationId, String attemptId, boolean lock) {
        return jdbc.query("SELECT workspace_snapshot FROM arte_ai_attempt WHERE id_key=? AND invocation_key=? AND purpose='EXECUTE'"
                        + (lock ? " FOR UPDATE NOWAIT" : ""), (row, index) -> codec.decode(row.getString(1), Attempt.class),
                key(attemptId), key(invocationId)).stream().findFirst().orElse(null);
    }

    private Instant databaseNow() {
        // 直接读取数据库 Epoch 毫秒，避免 JDBC 以 JVM 时区解释 MySQL 会话本地时间。
        return Instant.ofEpochMilli(Objects.requireNonNull(jdbc.queryForObject("""
                SELECT FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)))*1000.0
                    + FLOOR(EXTRACT(MICROSECOND FROM CURRENT_TIMESTAMP(3))/1000)
                """, Long.class)));
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
