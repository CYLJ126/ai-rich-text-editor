package com.arte.app.platform.ai;

import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ModelRouteKey;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.app.platform.ai.AiControlData.*;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static com.arte.app.platform.ai.AiCatalogRules.MANAGE_EGRESS;

/**
 * 通过 R2DBC 核验平台 AI 配置权限并管理模型出口策略。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 00:35 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcAiConfigurationService {
    private static final String EGRESS_RESULT = "ai:egress:view:v1";
    private static final String CATALOG_RESULT = "ai:catalog:view:v1";
    private static final CommandScope PLATFORM_SCOPE = new CommandScope(null, null);
    private static final String VIEW_EGRESS = "aiSecurity:viewEgress";
    static final List<String> CATALOG_OPERATIONS = List.of("admin", "aiConfiguration:manage");
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCurrentOperations operations;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcResourceAcl effects;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final PlatformJson json;
    private final Clock clock;
    private final AiProperties infrastructure;
    private final ObjectProvider<ModelGateway> gateways;

    public R2dbcAiConfigurationService(DatabaseClient database, PublicTransactionRunner transactions,
                                        R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                        PublicOutboxStore outbox, PlatformIdGenerator ids, PlatformJson json,
                                        @Qualifier("platformWorkspaceClock") Clock clock, AiProperties infrastructure, ObjectProvider<ModelGateway> gateways) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.operations = new R2dbcCurrentOperations(database);
        this.receipts = receipts;
        this.effects = new R2dbcResourceAcl(database, json, clock);
        this.outbox = outbox;
        this.ids = ids;
        this.json = json;
        this.clock = clock;
        this.infrastructure = infrastructure;
        this.gateways = gateways;
    }

    public Mono<ConfigurationCapabilities> capabilities(Authentication auth) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                operations.current(actor.accountName()).map(allowed -> {
                    boolean templates = CATALOG_OPERATIONS.stream().anyMatch(allowed::contains);
                    boolean egress = allowed.contains(MANAGE_EGRESS);
                    return new ConfigurationCapabilities(true, false, false, templates, egress, egress || allowed.contains(VIEW_EGRESS));
                })));
    }

    public Mono<CatalogView> catalog(Authentication auth) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireCatalog(actor.accountName()).then(currentCatalog())));
    }

    public List<ModelRouteKey> generationRoutes() {
        return AiCatalogRules.generationRoutes(gateways.getIfAvailable());
    }

    public Mono<CommandReceipt<CatalogView>> initializeCatalog(Authentication auth, CommandMeta meta) {
        return changeCatalog(auth, meta, 0, "ai:catalog:initialize", "empty-v1", (old, subject) -> Mono.just(Catalog.empty()));
    }

    static Catalog appendConnection(Catalog old, ConnectionDefinition definition) {
        List<ConnectionDefinition> connections = new ArrayList<>(old.connections());
        connections.add(definition);
        return new Catalog(old.capabilities(), old.bindings(), connections, old.rates(), old.legacyGrants(), old.legacyBudgets(),
                old.defaults(), old.disabledConnections(), old.reviewedPlans(), old.disabledModelPlans(), old.disabledConnectionVersions(), old.enabledConnectionVersions());
    }

    static Catalog changeConnectionState(Catalog old, String id, boolean enabled) {
        if (old.connections().stream().noneMatch(connection -> connection.definition().id().equals(id))) {
            throw new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "connection");
        }
        var disabled = new HashSet<>(old.disabledConnections());
        if (enabled) disabled.remove(id);
        else disabled.add(id);
        return new Catalog(old.capabilities(), old.bindings(), old.connections(), old.rates(), old.legacyGrants(), old.legacyBudgets(),
                old.defaults(), disabled, old.reviewedPlans(), old.disabledModelPlans(), old.disabledConnectionVersions(), old.enabledConnectionVersions());
    }

    public Mono<CommandReceipt<CatalogView>> updateDefaultAiPolicy(Authentication auth, CommandMeta meta, long expected,
                                                                  boolean enabled, List<BudgetPreset> rateCaps) {
        var defaults = new Preset(enabled, List.of(), rateCaps);
        return changeCatalog(auth, meta, expected, "ai:default-policy:update", AiCatalogRules.canonical(defaults), (old, subject) -> {
            var allowed = new HashSet<DefinitionRef>();
            old.rates().stream().filter(rate -> rate.toolPerCall() != null).forEach(rate -> allowed.add(rate.definition()));
            old.defaults().budgets().forEach(cap -> allowed.add(cap.rate()));
            if (rateCaps.stream().anyMatch(cap -> !allowed.contains(cap.rate()))) {
                return Mono.error(catalogError(PlatformErrorCodeEnum.INVALID_ARGUMENT));
            }
            return Mono.just(new Catalog(old.capabilities(), old.bindings(), old.connections(), old.rates(), old.legacyGrants(), old.legacyBudgets(),
                    defaults, old.disabledConnections(), old.reviewedPlans(), old.disabledModelPlans(), old.disabledConnectionVersions(), old.enabledConnectionVersions()));
        });
    }

    Mono<Void> requireConnectionOrigin(URI endpoint) {
        return R2dbcModelDispatchEligibility.currentEgress(database, json)
                .filter(policy -> HttpEgressPolicy.allows(policy.origins().stream().map(URI::create).toList(), endpoint))
                .switchIfEmpty(Mono.error(() -> new IllegalArgumentException("Connection origin is not permitted by platform egress policy")))
                .then();
    }

    public Mono<List<String>> connectionOrigins() {
        return R2dbcModelDispatchEligibility.storedEgress(database, json, false).map(EgressPolicyView::origins);
    }

    private Mono<CommandReceipt<CatalogView>> changeCatalog(Authentication auth, CommandMeta meta, long expected, String action, String intent,
                                                            BiFunction<Catalog, String, Mono<Catalog>> change) {
        if (expected < 0) throw new IllegalArgumentException("Invalid catalog version");
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(expected), intent));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor -> {
            var identity = new CommandIdentity(actor.actor().principal().subjectId(), PLATFORM_SCOPE, action, meta.operationKey());
            return requireCatalog(actor.accountName()).then(database.sql("SELECT version FROM arte_ai_control_head WHERE id = 1 FOR UPDATE")
                            .mapValue(Long.class).one().switchIfEmpty(Mono.error(() -> catalogError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE))))
                    .flatMap(locked -> receipts.findCurrent(identity).flatMap(stored -> replayCatalog(stored, digest, meta))
                            .switchIfEmpty(Mono.defer(() -> {
                                if (locked != expected) return Mono.error(catalogError(PlatformErrorCodeEnum.VERSION_CONFLICT));
                                return currentCatalog().flatMap(view ->
                                                change.apply(view.catalog() == null ? Catalog.empty() : view.catalog(), identity.actorSubjectId()))
                                        .flatMap(next -> appendCatalog(identity, digest, expected, next));
                            })));
        }));
    }

    private static Mono<CommandReceipt<CatalogView>> replayCatalog(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!digest.equals(stored.requestDigest())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!CATALOG_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || !(receipt.value() instanceof CatalogView value)
                || value.catalog() == null || value.version() != receipt.resultVersion()) {
            return Mono.error(catalogError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, value,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<CatalogView>> appendCatalog(CommandIdentity identity, String digest, long expected, Catalog catalog) {
        AiCatalogRules.validateCatalog(catalog, catalog.defaults(), infrastructure);
        long version = Math.incrementExact(expected);
        String operation = ids.nextId();
        var accepted = PlatformTimes.businessNow(clock);
        return changed(database.sql("""
                        INSERT INTO arte_ai_control_revision (version, payload, published_by, published_at)
                        VALUES (:version, :payload, :actor, CURRENT_TIMESTAMP(6))
                        """).bind("version", version).bind("payload", json.write(catalog)).bind("actor", identity.actorSubjectId()))
                .then(changed(database.sql("UPDATE arte_ai_control_head SET version = :version WHERE id = 1 AND version = :expected")
                        .bind("version", version).bind("expected", expected)))
                .then(Mono.defer(() -> effects.appendChange(identity, "ai:catalog:published", operation, PlatformTimes.businessNow(clock), version,
                        ids, outbox, Map.of("operationId", operation))))
                .then(Mono.defer(() -> effects.saveApplied(receipts, identity, CATALOG_RESULT, digest, operation, accepted,
                        new CatalogView(version, catalog), version)));
    }

    private static Mono<Void> changed(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> catalogError(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class, failure -> catalogError(PlatformErrorCodeEnum.VERSION_CONFLICT)).then();
    }

    private Mono<CatalogView> currentCatalog() {
        return R2dbcModelDispatchControl.currentCatalog(database, json).map(current ->
                new CatalogView(current.getT1(), current.getT1() == 0 ? null : current.getT2()));
    }

    private Mono<Void> requireCatalog(String account) {
        return operations.permitted(account, CATALOG_OPERATIONS).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "connection"))).then();
    }

    public Mono<EgressPolicyView> egress(Authentication auth) {
        return viewEgress(auth, R2dbcModelDispatchEligibility.storedEgress(database, json, false));
    }

    public Mono<EgressPolicyView> downloadEgress(Authentication auth) {
        return viewEgress(auth, ResultEgress.policy(database, json));
    }

    public record WaitingOrigin(String origin, long tasks, long earliestDeadline) {}

    public Mono<List<WaitingOrigin>> waitingDownloads(Authentication auth) {
        return viewEgress(auth, database.sql("""
                SELECT d.origin, COUNT(*) AS tasks, MIN(t.save_until) AS earliest
                FROM arte_ai_media_delivery d JOIN arte_ai_media_remote_task t USING (invocation_key)
                  JOIN arte_ai_outbox o USING (invocation_key)
                WHERE d.provider_id = 'qwen' AND d.delivery_state = 'WAITING_POLICY' AND t.phase = 'SUCCEEDED'
                  AND t.save_until > TIMESTAMPDIFF(MICROSECOND, '1970-01-01', UTC_TIMESTAMP(3)) DIV 1000
                  AND o.kind = 'DISPATCH' AND o.work_class = 'MEDIA' AND o.delivered = 0 AND o.finished = 0
                GROUP BY d.origin ORDER BY earliest LIMIT 64
                """).map((row, metadata) -> new WaitingOrigin(row.get("origin", String.class),
                row.get("tasks", Long.class), row.get("earliest", Long.class))).all().collectList());
    }

    public record EgressChange(String purpose, String actorId, long timestamp, EgressPolicyView policy) {}

    public Mono<List<EgressChange>> egressHistory(Authentication auth) {
        return viewEgress(auth, database.sql("""
                SELECT command_type, actor_id, receipt FROM arte_platform_command
                 WHERE tenant_id IS NULL AND workspace_id IS NULL AND result_schema = :schema
                   AND command_type IN ('ai:egress:update', 'ai:download-egress:update')
                 ORDER BY JSON_UNQUOTE(JSON_EXTRACT(receipt, '$.receipt.acceptedAt')) DESC, operation_id DESC LIMIT 20
                """).bind("schema", EGRESS_RESULT).map((row, metadata) -> {
            var receipt = json.receipt(row.get("receipt", String.class)).receipt();
            return new EgressChange("ai:egress:update".equals(row.get("command_type", String.class)) ? "API" : "QWEN_DOWNLOAD",
                    row.get("actor_id", String.class), receipt.acceptedAt().toEpochMilli(), (EgressPolicyView) receipt.value());
        }).all().collectList());
    }

    private <T> Mono<T> viewEgress(Authentication auth, Mono<T> query) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                operations.permitted(actor.accountName(), List.of(VIEW_EGRESS, MANAGE_EGRESS)).filter(Boolean::booleanValue)
                        .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)))
                        .then(query)));
    }

    public Mono<CommandReceipt<EgressPolicyView>> updateEgress(Authentication auth, CommandMeta meta, long expected, List<String> origins) {
        return updateEgress(auth, meta, expected, origins, false);
    }

    public Mono<CommandReceipt<EgressPolicyView>> updateDownloadEgress(Authentication auth, CommandMeta meta, long expected, List<String> origins) {
        return updateEgress(auth, meta, expected, origins, true);
    }

    private Mono<CommandReceipt<EgressPolicyView>> updateEgress(Authentication auth, CommandMeta meta, long expected,
                                                                 List<String> origins, boolean download) {
        var canonical = canonicalOrigins(origins);
        if (download && !canonical.stream().map(URI::create).allMatch(ImageGenerationHttp::allowedImage)) {
            throw new IllegalArgumentException("Unsupported DashScope result origin");
        }
        String payload = json.write(canonical);
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(expected), payload));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor -> {
            var identity = new CommandIdentity(actor.actor().principal().subjectId(), PLATFORM_SCOPE, download ? "ai:download-egress:update" : "ai:egress:update", meta.operationKey());
            return requireEgress(actor.accountName()).then(receipts.findCurrent(identity))
                    .flatMap(stored -> replayEgress(stored, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> applyEgress(identity, digest, expected, canonical, payload, download)));
        }));
    }

    private static List<String> canonicalOrigins(List<String> origins) {
        if (origins.size() > 64) {
            throw new IllegalArgumentException("Too many model egress origins");
        }
        var canonical = origins.stream().map(URI::create).map(HttpEgressPolicy::normalizeOrigin).map(URI::toASCIIString).sorted().toList();
        if (new HashSet<>(canonical).size() != canonical.size()) {
            throw new IllegalArgumentException("Duplicate model egress origin");
        }
        return canonical;
    }

    private Mono<Void> requireEgress(String account) {
        return operations.permitted(account, MANAGE_EGRESS).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED))).then();
    }

    private static Mono<CommandReceipt<EgressPolicyView>> replayEgress(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!digest.equals(stored.requestDigest())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!EGRESS_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof EgressPolicyView saved) || saved.version() != receipt.resultVersion()) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, saved,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<EgressPolicyView>> applyEgress(CommandIdentity identity, String digest, long expected,
                                                               List<String> origins, String payload, boolean download) {
        long next = Math.incrementExact(expected);
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return database.sql(download ? """
                        UPDATE arte_ai_result_egress_policy SET payload = :payload, version = :next WHERE provider_id = 'qwen' AND version = :expected
                        """ : """
                        UPDATE arte_ai_model_egress_policy SET payload = :payload, version = :next WHERE id = 1 AND version = :expected
                        """).bind("payload", payload).bind("next", next).bind("expected", expected).fetch().rowsUpdated()
                .filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .then(download ? ResultEgress.wake(database, origins) : Mono.empty())
                .then(Mono.defer(() -> effects.appendChange(identity, download ? "ai:download-egress:updated" : "ai:egress:updated", operation, PlatformTimes.businessNow(clock),
                        next, ids, outbox, Map.of("operationId", operation))))
                .then(Mono.defer(() -> effects.saveApplied(receipts, identity, EGRESS_RESULT, digest, operation, accepted,
                        new EgressPolicyView(next, origins), next)));
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "model-egress");
    }

    private static PlatformException catalogError(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "database-ai");
    }
}
