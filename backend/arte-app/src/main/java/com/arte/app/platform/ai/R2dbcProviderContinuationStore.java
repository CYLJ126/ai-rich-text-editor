package com.arte.app.platform.ai;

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
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords.TAG_BYTES;
import static com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords.currentAttempt;
import static com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords.matches;
import static com.arte.ainew.infrastructure.provider.continuation.ProviderContinuationRecords.rejected;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 将供应商续传材料加密存入与工具 Run 同库的响应式账本。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 18:35 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled", "ai-new-continuation.enabled"}, havingValue = "true")
public final class R2dbcProviderContinuationStore implements ProviderContinuationStore {

    private final DatabaseClient database;
    private final TransactionalOperator write;
    private final TransactionalOperator read;
    private final R2dbcBudgetSettlementService executions;
    private final ExecutionRecordCodec codec;
    private final ProviderContinuationRecords records;

    public R2dbcProviderContinuationStore(DatabaseClient database, R2dbcTransactionManager manager,
                                          R2dbcBudgetSettlementService executions,
                                          ExecutionRecordCodec codec, NewAiContinuationProperties properties) {
        this.database = database;
        var definition = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        definition.setTimeout(2);
        this.write = TransactionalOperator.create(manager, definition);
        var snapshot = new DefaultTransactionDefinition(definition);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.read = TransactionalOperator.create(manager, snapshot);
        this.executions = executions;
        this.codec = codec;
        this.records = new ProviderContinuationRecords(codec, properties);
    }

    @Override
    public Mono<StoreOutcome<ProviderContinuationRef>> save(Guard guard, Scope source, ProviderContinuationMaterial material) {
        if (!source.owner().equals(guard.invocation().owner()) || !source.invocationId().equals(guard.invocation().invocationId())
                || !source.attemptId().equals(guard.attemptId()) || !source.workerId().equals(guard.workerId())
                || source.fencingToken() != guard.fencingToken())
            return Mono.just(StoreOutcome.rejected(OWNER_MISMATCH));
        var work = invocation(source.invocationId(), true).flatMap(invocation -> saveLocked(guard, source, material, invocation))
                .switchIfEmpty(Mono.just(StoreOutcome.rejected(NOT_FOUND)));
        return write.transactional(work).onErrorResume(R2dbcBudgetSettlementService.Rejected.class,
                failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<StoreOutcome<ProviderContinuationRef>> saveLocked(Guard guard, Scope source, ProviderContinuationMaterial material,
                                                                   Invocation invocation) {
        if (!matches(source, invocation)) return Mono.just(StoreOutcome.rejected(OWNER_MISMATCH));
        if (invocation.version() != guard.invocation().expectedVersion())
            return Mono.just(StoreOutcome.rejected(VERSION_CONFLICT));
        return attempt(source.invocationId(), source.attemptId(), true)
                .flatMap(attempt -> executions.databaseTime().<StoreOutcome<ProviderContinuationRef>>flatMap(now -> {
                    if (!currentAttempt(source, invocation, attempt, now))
                        return Mono.just(StoreOutcome.rejected(LEASE_LOST));
                    if (attempt.version() != guard.expectedAttemptVersion())
                        return Mono.just(StoreOutcome.rejected(VERSION_CONFLICT));
                    return activeModel(source, invocation, now).flatMap(position -> persist(source, position, material));
                })).switchIfEmpty(Mono.just(StoreOutcome.rejected(LEASE_LOST)));
    }

    private Mono<StoreOutcome<ProviderContinuationRef>> persist(Scope source, Position position, ProviderContinuationMaterial material) {
        var reference = ProviderContinuationRef.of(source.route(), source.invocationId(), source.attemptId());
        return stored(source, reference).map(previous -> records.sameMaterial(source, reference, position, previous, material)
                        ? StoreOutcome.replayed(reference) : StoreOutcome.<ProviderContinuationRef>rejected(IDEMPOTENCY_CONFLICT))
                .switchIfEmpty(Mono.defer(() -> database.sql("""
                                SELECT COALESCE(SUM(GREATEST(OCTET_LENGTH(ciphertext) - :tag, 0)), 0)
                                FROM arte_ai_provider_continuation WHERE run_key = :run AND owner_key = :owner AND round_index <= :round
                                """).bind("tag", TAG_BYTES).bind("run", key(source.runId())).bind("owner", ownerKey(source.owner()))
                        .bind("round", position.round()).mapValue(Long.class).one().flatMap(priorBytes -> {
                            if (priorBytes > ProviderContinuationMaterial.MAX_BYTES - material.size())
                                throw rejected("PROVIDER_CONTINUATION_LIMIT_EXCEEDED");
                            var sealed = records.seal(source, reference, position, material);
                            return writeOne(database.sql("""
                                            INSERT INTO arte_ai_provider_continuation
                                            (material_key, owner_key, run_key, invocation_key, attempt_key, round_index, expires_at,
                                             message_digest, key_id, nonce, ciphertext)
                                            VALUES (:id, :owner, :run, :invocation, :attempt, :round, :expires, :digest, :keyId, :nonce, :ciphertext)
                                            """).bind("id", reference.material().id()).bind("owner", ownerKey(source.owner()))
                                    .bind("run", key(source.runId())).bind("invocation", key(reference.invocationId()))
                                    .bind("attempt", key(reference.attemptId())).bind("round", sealed.round()).bind("expires", sealed.expires())
                                    .bind("digest", sealed.messageDigest()).bind("keyId", sealed.keyId())
                                    .bind("nonce", sealed.nonce()).bind("ciphertext", sealed.ciphertext()))
                                    .thenReturn(StoreOutcome.applied(reference));
                        })));
    }

    @Override
    public Mono<List<ProviderContinuationMaterial>> load(Scope target, List<ProviderContinuationRef> references) {
        var fixed = List.copyOf(references);
        if (fixed.size() > ProviderContinuationMaterial.MAX_PRIOR_ROUNDS)
            return Mono.error(rejected("PROVIDER_CONTINUATION_LIMIT_EXCEEDED"));
        return read.transactional(executions.databaseTime()
                .flatMap(now -> invocation(target.invocationId(), false).filter(invocation -> matches(target, invocation))
                        .flatMap(invocation -> attempt(target.invocationId(), target.attemptId(), false)
                                .filter(attempt -> currentAttempt(target, invocation, attempt, now))
                                .flatMap(attempt -> activeModel(target, invocation, now)))
                        .switchIfEmpty(Mono.error(() -> rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH"))))
                .flatMap(position -> {
                    if (fixed.size() != position.round()) throw rejected("PROVIDER_CONTINUATION_MISSING");
                    if (fixed.stream().anyMatch(ref -> target.invocationId().equals(ref.invocationId())))
                        throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
                    return readVerified(target, fixed, position.expires(), null);
                }));
    }

    @Override
    public Mono<Void> verify(ToolChatRunSnapshot run, ConnectionDefinition connection,
                             List<ProviderContinuationRef> references, List<String> messageDigests) {
        var fixed = List.copyOf(references);
        var digests = List.copyOf(messageDigests);
        if (fixed.size() > ProviderContinuationMaterial.MAX_PRIOR_ROUNDS || fixed.size() != digests.size())
            return Mono.error(rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH"));
        long expires = run.context().deadline().toEpochMilli();
        return read.transactional(executions.databaseTime().flatMap(now -> {
            if (now.toEpochMilli() >= expires) throw rejected("PROVIDER_CONTINUATION_EXPIRED");
            return readVerified(Scope.forVerification(run, connection), fixed, expires, digests);
        })).then();
    }

    private Mono<List<ProviderContinuationMaterial>> readVerified(Scope target, List<ProviderContinuationRef> references,
                                                                  long expires, List<String> verifyDigests) {
        return Mono.defer(() -> {
            var batch = new ReadBatch();
            return Flux.range(0, references.size()).concatMap(round -> {
                var reference = references.get(round);
                return readSource(target, reference).doOnNext(row -> {
                    if (row.round() != round || row.expires() != expires
                            || verifyDigests != null && !row.messageDigest().equals(verifyDigests.get(round)))
                        throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
                    int size = row.ciphertext().length - TAG_BYTES;
                    if (size <= 0 || size > ProviderContinuationMaterial.MAX_BYTES - batch.bytes)
                        throw rejected("PROVIDER_CONTINUATION_LIMIT_EXCEEDED");
                    byte[] payload = records.open(target, reference, row);
                    try {
                        if (verifyDigests == null)
                            batch.materials.add(new ProviderContinuationMaterial(row.messageDigest(), payload));
                        batch.bytes += size;
                    } finally {
                        Arrays.fill(payload, (byte) 0);
                    }
                });
            }, 1).then(Mono.fromSupplier(() -> List.copyOf(batch.materials)));
        });
    }

    private Mono<Row> readSource(Scope target, ProviderContinuationRef reference) {
        if (!reference.equals(ProviderContinuationRef.of(target.route(), reference.invocationId(), reference.attemptId())))
            return Mono.error(rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH"));
        return invocation(reference.invocationId(), false).filter(source -> matches(target, source)
                        && source.state() == Invocation.State.SUCCEEDED
                        && reference.invocationId().equals(source.request().context().executionId())
                        && reference.attemptId().equals(source.activeAttemptId()))
                .flatMap(source -> attempt(reference.invocationId(), reference.attemptId(), false))
                .filter(attempt -> attempt.state() == Attempt.State.SUCCEEDED && reference.invocationId().equals(attempt.invocationId())
                        && reference.attemptId().equals(attempt.attemptId()))
                .switchIfEmpty(Mono.error(() -> rejected("PROVIDER_CONTINUATION_SOURCE_UNAVAILABLE")))
                .flatMap(attempt -> stored(target, reference))
                .switchIfEmpty(Mono.error(() -> rejected("PROVIDER_CONTINUATION_MISSING")));
    }

    private Mono<Row> stored(Scope scope, ProviderContinuationRef ref) {
        return database.sql("""
                        SELECT round_index, expires_at, message_digest, key_id, nonce, ciphertext FROM arte_ai_provider_continuation
                        WHERE material_key = :id AND owner_key = :owner AND run_key = :run
                        AND invocation_key = :invocation AND attempt_key = :attempt AND OCTET_LENGTH(ciphertext) <= :limit
                        """).bind("id", ref.material().id()).bind("owner", ownerKey(scope.owner())).bind("run", key(scope.runId()))
                .bind("invocation", key(ref.invocationId())).bind("attempt", key(ref.attemptId()))
                .bind("limit", ProviderContinuationMaterial.MAX_BYTES + TAG_BYTES)
                .map((row, metadata) -> new Row(row.get("round_index", Integer.class), row.get("expires_at", Long.class),
                        row.get("message_digest", String.class), row.get("key_id", String.class),
                        row.get("nonce", byte[].class), row.get("ciphertext", byte[].class))).one();
    }

    private Mono<Position> activeModel(Scope scope, Invocation invocation, Instant now) {
        return database.sql("""
                        SELECT r.deadline, r.state_snapshot, r.state_digest, r.input_snapshot, r.input_digest, s.snapshot, s.payload_digest
                        FROM arte_ai_tool_chat_run r JOIN arte_ai_tool_chat_run_step s ON s.run_key = r.run_key
                        WHERE r.run_key = :run AND r.owner_key = :owner AND s.child_key = :child
                        """).bind("run", key(scope.runId())).bind("owner", ownerKey(scope.owner())).bind("child", key(scope.invocationId()))
                .map((row, metadata) -> records.activeModel(scope, invocation, now, row.get("deadline", Long.class),
                        row.get("state_snapshot", String.class), row.get("state_digest", String.class), row.get("input_snapshot", String.class),
                        row.get("input_digest", String.class), row.get("snapshot", String.class), row.get("payload_digest", String.class))).one()
                .switchIfEmpty(Mono.error(() -> rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH")));
    }

    private Mono<Invocation> invocation(String id, boolean lock) {
        return database.sql("SELECT workspace_snapshot FROM arte_ai_invocation WHERE id_key = :id" + (lock ? " FOR UPDATE NOWAIT" : ""))
                .bind("id", key(id)).mapValue(String.class).one().map(payload -> codec.decode(payload, Invocation.class));
    }

    private Mono<Attempt> attempt(String invocationId, String attemptId, boolean lock) {
        return database.sql("""
                        SELECT workspace_snapshot FROM arte_ai_attempt
                        WHERE id_key = :id AND invocation_key = :invocation AND purpose = 'EXECUTE'
                        """ + (lock ? " FOR UPDATE NOWAIT" : ""))
                .bind("id", key(attemptId)).bind("invocation", key(invocationId)).mapValue(String.class).one()
                .map(payload -> codec.decode(payload, Attempt.class));
    }

    private static final class ReadBatch {
        private final List<ProviderContinuationMaterial> materials = new ArrayList<>();
        private int bytes;
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
