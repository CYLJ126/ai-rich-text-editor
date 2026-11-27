package com.arte.ainew.infrastructure.provider.continuation;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.config.NewAiContinuationProperties;
import com.arte.ainew.infrastructure.http.GenerationException;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.generation.ProviderContinuationMaterial;
import com.arte.ainew.pojo.generation.ProviderContinuationRef;
import com.arte.ainew.pojo.tool.ToolChatRun;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.pojo.tool.ToolChatStep;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ProviderContinuationStore.Scope;
import com.arte.core.utils.crypto.Sm4Util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/**
 * 供应商续传记录的校验与加密格式，供存储实现共用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 18:35 ✾
 */
public final class ProviderContinuationRecords {

    public static final int TAG_BYTES = 16;
    private static final int NONCE_BYTES = 12;
    private final ExecutionRecordCodec codec;
    private final String activeKey;
    private final Map<String, byte[]> keys;

    public ProviderContinuationRecords(ExecutionRecordCodec codec, NewAiContinuationProperties properties) {
        this.codec = codec;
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

    public record Row(int round, long expires, String messageDigest, String keyId, byte[] nonce, byte[] ciphertext) {
    }

    public record Position(int round, long expires) {
    }

    public Position activeModel(Scope scope, Invocation invocation, Instant now, long expires,
                                String runPayload, String runDigest, String fixedPayload, String fixedDigest,
                                String stepPayload, String stepDigest) {
        if (expires <= now.toEpochMilli()) throw rejected("PROVIDER_CONTINUATION_EXPIRED");
        var run = checked(runPayload, runDigest, ToolChatRun.class);
        var fixed = checked(fixedPayload, fixedDigest, ToolChatRunSnapshot.class);
        var step = checked(stepPayload, stepDigest, ToolChatStep.class);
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
    }

    private <T> T checked(String text, String digest, Class<T> type) {
        if (!CanonicalJson.sha256(text).equals(digest)) throw rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH");
        return codec.decode(text, type);
    }

    public static boolean matches(Scope scope, Invocation row) {
        return row != null && ExecutionOwners.from(row.request().context()).equals(scope.owner())
                && scope.runId().equals(row.request().context().parentExecutionId())
                && scope.binding().equals(row.request().binding()) && scope.capability().equals(row.request().capability())
                && scope.route().kind() == row.request().kind() && row.request().input() instanceof GenerationRequest input
                && input.options().thinkingEffort() != null && !input.tools().isEmpty();
    }

    public static boolean currentAttempt(Scope scope, Invocation invocation, Attempt attempt, Instant now) {
        return invocation.state() == Invocation.State.RUNNING && scope.invocationId().equals(invocation.request().context().executionId())
                && invocation.request().options().deadline().isAfter(now)
                && scope.attemptId().equals(invocation.activeAttemptId()) && attempt != null
                && scope.attemptId().equals(attempt.attemptId()) && scope.invocationId().equals(attempt.invocationId())
                && scope.workerId().equals(attempt.workerId()) && scope.fencingToken() == attempt.fencingToken()
                && attempt.leaseExpiresAt().isAfter(now) && attempt.state() == Attempt.State.RUNNING
                && attempt.dispatch() != Attempt.Dispatch.NOT_STARTED;
    }

    public boolean sameMaterial(Scope scope, ProviderContinuationRef reference, Position position,
                                Row row, ProviderContinuationMaterial material) {
        if (row.round() != position.round() || row.expires() != position.expires()
                || !row.messageDigest().equals(material.messageDigest())) return false;
        byte[] original = open(scope, reference, row);
        byte[] incoming = material.payload();
        try {
            return MessageDigest.isEqual(original, incoming);
        } finally {
            Arrays.fill(original, (byte) 0);
            Arrays.fill(incoming, (byte) 0);
        }
    }

    public Row seal(Scope scope, ProviderContinuationRef reference, Position position, ProviderContinuationMaterial material) {
        byte[] nonce = Sm4Util.generateNonce();
        byte[] clear = material.payload();
        try {
            byte[] encrypted = Sm4Util.encryptGCM(clear, keys.get(activeKey), nonce,
                    aad(scope, reference, position.round(), position.expires(), material.messageDigest(), activeKey));
            return new Row(position.round(), position.expires(), material.messageDigest(), activeKey, nonce, encrypted);
        } catch (Exception failure) {
            throw new IllegalStateException("Provider continuation encryption failed");
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
    }

    public byte[] open(Scope scope, ProviderContinuationRef reference, Row row) {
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

    public static GenerationException rejected(String code) {
        return GenerationException.beforeSend(code);
    }

}
