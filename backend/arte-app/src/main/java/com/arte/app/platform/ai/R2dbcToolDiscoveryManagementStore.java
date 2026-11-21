package com.arte.app.platform.ai;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.ToolDiscoveryReceipt;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.auth.ToolManagementAccess.Permit;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolCatalogStore;
import com.arte.ainew.spi.persistence.ToolDiscoveryManagementStore;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Comparator;
import java.util.Objects;
import java.util.Set;

/**
 * 在响应式事务中提交本地工具目录刷新和原始回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 14:03 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public final class R2dbcToolDiscoveryManagementStore implements ToolDiscoveryManagementStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcToolCatalogStore catalog;
    private final ExecutionRecordCodec codec;
    private final Clock clock;

    public R2dbcToolDiscoveryManagementStore(DatabaseClient database, PublicTransactionRunner transactions,
                                             R2dbcToolCatalogStore catalog, ExecutionRecordCodec codec,
                                             @Qualifier("newAiClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.catalog = catalog;
        this.codec = codec;
        this.clock = clock;
    }

    @Override
    public Mono<StoreOutcome<ToolDiscoveryReceipt>> findAuthorized(Permit permit, Scope scope, String key, String reason) {
        return find(permit.actor(), scope, key, reason, Mono.defer(() -> permit.requireInReactiveTransaction(Set.of())));
    }

    @Override
    public Mono<Commit> commitAuthorized(Permit permit, Scope scope, String key, String reason, ToolCatalogStore.Batch batch) {
        return commit(permit.actor(), scope, key, reason, batch, Mono.defer(() -> permit.requireInReactiveTransaction(Set.of())));
    }

    @Override
    public Mono<StoreOutcome<ToolDiscoveryReceipt>> failureAuthorized(Permit permit, Scope scope, String key, String reason,
                                                                       ToolDiscoveryReceipt.Code code) {
        return failure(permit.actor(), scope, key, reason, code, Mono.defer(() -> permit.requireInReactiveTransaction(Set.of())));
    }

    @Override
    public Mono<StoreOutcome<ToolDiscoveryReceipt>> find(TrustedActor actor, Scope scope, String key, String reason, Runnable authorization) {
        return find(actor, scope, key, reason, Mono.fromRunnable(authorization));
    }

    @Override
    public Mono<Commit> commit(TrustedActor actor, Scope scope, String key, String reason, ToolCatalogStore.Batch batch, Runnable authorization) {
        return commit(actor, scope, key, reason, batch, Mono.fromRunnable(authorization));
    }

    @Override
    public Mono<StoreOutcome<ToolDiscoveryReceipt>> failure(TrustedActor actor, Scope scope, String key, String reason,
                                                             ToolDiscoveryReceipt.Code code, Runnable authorization) {
        return failure(actor, scope, key, reason, code, Mono.fromRunnable(authorization));
    }

    private Mono<StoreOutcome<ToolDiscoveryReceipt>> find(TrustedActor actor, Scope scope, String key, String reason, Mono<Void> authorization) {
        validate(actor, scope, key, reason);
        return transactions.required(() -> authorization.then(catalog.lock(command(actor, key))).then(saved(actor, scope, key, reason)));
    }

    private Mono<Commit> commit(TrustedActor actor, Scope scope, String key, String reason, ToolCatalogStore.Batch batch, Mono<Void> authorization) {
        validate(actor, scope, key, reason);
        Objects.requireNonNull(batch);
        return Mono.defer(() -> {
            String digest = digest(batch);
            return transactions.required(() -> authorization.then(catalog.lock(command(actor, key))).then(saved(actor, scope, key, reason))
                    .map(saved -> {
                        var value = saved.value();
                        var prior = value != null && value.successful() && digest.equals(value.checksum())
                                ? StoreOutcome.replayed(batch) : StoreOutcome.<ToolCatalogStore.Batch>rejected(StoreOutcome.Code.INVALID_STATE);
                        return new Commit(prior, saved);
                    }).switchIfEmpty(Mono.defer(() -> catalog.putInCurrentTransaction(batch).flatMap(result -> {
                        boolean success = result.value() != null;
                        var code = success ? ToolDiscoveryReceipt.Code.valueOf(result.code().name()) : ToolDiscoveryReceipt.Code.STORE_REJECTED;
                        var receipt = receipt(actor, scope, key, reason, code, success ? digest : null,
                                success ? batch.providers().size() : 0, success ? batch.schemas().size() : 0, success ? batch.tools().size() : 0);
                        return insert(receipt).thenReturn(new Commit(result, StoreOutcome.applied(receipt)));
                    }))));
        });
    }

    private Mono<StoreOutcome<ToolDiscoveryReceipt>> failure(TrustedActor actor, Scope scope, String key, String reason,
                                                             ToolDiscoveryReceipt.Code code, Mono<Void> authorization) {
        validate(actor, scope, key, reason);
        ContractChecks.require(code != ToolDiscoveryReceipt.Code.APPLIED && code != ToolDiscoveryReceipt.Code.REPLAYED, "Failure cannot attest discovery");
        return transactions.required(() -> authorization.then(catalog.lock(command(actor, key))).then(saved(actor, scope, key, reason))
                .switchIfEmpty(Mono.defer(() -> {
                    var receipt = receipt(actor, scope, key, reason, code, null, 0, 0, 0);
                    return insert(receipt).thenReturn(StoreOutcome.applied(receipt));
                })));
    }

    private ToolDiscoveryReceipt receipt(TrustedActor actor, Scope scope, String key, String reason,
                                         ToolDiscoveryReceipt.Code code, String digest, int providers, int schemas, int tools) {
        return new ToolDiscoveryReceipt(command(actor, key), actor.principal().subjectId(), actor.principal().kind(), scope,
                key, reason, code, digest, providers, schemas, tools, PlatformTimes.businessNow(clock));
    }

    private Mono<StoreOutcome<ToolDiscoveryReceipt>> saved(TrustedActor actor, Scope scope, String key, String reason) {
        return database.sql("""
                SELECT command_key, request_digest, payload_digest, snapshot
                FROM arte_ai_tool_discovery_command WHERE command_key=:id FOR UPDATE
                """).bind("id", command(actor, key)).map((row, metadata) -> {
            String snapshot = row.get("snapshot", String.class);
            if (snapshot.getBytes(StandardCharsets.UTF_8).length > 32_768
                    || !CanonicalJson.sha256(snapshot).equals(row.get("payload_digest", String.class)))
                throw new IllegalStateException("Discovery receipt integrity failure");
            var receipt = codec.decode(snapshot, ToolDiscoveryReceipt.class);
            String commandKey = row.get("command_key", String.class);
            String requestDigest = row.get("request_digest", String.class);
            if (!commandKey.equals(receipt.commandId()) || !commandKey.equals(command(receipt.actorSubjectId(), receipt.actorKind().name(), receipt.idempotencyKey()))
                    || !requestDigest.equals(request(receipt.scope(), receipt.reason())))
                throw new IllegalStateException("Discovery receipt identity mismatch");
            return receipt.actorSubjectId().equals(actor.principal().subjectId()) && receipt.actorKind() == actor.principal().kind()
                    && receipt.scope().equals(scope) && receipt.idempotencyKey().equals(key) && requestDigest.equals(request(scope, reason))
                    ? StoreOutcome.replayed(receipt) : StoreOutcome.<ToolDiscoveryReceipt>rejected(StoreOutcome.Code.IDEMPOTENCY_CONFLICT);
        }).one();
    }

    private Mono<Void> insert(ToolDiscoveryReceipt receipt) {
        String json = CanonicalJson.normalize(codec.encode(receipt));
        return database.sql("""
                INSERT INTO arte_ai_tool_discovery_command(command_key, request_digest, payload_digest, snapshot)
                VALUES (:id, :request, :digest, :snapshot)
                """).bind("id", receipt.commandId()).bind("request", request(receipt.scope(), receipt.reason()))
                .bind("digest", CanonicalJson.sha256(json)).bind("snapshot", json).fetch().rowsUpdated().doOnNext(count -> {
                    if (count != 1) throw new IllegalStateException("Discovery audit was not recorded");
                }).then();
    }

    private static void validate(TrustedActor actor, Scope scope, String key, String reason) {
        Objects.requireNonNull(actor);
        Objects.requireNonNull(scope);
        ContractChecks.require(actor.principal().status() == com.arte.core.enums.platform.PrincipalStatusEnum.ACTIVE, "Inactive discovery actor");
        ContractChecks.id(key, "idempotencyKey");
        ContractChecks.text(reason, "reason", 1024);
    }

    private static String command(TrustedActor actor, String key) {
        return command(actor.principal().subjectId(), actor.principal().kind().name(), key);
    }

    private static String command(String actor, String kind, String key) {
        return CanonicalJson.key("tool-discovery-command", actor, kind, key);
    }

    private static String request(Scope scope, String reason) {
        return CanonicalJson.digest(CanonicalJson.fields("operation", "REFRESH_LOCAL_CATALOG", "scope", scope, "reason", reason));
    }

    /**
     * 来源候选已按固定引用排序；只摘要不可变契约，集合字段由各自 checksum 覆盖。
     */
    private static String digest(ToolCatalogStore.Batch batch) {
        var refs = Comparator.comparing(com.arte.core.pojo.reference.DefinitionRef::type).thenComparing(com.arte.core.pojo.reference.DefinitionRef::id).thenComparing(com.arte.core.pojo.reference.DefinitionRef::version);
        return CanonicalJson.digest(CanonicalJson.fields("format", "local-tool-discovery-v1", "providers", batch.providers().stream().sorted(Comparator.comparing(com.arte.ainew.pojo.tool.ToolProviderDefinition::definition, refs)).toList(),
                "schemas", batch.schemas().stream().sorted(Comparator.comparing(com.arte.ainew.pojo.tool.ToolSchemaDefinition::definition, refs)).map(s -> CanonicalJson.fields("definition", s.definition(), "checksum", s.checksum())).toList(),
                "tools", batch.tools().stream().sorted(Comparator.comparing(t -> t.tool().definition(), refs)).map(t -> CanonicalJson.fields("definition", t.tool().definition(), "checksum", t.tool().checksum(), "provider", t.provider(), "target", t.target())).toList()));
    }
}
