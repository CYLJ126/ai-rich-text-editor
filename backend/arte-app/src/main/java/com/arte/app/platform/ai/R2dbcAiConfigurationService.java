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
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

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
                operations.current(actor.accountName()).flatMap(allowed -> R2dbcLegacyModelRetirement.read(database, false).map(state -> {
                    boolean catalog = CATALOG_OPERATIONS.stream().anyMatch(allowed::contains);
                    boolean egress = allowed.contains(MANAGE_EGRESS);
                    boolean manageLegacy = catalog && !state.retired();
                    return new ConfigurationCapabilities(true, manageLegacy, manageLegacy, catalog, egress, egress || allowed.contains(VIEW_EGRESS));
                }))));
    }

    public Mono<CatalogView> catalog(Authentication auth) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireCatalog(actor.accountName()).then(currentCatalog())));
    }

    public Mono<Tuple2<CatalogView, List<String>>> connections(Authentication auth) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireCatalog(actor.accountName()).then(currentCatalog()).flatMap(catalog ->
                        connectionOrigins().map(origins -> Tuples.of(catalog, origins)))));
    }

    public List<ModelRouteKey> generationRoutes() {
        return AiCatalogRules.generationRoutes(gateways.getIfAvailable());
    }

    public Mono<CommandReceipt<CatalogView>> initializeCatalog(Authentication auth, CommandMeta meta) {
        return changeCatalog(auth, meta, 0, "ai:catalog:initialize", "empty-v1", (old, subject) -> Mono.just(Catalog.empty()));
    }

    public Mono<CommandReceipt<CatalogView>> publishConnection(Authentication auth, CommandMeta meta, long expected, ConnectionSettings settings) {
        return changeCatalog(auth, meta, expected, "ai:connection:publish", settings.toString(), (old, subject) ->
                requireConnectionOrigin(settings.endpoint()).then(Mono.fromSupplier(() -> {
                    return appendConnection(old, settings.define(expected, generationRoutes()));
                })));
    }

    static Catalog appendConnection(Catalog old, ConnectionDefinition definition) {
        List<ConnectionDefinition> connections = new ArrayList<>(old.connections());
        connections.add(definition);
        return new Catalog(old.capabilities(), old.bindings(), connections, old.rates(), old.legacyGrants(), old.legacyBudgets(),
                old.defaults(), old.disabledConnections(), old.reviewedPlans(), old.disabledModelPlans(), old.disabledConnectionVersions(), old.enabledConnectionVersions());
    }

    public Mono<CommandReceipt<CatalogView>> setConnectionEnabled(Authentication auth, CommandMeta meta, long expected, String id, boolean enabled) {
        PlatformChecks.id(id, "connectionId");
        return changeCatalog(auth, meta, expected, "ai:connection:state", id + ":" + enabled, (old, subject) ->
                Mono.fromSupplier(() -> changeConnectionState(old, id, enabled)));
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

    public Mono<CommandReceipt<CatalogView>> setConnectionVersionEnabled(Authentication auth, CommandMeta meta, long expected,
                                                                         DefinitionRef reference, boolean enabled) {
        reference.requireType("connection");
        return changeCatalog(auth, meta, expected, "ai:connection:version-state", reference + ":" + enabled,
                (old, subject) -> Mono.fromSupplier(() -> AiCatalogRules.withConnectionVersionState(old, reference, enabled)));
    }

    public Mono<CommandReceipt<CatalogView>> publishModelPlan(Authentication auth, CommandMeta meta, long expected, ReviewedModelSettings settings) {
        return publishModelPlan(auth, meta, expected, settings, false);
    }

    public Mono<CommandReceipt<CatalogView>> publishModelPlan(Authentication auth, CommandMeta meta, long expected,
                                                              ReviewedModelSettings settings, boolean retireOtherVersions) {
        var intent = AiCatalogRules.modelPlanPublishIntent(json, settings, retireOtherVersions);
        return changeCatalog(auth, meta, expected, "ai:model-plan:publish", intent, (old, subject) -> {
            var connection = AiCatalogRules.reviewedConnection(old, settings);
            return requireConnectionOrigin(connection.endpoint()).then(Mono.fromSupplier(() ->
                    AiCatalogRules.appendReviewedPlan(old, expected, settings, connection, subject,
                            PlatformTimes.businessNow(clock), gateways.getIfAvailable(), retireOtherVersions)));
        });
    }

    public Mono<CommandReceipt<CatalogView>> setModelPlanEnabled(Authentication auth, CommandMeta meta, long expected,
                                                                 DefinitionRef planRef, boolean enabled) {
        planRef.requireType("model-plan");
        return changeCatalog(auth, meta, expected, "ai:model-plan:state", AiCatalogRules.modelPlanStateIntent(planRef, enabled),
                (old, subject) -> Mono.fromSupplier(() -> AiCatalogRules.changeModelPlanState(old, planRef, enabled)));
    }

    public Mono<CommandReceipt<CatalogView>> updateDefaultAiPolicy(Authentication auth, CommandMeta meta, long expected,
                                                                  boolean enabled, List<BudgetPreset> rateCaps) {
        var defaults = new Preset(enabled, List.of(), rateCaps);
        return changeCatalog(auth, meta, expected, "ai:default-policy:update", AiCatalogRules.canonical(defaults), (old, subject) ->
                Mono.just(new Catalog(old.capabilities(), old.bindings(), old.connections(), old.rates(), old.legacyGrants(), old.legacyBudgets(),
                        defaults, old.disabledConnections(), old.reviewedPlans(), old.disabledModelPlans(), old.disabledConnectionVersions(), old.enabledConnectionVersions())));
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
                    .flatMap(locked -> requireLegacyCatalogWrite(action).then(receipts.findCurrent(identity)).flatMap(stored -> replayCatalog(stored, digest, meta))
                            .switchIfEmpty(Mono.defer(() -> {
                                if (locked != expected) return Mono.error(catalogError(PlatformErrorCodeEnum.VERSION_CONFLICT));
                                return currentCatalog().flatMap(view ->
                                                change.apply(view.catalog() == null ? Catalog.empty() : view.catalog(), identity.actorSubjectId()))
                                        .flatMap(next -> appendCatalog(identity, digest, expected, next));
                            })));
        }));
    }

    private Mono<Void> requireLegacyCatalogWrite(String action) {
        if (!action.startsWith("ai:connection:") && !action.startsWith("ai:model-plan:")) return Mono.empty();
        return R2dbcLegacyModelRetirement.read(database, true).filter(state -> !state.retired())
                .switchIfEmpty(Mono.error(() -> catalogError(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED))).then();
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
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                operations.permitted(actor.accountName(), List.of(VIEW_EGRESS, MANAGE_EGRESS)).filter(Boolean::booleanValue)
                        .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)))
                        .then(R2dbcModelDispatchEligibility.storedEgress(database, json, false))));
    }

    public Mono<CommandReceipt<EgressPolicyView>> updateEgress(Authentication auth, CommandMeta meta, long expected, List<String> origins) {
        var canonical = canonicalOrigins(origins);
        String payload = json.write(canonical);
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(expected), payload));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor -> {
            var identity = new CommandIdentity(actor.actor().principal().subjectId(), PLATFORM_SCOPE, "ai:egress:update", meta.operationKey());
            return requireEgress(actor.accountName()).then(receipts.findCurrent(identity))
                    .flatMap(stored -> replayEgress(stored, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> applyEgress(identity, digest, expected, canonical, payload)));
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
                                                               List<String> origins, String payload) {
        long next = Math.incrementExact(expected);
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return database.sql("""
                        UPDATE arte_ai_model_egress_policy SET payload = :payload, version = :next WHERE id = 1 AND version = :expected
                        """).bind("payload", payload).bind("next", next).bind("expected", expected).fetch().rowsUpdated()
                .filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .then(Mono.defer(() -> effects.appendChange(identity, "ai:egress:updated", operation, PlatformTimes.businessNow(clock),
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
