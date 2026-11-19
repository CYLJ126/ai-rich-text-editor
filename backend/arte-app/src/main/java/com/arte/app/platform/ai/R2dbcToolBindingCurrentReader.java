package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.binding.ToolBindingConstraints;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.pojo.tool.ToolBindingDefinition;
import com.arte.ainew.pojo.tool.ToolBindingResolution;
import com.arte.ainew.pojo.tool.ToolBindingResult;
import com.arte.ainew.pojo.tool.ToolExecutionPolicy;
import com.arte.ainew.pojo.tool.ToolRelease;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolBindingDigests;
import com.arte.ainew.serialization.ToolCatalogDigests;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolBindingCurrentReader;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

import static com.arte.ainew.pojo.tool.ToolBindingResult.Rejection.*;
import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 在 R2DBC 调用事务锁定原绑定和发布身份，复核固定方案的当前可用性。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:08 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcToolBindingCurrentReader implements ToolBindingCurrentReader {
    private static final int MAX_RECORD_BYTES = 1_000_000;

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcExecutionOutboxStore locks;
    private final Clock clock;
    private final ToolExecutionPolicy serverLimits;

    public R2dbcToolBindingCurrentReader(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                         R2dbcExecutionOutboxStore locks, @Qualifier("newAiClock") Clock clock, NewAiProperties properties) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.locks = locks;
        this.clock = clock;
        var limits = properties.limits();
        this.serverLimits = new ToolExecutionPolicy(limits.maximumTimeout(), 10, Duration.ZERO, limits.maxInputBytes(),
                limits.maxOutputBytes(), ToolExecutionPolicy.ApprovalMode.NONE);
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> fixed(ExecutionOwner owner, DefinitionRef ref) {
        return transactions.required(() -> fixedInCurrentTransaction(owner, ref));
    }

    public Mono<ToolBindingResult<ToolBindingResolution>> fixedInCurrentTransaction(ExecutionOwner owner, DefinitionRef ref) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(ref, "ref").requireType("binding");
        ContractChecks.require(ref.version().matches("p1-[0-9a-f]{64}"), "Expected a fixed binding plan reference");
        return transactions.requireWritable().then(locks.lockKey(bindingKey(ref.id())))
                .then(header(ref.id()))
                .filter(header -> header.owner().equals(owner))
                .flatMap(header -> locks.lockKey(key("tool-release-identity", header.toolId()))
                        .then(resolution(ref))
                        .flatMap(plan -> check(header, plan))
                        .defaultIfEmpty(ToolBindingResult.rejected(NOT_FOUND, header.version())))
                .defaultIfEmpty(ToolBindingResult.rejected(NOT_FOUND, null));
    }

    private Mono<ToolBindingDefinition> header(String bindingId) {
        return database.sql("""
                        SELECT binding_key, owner_key, tool_id, row_version, payload_digest, snapshot
                        FROM arte_ai_tool_binding WHERE binding_key = :id FOR UPDATE
                        """).bind("id", bindingKey(bindingId)).map((row, metadata) -> {
                    var header = decode(row.get("snapshot", String.class), row.get("payload_digest", String.class), ToolBindingDefinition.class);
                    if (!bindingId.equals(header.bindingId()) || !bindingKey(header.bindingId()).equals(row.get("binding_key", String.class))
                            || !ownerKey(header.owner()).equals(row.get("owner_key", String.class)) || !header.toolId().equals(row.get("tool_id", String.class))
                            || header.version() != row.get("row_version", Long.class)) throw new IllegalStateException("Binding header index integrity failure");
                    return header;
                }).one();
    }

    private Mono<ToolBindingResolution> resolution(DefinitionRef ref) {
        return database.sql("""
                        SELECT artifact_key, binding_key, revision_key, tool_key, payload_digest, snapshot
                        FROM arte_ai_tool_binding_resolution WHERE artifact_key = :id FOR UPDATE
                        """).bind("id", id(ref)).map((row, metadata) -> {
                    var plan = decode(row.get("snapshot", String.class), row.get("payload_digest", String.class), ToolBindingResolution.class);
                    var tool = plan.tool().tool();
                    String digest = ToolBindingDigests.resolution(plan.revision(), plan.owner(), plan.tool(), plan.contractDigest(),
                            plan.configurationDigest(), plan.effectivePolicy(), plan.networkOrigins(), plan.secrets());
                    if (!ref.equals(plan.definition()) || !id(ref).equals(row.get("artifact_key", String.class))
                            || !bindingKey(ref.id()).equals(row.get("binding_key", String.class)) || !id(plan.revision()).equals(row.get("revision_key", String.class))
                            || !id(tool.definition()).equals(row.get("tool_key", String.class)) || !tool.checksum().equals(ToolCatalogDigests.tool(tool))
                            || !ref.version().equals("p1-" + digest)
                            || !plan.configurationDigest().equals(ToolCatalogDigests.configuration(plan.effectiveConfiguration()))) {
                        throw new IllegalStateException("Binding resolution index integrity failure");
                    }
                    return plan;
                }).one();
    }

    private Mono<ToolBindingResult<ToolBindingResolution>> check(ToolBindingDefinition header, ToolBindingResolution plan) {
        var tool = plan.tool().tool().definition();
        if (!header.owner().equals(plan.owner()) || !header.toolId().equals(tool.id())) {
            return Mono.error(new IllegalStateException("Fixed plan ownership mismatch"));
        }
        if (!header.enabled()) return Mono.just(ToolBindingResult.rejected(BINDING_DISABLED, header.version()));
        if (!plan.secrets().isEmpty()) return Mono.just(ToolBindingResult.rejected(SECRET_UNSUPPORTED, header.version()));
        return release(tool).map(release -> {
            if (!release.permitsExistingBinding(PlatformTimes.businessNow(clock)))
                return ToolBindingResult.<ToolBindingResolution>rejected(TOOL_UNAVAILABLE, header.version());
            if (!release.publication().contractDigest().equals(plan.contractDigest()))
                throw new IllegalStateException("Fixed publication mismatch");
            if (ToolCatalogDigests.configurationBytes(plan.effectiveConfiguration()) > serverLimits.maxInputBytes())
                return ToolBindingResult.<ToolBindingResolution>rejected(CONFIGURATION_INVALID, header.version());
            try {
                if (!ToolBindingConstraints.intersect(plan.effectivePolicy(), serverLimits).equals(plan.effectivePolicy()))
                    return ToolBindingResult.<ToolBindingResolution>rejected(POLICY_CONFLICT, header.version());
            } catch (IllegalArgumentException conflict) {
                return ToolBindingResult.<ToolBindingResolution>rejected(POLICY_CONFLICT, header.version());
            }
            return ToolBindingResult.success(plan, header.version());
        }).defaultIfEmpty(ToolBindingResult.rejected(TOOL_UNAVAILABLE, header.version()));
    }

    private Mono<ToolRelease> release(DefinitionRef ref) {
        return database.sql("""
                        SELECT tool_key, compatible_from_key, row_version, state, payload_digest, release_snapshot, updated_micros
                        FROM arte_ai_tool_release WHERE tool_key = :id FOR UPDATE
                        """).bind("id", id(ref)).map((row, metadata) -> {
                    var release = decode(row.get("release_snapshot", String.class), row.get("payload_digest", String.class), ToolRelease.class);
                    if (!ref.equals(release.tool()) || release.state() == ToolRelease.State.DRAFT)
                        throw new IllegalStateException("Release identity mismatch");
                    var from = release.publication().review().compatibleFrom();
                    var at = release.changedAt();
                    long micros = Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000L), at.getNano() / 1000);
                    if (!id(ref).equals(row.get("tool_key", String.class)) || release.version() != row.get("row_version", Long.class)
                            || !release.state().name().equals(row.get("state", String.class)) || micros != row.get("updated_micros", Long.class)
                            || !Objects.equals(from == null ? null : id(from), row.get("compatible_from_key", String.class))) {
                        throw new IllegalStateException("Release index integrity failure");
                    }
                    return release;
                }).one();
    }

    private <T> T decode(String payload, String digest, Class<T> type) {
        if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_RECORD_BYTES || !CanonicalJson.sha256(payload).equals(digest)) {
            throw new IllegalStateException("Tool governance snapshot integrity failure");
        }
        return Objects.requireNonNull(codec.decode(payload, type));
    }

    private static String bindingKey(String binding) {
        return key("tool-binding", binding);
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key("tool-binding-owner", owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    private static String id(DefinitionRef ref) {
        return key(ref.type(), ref.id(), ref.version());
    }
}
