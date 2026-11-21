package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.binding.ToolBindingConstraints;
import com.arte.ainew.application.tool.binding.ToolBindingPlanner;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.pojo.tool.ToolBindingDefinition;
import com.arte.ainew.pojo.tool.ToolBindingResolution;
import com.arte.ainew.pojo.tool.ToolBindingResult;
import com.arte.ainew.pojo.tool.ToolExecutionPolicy;
import com.arte.ainew.pojo.tool.ToolRelease;
import com.arte.ainew.pojo.tool.ActiveToolBinding;
import com.arte.ainew.pojo.tool.ToolBindingRevision;
import com.arte.ainew.pojo.tool.ToolBindingSettings;
import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolBindingDigests;
import com.arte.ainew.serialization.ToolCatalogDigests;
import com.arte.ainew.serialization.ToolReleaseDigests;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolBindingCurrentReader;
import com.arte.ainew.spi.persistence.ToolCatalogStore;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import tools.jackson.databind.json.JsonMapper;
import io.r2dbc.spi.Row;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.function.Consumer;

import static com.arte.ainew.pojo.tool.ToolBindingResult.Rejection.*;
import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 在 R2DBC 调用事务锁定原绑定和发布身份，复核固定方案的当前可用性。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:08 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public final class R2dbcToolBindingCurrentReader implements ToolBindingCurrentReader {
    private static final int MAX_RECORD_BYTES = 1_000_000;
    static final int MAX_CHAIN_LENGTH = 128;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcToolCatalogStore catalog;
    private final R2dbcToolReleaseStore releases;
    private final Clock clock;
    private final ToolExecutionPolicy serverLimits;
    private final ToolBindingPlanner planner;
    private final Scheduler metadataScheduler;

    public R2dbcToolBindingCurrentReader(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                         R2dbcToolCatalogStore catalog, R2dbcToolReleaseStore releases,
                                         @Qualifier("newAiClock") Clock clock, NewAiProperties properties,
                                         @Qualifier("newAiToolDiscoveryScheduler") Scheduler metadataScheduler) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.catalog = catalog;
        this.releases = releases;
        this.clock = clock;
        this.metadataScheduler = metadataScheduler;
        var limits = properties.limits();
        this.serverLimits = new ToolExecutionPolicy(limits.maximumTimeout(), 10, Duration.ZERO, limits.maxInputBytes(),
                limits.maxOutputBytes(), ToolExecutionPolicy.ApprovalMode.NONE);
        this.planner = new ToolBindingPlanner(serverLimits, codec);
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> fixed(ExecutionOwner owner, DefinitionRef ref) {
        return transactions.required(() -> fixedInCurrentTransaction(owner, ref));
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> fixed(ExecutionOwner owner, DefinitionRef ref, Consumer<ToolCatalogStore.Batch> artifacts) {
        return transactions.required(() -> fixedWithArtifacts(owner, ref, artifacts));
    }

    private Mono<ToolBindingResult<ToolBindingResolution>> fixedWithArtifacts(ExecutionOwner owner, DefinitionRef ref,
                                                                              Consumer<ToolCatalogStore.Batch> material) {
        return fixedInCurrentTransaction(owner, ref).flatMap(result -> {
            if (!result.successful()) return Mono.just(result);
            return artifacts(result.value().tool().tool().definition()).map(batch -> {
                verifyContract(result.value(), batch);
                material.accept(batch);
                return result;
            });
        });
    }

    public Mono<ToolBindingResult<ToolBindingResolution>> fixedInCurrentTransaction(ExecutionOwner owner, DefinitionRef ref) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(ref, "ref").requireType("binding");
        ContractChecks.require(ref.version().matches("p1-[0-9a-f]{64}"), "Expected a fixed binding plan reference");
        return transactions.requireWritable().then(catalog.lock(bindingKey(ref.id())))
                .then(header(ref.id(), true))
                .filter(header -> header.owner().equals(owner))
                .flatMap(header -> catalog.lock(key("tool-release-identity", header.toolId()))
                        .then(resolution(ref))
                        .flatMap(plan -> check(header, plan))
                        .defaultIfEmpty(ToolBindingResult.rejected(NOT_FOUND, header.version())))
                .defaultIfEmpty(ToolBindingResult.rejected(NOT_FOUND, null));
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> inspect(ExecutionOwner owner, String bindingId) {
        return inspect(owner, bindingId, ignored -> {});
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> inspect(ExecutionOwner owner, String bindingId,
                                                                  Consumer<ToolCatalogStore.Batch> artifacts) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(bindingId, "bindingId");
        return transactions.readOnly(() -> header(bindingId, false).filter(header -> header.owner().equals(owner))
                .flatMap(header -> plan(header, false, artifacts))
                .defaultIfEmpty(ToolBindingResult.rejected(NOT_FOUND, null)));
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> inspectActive(ExecutionOwner owner, DefinitionRef ref) {
        return transactions.required(() -> activeInCurrentTransaction(owner, ref, ignored -> {}));
    }

    Mono<ToolBindingResult<ToolBindingResolution>> activeInCurrentTransaction(ExecutionOwner owner, DefinitionRef ref,
                                                                            Consumer<ToolCatalogStore.Batch> artifacts) {
        return transactions.requireWritable().then(header(ref.id(), false)).filter(header -> header.owner().equals(owner))
                .flatMap(header -> {
                    String slot = key("active-tool-binding", ownerKey(owner), header.toolId());
                    return catalog.lock(slot).then(database.sql("""
                                    SELECT row_version, snapshot FROM arte_ai_tool_active_binding WHERE slot_key = :slot
                                    ORDER BY row_version DESC LIMIT 1 FOR UPDATE
                                    """).bind("slot", slot).map((row, metadata) -> {
                                var active = JSON.readValue(row.get("snapshot", String.class), ActiveToolBinding.class);
                                if (!active.tool().id().equals(header.toolId())
                                        || !active.version().equals(Long.toString(row.get("row_version", Long.class)))) {
                                    throw new IllegalStateException("Active tool binding index integrity failure");
                                }
                                return active;
                            }).one()).filter(active -> active.binding().equals(ref))
                            .flatMap(active -> fixedWithArtifacts(owner, ref, material -> {
                                if (!material.tools().getFirst().tool().definition().equals(active.tool()))
                                    throw new IllegalStateException("Active tool binding contract mismatch");
                                artifacts.accept(material);
                            }))
                            .defaultIfEmpty(ToolBindingResult.rejected(VERSION_CONFLICT, header.version()));
                }).defaultIfEmpty(ToolBindingResult.rejected(NOT_FOUND, null));
    }

    private Mono<ToolBindingResult<ToolBindingResolution>> plan(ToolBindingDefinition header, boolean lock, Consumer<ToolCatalogStore.Batch> material) {
        return revision(header, lock).flatMap(revision -> header.enabled()
                ? propose(header.owner(), revision.definition(), header.version(), revision.settings(), false, PlatformTimes.businessNow(clock), lock, material)
                : Mono.just(ToolBindingResult.rejected(BINDING_DISABLED, header.version())));
    }

    Mono<ToolBindingResult<ToolBindingResolution>> propose(ExecutionOwner owner, DefinitionRef revision, long version,
                                                           ToolBindingSettings settings, boolean creating, Instant now,
                                                           boolean lock, Consumer<ToolCatalogStore.Batch> material) {
        if (!settings.secrets().isEmpty()) return Mono.just(ToolBindingResult.rejected(SECRET_UNSUPPORTED, version));
        return select(settings, now, lock).filter(release -> !creating || release.permitsNewBinding())
                .flatMap(release -> artifacts(release.tool()).flatMap(batch -> Mono.fromCallable(() ->
                        planner.plan(owner, revision, version, settings, release, batch, material)).subscribeOn(metadataScheduler)))
                .defaultIfEmpty(ToolBindingResult.rejected(TOOL_UNAVAILABLE, version))
                .onErrorResume(InvalidChain.class, failure -> Mono.just(ToolBindingResult.rejected(failure.reason, version)));
    }

    Mono<ToolRelease> select(ToolBindingSettings settings, Instant now, boolean lock) {
        return release(settings.tool(), lock).flatMap(release -> successor(settings, release, now, lock, new LinkedHashSet<>()));
    }

    Mono<ToolBindingResult<ToolBindingResolution>> resolve(ExecutionOwner owner, String bindingId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(bindingId, "bindingId");
        return transactions.required(() -> catalog.lock(bindingKey(bindingId)).then(header(bindingId, true))
                .filter(header -> header.owner().equals(owner)).flatMap(header -> catalog.lock(key("tool-release-identity", header.toolId()))
                        .then(plan(header, true, ignored -> {})).flatMap(result -> result.successful()
                                ? recordPlan(result.value()).thenReturn(result) : Mono.just(result)))
                .defaultIfEmpty(ToolBindingResult.rejected(NOT_FOUND, null)));
    }

    Mono<ToolBindingResult<ToolBindingResolution>> confirmAdmission(ToolExecutionSnapshot candidate) {
        var owner = candidate.binding().owner();
        var input = candidate.input();
        Consumer<ToolCatalogStore.Batch> check = batch -> {
            if (!new java.util.HashSet<>(batch.schemas()).equals(new java.util.HashSet<>(candidate.schemas()))) {
                throw new IllegalStateException("Tool execution schema integrity mismatch");
            }
        };
        if (candidate.request().context().parentExecutionId() != null)
            return fixedWithArtifacts(owner, candidate.binding().definition(), check);
        if (input.activeBinding() != null) return activeInCurrentTransaction(owner, input.activeBinding(), check);
        return transactions.requireWritable().then(catalog.lock(bindingKey(input.bindingId())))
                .then(header(input.bindingId(), true)).filter(header -> header.owner().equals(owner))
                .flatMap(header -> catalog.lock(key("tool-release-identity", header.toolId()))
                        .then(plan(header, true, check)).flatMap(result -> {
                            if (!result.successful() || !result.value().equals(candidate.binding())) return Mono.just(result);
                            return recordPlan(result.value()).thenReturn(result);
                        })).defaultIfEmpty(ToolBindingResult.rejected(NOT_FOUND, null));
    }

    Mono<Void> recordPlan(ToolBindingResolution plan) {
        String payload = CanonicalJson.normalize(codec.encode(plan));
        ContractChecks.require(payload.getBytes(StandardCharsets.UTF_8).length <= MAX_RECORD_BYTES, "Binding record exceeds byte limit");
        return database.sql("""
                        INSERT INTO arte_ai_tool_binding_resolution (artifact_key, binding_key, revision_key, tool_key, payload_digest, snapshot)
                        VALUES (:id, :binding, :revision, :tool, :digest, :snapshot)
                        ON DUPLICATE KEY UPDATE artifact_key = artifact_key
                        """).bind("id", id(plan.definition())).bind("binding", bindingKey(plan.definition().id()))
                .bind("revision", id(plan.revision())).bind("tool", id(plan.tool().tool().definition()))
                .bind("digest", CanonicalJson.sha256(payload)).bind("snapshot", payload).then()
                .then(resolution(plan.definition())).switchIfEmpty(Mono.error(new IllegalStateException("Tool binding resolution not recorded")))
                .doOnNext(saved -> {
                    if (!saved.equals(plan)) throw new IllegalStateException("Tool binding plan identity collision");
                }).then();
    }

    private Mono<ToolRelease> successor(ToolBindingSettings settings, ToolRelease release, Instant now, boolean lock,
                                        LinkedHashSet<DefinitionRef> visited) {
        if (!release.permitsExistingBinding(now)) return Mono.empty();
        if (!visited.add(release.tool()) || !release.tool().id().equals(settings.tool().id()))
            return Mono.error(new InvalidChain(CHAIN_INVALID));
        if (settings.versionPolicy() == ToolBindingSettings.VersionPolicy.PINNED) return Mono.just(release);
        return releases.successor(release.tool(), lock)
                .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty()).flatMap(next -> {
                    if (next.isEmpty()) return Mono.just(release);
                    if (!release.tool().equals(next.get().publication().review().compatibleFrom()))
                        return Mono.error(new InvalidChain(CHAIN_INVALID));
                    if (visited.size() >= MAX_CHAIN_LENGTH) return Mono.error(new InvalidChain(CHAIN_LIMIT_EXCEEDED));
                    return successor(settings, next.get(), now, lock, visited);
                });
    }

    private Mono<ToolBindingRevision> revision(ToolBindingDefinition header, boolean lock) {
        return revision(header.revision(), header, lock).switchIfEmpty(Mono.error(new IllegalStateException("Missing current binding revision")));
    }

    Mono<ToolBindingRevision> revision(DefinitionRef ref, ToolBindingDefinition header, boolean lock) {
        return database.sql("""
                        SELECT artifact_key, binding_key, revision_key, tool_key, payload_digest, snapshot
                        FROM arte_ai_tool_binding_revision WHERE artifact_key = :id
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", id(ref)).map((row, metadata) -> {
                    var revision = decode(row.get("snapshot", String.class), row.get("payload_digest", String.class), ToolBindingRevision.class);
                    var settings = revision.settings();
                    if (!ref.equals(revision.definition()) || !header.owner().equals(revision.owner())
                            || !header.toolId().equals(settings.tool().id()) || ref.equals(header.revision())
                            && (!header.name().equals(settings.name()) || settings.enabled() != header.enabled()
                                || !revision.createdAt().equals(header.updatedAt()))
                            || !id(ref).equals(row.get("artifact_key", String.class)) || !id(ref).equals(row.get("revision_key", String.class))
                            || !bindingKey(header.bindingId()).equals(row.get("binding_key", String.class))
                            || !id(settings.tool()).equals(row.get("tool_key", String.class))) {
                        throw new IllegalStateException("Binding revision index integrity failure");
                    }
                    return revision;
                }).one();
    }

    private Mono<ToolCatalogStore.Batch> artifacts(DefinitionRef ref) {
        return catalog.findArtifacts(ref).switchIfEmpty(Mono.error(new IllegalStateException("Missing published tool artifacts")));
    }

    private static void verifyContract(ToolBindingResolution plan, ToolCatalogStore.Batch batch) {
        if (!batch.tools().equals(List.of(plan.tool()))
                || !ToolReleaseDigests.contract(plan.tool(), batch.providers().getFirst(), batch.schemas()).equals(plan.contractDigest())) {
            throw new IllegalStateException("Active tool contract integrity failure");
        }
    }

    Mono<ToolBindingDefinition> header(String bindingId, boolean lock) {
        return database.sql("""
                        SELECT binding_key, owner_key, tool_id, row_version, payload_digest, snapshot
                        FROM arte_ai_tool_binding WHERE binding_key = :id
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", bindingKey(bindingId))
                .map((row, metadata) -> readHeader(row)).one().doOnNext(header -> {
                    if (!bindingId.equals(header.bindingId())) throw new IllegalStateException("Binding identity mismatch");
                });
    }

    ToolBindingDefinition readHeader(Row row) {
        var value = decode(row.get("snapshot", String.class), row.get("payload_digest", String.class), ToolBindingDefinition.class);
        if (!bindingKey(value.bindingId()).equals(row.get("binding_key", String.class))
                || !ownerKey(value.owner()).equals(row.get("owner_key", String.class))
                || !value.toolId().equals(row.get("tool_id", String.class)) || value.version() != row.get("row_version", Long.class))
            throw new IllegalStateException("Binding header index integrity failure");
        return value;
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
        return release(tool, true).map(release -> {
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

    private Mono<ToolRelease> release(DefinitionRef ref, boolean lock) {
        return releases.current(ref, lock).doOnNext(release -> {
            if (!ref.equals(release.tool())) throw new IllegalStateException("Release identity mismatch");
        });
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

    /**
     * 兼容链的可预期拒绝。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 07:13 ✾
     */
    static final class InvalidChain extends RuntimeException {
        final ToolBindingResult.Rejection reason;

        InvalidChain(ToolBindingResult.Rejection reason) {
            this.reason = reason;
        }
    }
}
