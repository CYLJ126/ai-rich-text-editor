package com.arte.ainew.persistence.mybatis;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.config.NewAiContinuationProperties;
import com.arte.ainew.infrastructure.http.GenerationException;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionCommands.Guard;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.generation.ProviderContinuationMaterial;
import com.arte.ainew.pojo.generation.ProviderContinuationRef;
import com.arte.ainew.pojo.tool.ToolChatRun;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.pojo.tool.ToolChatStep;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ProviderContinuationStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.utils.crypto.Sm4Util;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 在独立事务中加密保存完整模型轮次。续传只读取同一 Run 中已经成功完成的早期轮次。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 17:13 ✾
 */
public final class JdbcProviderContinuationStore implements ProviderContinuationStore {

    private static final int TAG_BYTES = 16;
    private static final int NONCE_BYTES = 12;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;
    private final ExecutionRecordCodec codec;
    private final Scheduler scheduler;
    private final String activeKey;
    private final Map<String, byte[]> keys;

    public JdbcProviderContinuationStore(DataSource source, ExecutionRecordCodec codec, Scheduler scheduler,
                                         NewAiContinuationProperties properties) {
        this.jdbc = new JdbcTemplate(source);
        this.jdbc.setQueryTimeout(2);
        this.write = new TransactionTemplate(new DataSourceTransactionManager(source));
        this.write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.write.setTimeout(2);
        this.codec = codec;
        this.scheduler = scheduler;
        this.activeKey = properties.activeKeyId();
        this.keys = keyRing(properties);
    }

    private static Map<String, byte[]> keyRing(NewAiContinuationProperties properties) {
        try {
            var valid = new HashMap<String, byte[]>();
            properties.keys().forEach((id, value) -> {
                byte[] bytes = Base64.getDecoder().decode(value);
                if (!id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}") || bytes.length != 16)
                    throw new IllegalArgumentException();
                valid.put(id, bytes);
            });
            if (!valid.containsKey(properties.activeKeyId())) throw new IllegalArgumentException();
            return Map.copyOf(valid);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Provider continuation requires a valid SM4 key ring");
        }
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
        if (previous != null) {
            if (previous.round() != position.round() || previous.expires() != position.expires()
                    || !previous.messageDigest().equals(material.messageDigest()))
                return StoreOutcome.rejected(IDEMPOTENCY_CONFLICT);
            byte[] original = open(source, reference, previous);
            byte[] incoming = material.payload();
            try {
                return MessageDigest.isEqual(original, incoming)
                        ? StoreOutcome.replayed(reference) : StoreOutcome.rejected(IDEMPOTENCY_CONFLICT);
            } finally {
                Arrays.fill(original, (byte) 0);
                Arrays.fill(incoming, (byte) 0);
            }
        }
        long priorBytes = Objects.requireNonNull(jdbc.queryForObject("""
                SELECT COALESCE(SUM(GREATEST(OCTET_LENGTH(ciphertext)-?,0)),0)
                FROM arte_ai_provider_continuation WHERE run_key=? AND owner_key=? AND round_index<=?
                """, Long.class, TAG_BYTES, key(source.runId()), ownerKey(source.owner()), position.round()));
        if (priorBytes > ProviderContinuationMaterial.MAX_BYTES - material.size())
            throw rejected("PROVIDER_CONTINUATION_LIMIT_EXCEEDED");
        var nonce = Sm4Util.generateNonce();
        byte[] clear = material.payload();
        byte[] encrypted;
        try {
            encrypted = Sm4Util.encryptGCM(clear, keys.get(activeKey), nonce,
                    aad(source, reference, position.round(), position.expires(), material.messageDigest(), activeKey));
        } catch (Exception failure) {
            throw new IllegalStateException("Provider continuation encryption failed");
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
        jdbc.update("""
                        INSERT INTO arte_ai_provider_continuation
                        (material_key,owner_key,run_key,invocation_key,attempt_key,round_index,expires_at,message_digest,key_id,nonce,ciphertext)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?)
                        """, reference.material().id(), ownerKey(source.owner()), key(source.runId()), key(reference.invocationId()),
                key(reference.attemptId()), position.round(), position.expires(), material.messageDigest(), activeKey, nonce, encrypted);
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
            byte[] payload = open(target, reference, row);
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

    private record Row(int round, long expires, String messageDigest, String keyId, byte[] nonce, byte[] ciphertext) {
    }

    private record Position(int round, long expires) {
    }

    private Position activeModel(Scope scope, Invocation invocation, Instant now) {
        var positions = jdbc.query("""
                SELECT r.deadline,r.state_snapshot,r.state_digest,r.input_snapshot,r.input_digest,s.snapshot,s.payload_digest
                FROM arte_ai_tool_chat_run r JOIN arte_ai_tool_chat_run_step s ON s.run_key=r.run_key
                WHERE r.run_key=? AND r.owner_key=? AND s.child_key=?
                """, (row, index) -> {
            long expires = row.getLong(1);
            if (expires <= now.toEpochMilli()) throw rejected("PROVIDER_CONTINUATION_EXPIRED");
            var run = checked(row.getString(2), row.getString(3), ToolChatRun.class);
            var fixed = checked(row.getString(4), row.getString(5), ToolChatRunSnapshot.class);
            var step = checked(row.getString(6), row.getString(7), ToolChatStep.class);
            if (!run.runId().equals(scope.runId()) || !run.owner().equals(scope.owner()) || run.state() != ToolChatRun.State.RUNNING
                    || run.checkpoint().phase() != ToolChatRun.Phase.WAITING_MODEL
                    || !run.checkpoint().children().equals(List.of(scope.invocationId()))
                    || !step.runId().equals(run.runId()) || !step.childExecutionId().equals(scope.invocationId())
                    || run.checkpoint().roundIndex() != step.roundIndex()
                    || !fixed.context().executionId().equals(run.runId()) || !ExecutionOwners.from(fixed.context()).equals(scope.owner())
                    || fixed.context().deadline().toEpochMilli() != expires || !fixed.model().definition().equals(scope.binding())
                    || !fixed.model().capability().definition().equals(scope.capability()) || !fixed.model().connection().equals(scope.connection())
                    || !CanonicalJson.digest(fixed.model()).equals(scope.bindingDigest())
                    || !(step.input() instanceof ToolChatStep.Model model) || !model.context().snapshotId().equals(invocation.contextSnapshotId())
                    || !(invocation.request().input() instanceof GenerationRequest generation)
                    || !model.context().messages().equals(generation.messages())
                    || !fixed.generation().equals(generation.options()) || !fixed.tools().descriptions().equals(generation.tools())) {
                throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
            }
            return new Position(step.roundIndex(), expires);
        }, key(scope.runId()), ownerKey(scope.owner()), key(scope.invocationId()));
        if (positions.isEmpty()) throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
        return positions.getFirst();
    }

    private <T> T checked(String text, String digest, Class<T> type) {
        if (!CanonicalJson.sha256(text).equals(digest)) throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
        return codec.decode(text, type);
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

    private static boolean matches(Scope scope, Invocation row) {
        return row != null && ExecutionOwners.from(row.request().context()).equals(scope.owner())
                && scope.runId().equals(row.request().context().parentExecutionId())
                && scope.binding().equals(row.request().binding()) && scope.capability().equals(row.request().capability())
                && scope.route().kind() == row.request().kind() && row.request().input() instanceof GenerationRequest input
                && input.options().thinkingEffort() != null && !input.tools().isEmpty();
    }

    private static boolean currentAttempt(Scope scope, Invocation invocation, Attempt attempt, Instant now) {
        return invocation.state() == Invocation.State.RUNNING && scope.invocationId().equals(invocation.request().context().executionId())
                && invocation.request().options().deadline().isAfter(now)
                && scope.attemptId().equals(invocation.activeAttemptId()) && attempt != null
                && scope.attemptId().equals(attempt.attemptId()) && scope.invocationId().equals(attempt.invocationId())
                && scope.workerId().equals(attempt.workerId()) && scope.fencingToken() == attempt.fencingToken()
                && attempt.leaseExpiresAt().isAfter(now) && attempt.state() == Attempt.State.RUNNING
                && attempt.dispatch() != Attempt.Dispatch.NOT_STARTED;
    }

    private Instant databaseNow() {
        // 直接读取数据库 Epoch 毫秒，避免 JDBC 以 JVM 时区解释 MySQL 会话本地时间。
        return Instant.ofEpochMilli(Objects.requireNonNull(jdbc.queryForObject("""
                SELECT FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)))*1000.0
                    + FLOOR(EXTRACT(MICROSECOND FROM CURRENT_TIMESTAMP(3))/1000)
                """, Long.class)));
    }

    private byte[] open(Scope scope, ProviderContinuationRef reference, Row row) {
        try {
            var cipherKey = keys.get(row.keyId());
            if (cipherKey == null || row.nonce().length != NONCE_BYTES) throw new IllegalArgumentException();
            return Sm4Util.decryptGCM(row.ciphertext(), cipherKey, row.nonce(),
                    aad(scope, reference, row.round(), row.expires(), row.messageDigest(), row.keyId()));
        } catch (Exception invalid) {
            throw rejected("INVALID_PROVIDER_CONTINUATION");
        }
    }

    private static byte[] aad(Scope scope, ProviderContinuationRef reference, int round, long expires, String digest, String keyId) {
        return CanonicalJson.encode(CanonicalJson.fields("format", "sm4-gcm:v1", "owner", scope.owner(), "run", scope.runId(),
                "binding", scope.binding(), "bindingDigest", scope.bindingDigest(), "capability", scope.capability(), "connection", scope.connection(),
                "connectionDigest", scope.connectionDigest(), "reference", reference, "round", round, "expires", expires,
                "messageDigest", digest, "keyId", keyId)).getBytes(StandardCharsets.UTF_8);
    }

    private static GenerationException rejected(String code) {
        return GenerationException.beforeSend(code);
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
