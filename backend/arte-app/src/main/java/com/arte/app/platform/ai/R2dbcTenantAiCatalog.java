package com.arte.app.platform.ai;

import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.control.RateDefinition;
import com.arte.ai.pojo.model.ReviewedModelPlan;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.app.platform.ai.AiControlData.ConnectionSettings;
import com.arte.app.platform.ai.AiControlData.Catalog;
import com.arte.app.platform.ai.TenantAiCatalog.Audience;
import com.arte.app.platform.ai.TenantAiCatalog.LegacySource;
import com.arte.app.platform.ai.TenantAiCatalog.PlanAudience;
import com.arte.app.platform.ai.TenantAiCatalog.State;
import com.arte.app.platform.ai.TenantAiCatalog.View;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static com.arte.core.constant.platform.PlatformActions.TENANT_AI_CATALOG_MANAGE;

/** Authoritative tenant catalog commands. The tenant row serializes writes and membership changes. */
@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcTenantAiCatalog {
    public static final String RESULT_SCHEMA = "tenant:ai-catalog:view:v1";

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcResourceAcl effects;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final PlatformJson json;
    private final Clock clock;
    private final AiProperties infrastructure;
    private final ObjectProvider<ModelGateway> gateways;
    private final R2dbcAiConfigurationService platform;

    public R2dbcTenantAiCatalog(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                R2dbcCommandReceiptStore receipts, PublicOutboxStore outbox,
                                PlatformIdGenerator ids, PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock,
                                AiProperties infrastructure, ObjectProvider<ModelGateway> gateways, R2dbcAiConfigurationService platform) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.receipts = receipts;
        this.effects = new R2dbcResourceAcl(database, json, clock);
        this.outbox = outbox;
        this.ids = ids;
        this.json = json;
        this.clock = clock;
        this.infrastructure = infrastructure;
        this.gateways = gateways;
        this.platform = platform;
    }

    public Mono<View> get(Authentication auth, String tenantId) {
        return transactions.required(() -> authorizedSubject(auth, tenantId).then(Mono.defer(() -> currentOrEmpty(tenantId))));
    }

    public Mono<List<WorkspaceOption>> workspaces(Authentication auth, String tenantId) {
        return transactions.required(() -> authorizedSubject(auth, tenantId).thenMany(database.sql("""
                        SELECT id, name FROM arte_platform_workspace
                        WHERE tenant_id = :tenant AND state = 0 ORDER BY name, id
                        """).bind("tenant", tenantId)
                .map((row, metadata) -> new WorkspaceOption(row.get("id", String.class), row.get("name", String.class))).all())
                .collectList());
    }

    public record WorkspaceOption(String id, String name) {
    }

    public Mono<List<String>> allowedConnectionOrigins(View view) {
        return platform.connectionOrigins().map(origins -> origins.stream()
                .filter(origin -> view.state().catalog().connections().stream().anyMatch(connection ->
                        HttpEgressPolicy.allows(List.of(URI.create(origin)), connection.endpoint())))
                .toList());
    }

    public Mono<CommandReceipt<View>> publishConnection(Authentication auth, String tenantId, CommandMeta meta,
                                                          long expected, ConnectionSettings settings) {
        return change(auth, tenantId, meta, expected, "connection:publish", json.write(settings), (old, subject) ->
                platform.requireConnectionOrigin(settings.endpoint()).then(Mono.fromSupplier(() ->
                        old.withCatalog(R2dbcAiConfigurationService.appendConnection(old.catalog(),
                                settings.define(expected, platform.generationRoutes(), TenantAiCatalog.versionSuffix(tenantId)))))));
    }

    public Mono<CommandReceipt<View>> setConnectionEnabled(Authentication auth, String tenantId, CommandMeta meta,
                                                             long expected, String id, boolean enabled) {
        PlatformChecks.id(id, "connectionId");
        return change(auth, tenantId, meta, expected, "connection:state", json.write(List.of(id, enabled)), (old, subject) ->
                Mono.fromSupplier(() -> old.withCatalog(R2dbcAiConfigurationService.changeConnectionState(old.catalog(), id, enabled))));
    }

    public Mono<CommandReceipt<View>> setConnectionVersionEnabled(Authentication auth, String tenantId, CommandMeta meta,
                                                                    long expected, DefinitionRef reference, boolean enabled) {
        return change(auth, tenantId, meta, expected, "connection:version-state", json.write(List.of(reference, enabled)), (old, subject) ->
                Mono.fromSupplier(() -> old.withCatalog(AiCatalogRules.withConnectionVersionState(old.catalog(),
                        reference.requireType("connection"), enabled))));
    }

    public Mono<CommandReceipt<View>> publishModelPlan(Authentication auth, String tenantId, CommandMeta meta,
                                                         long expected, ReviewedModelSettings settings, boolean retireOtherVersions,
                                                         Audience audience) {
        return change(auth, tenantId, meta, expected, "plan:publish", json.write(List.of(settings, retireOtherVersions, audience)), (old, subject) -> {
            var connection = AiCatalogRules.reviewedConnection(old.catalog(), settings);
            return verifyWorkspaceAudience(tenantId, audience).then(platform.requireConnectionOrigin(connection.endpoint()))
                    .then(Mono.fromSupplier(() -> {
                        var next = AiCatalogRules.appendReviewedPlan(old.catalog(), expected, settings, connection, subject,
                                PlatformTimes.businessNow(clock), gateways.getIfAvailable(), retireOtherVersions, TenantAiCatalog.versionSuffix(tenantId));
                        return old.withAudience(next, next.reviewedPlans().getLast().planRef(), audience);
                    }));
        });
    }

    public Mono<CommandReceipt<View>> setModelPlanEnabled(Authentication auth, String tenantId, CommandMeta meta,
                                                            long expected, DefinitionRef planRef, boolean enabled) {
        return change(auth, tenantId, meta, expected, "plan:state", json.write(List.of(planRef, enabled)), (old, subject) ->
                Mono.fromSupplier(() -> old.withCatalog(AiCatalogRules.changeModelPlanState(old.catalog(),
                        planRef.requireType("model-plan"), enabled))));
    }

    public Mono<CommandReceipt<View>> setModelPlanAudience(Authentication auth, String tenantId, CommandMeta meta,
                                                             long expected, DefinitionRef planRef, Audience audience) {
        return change(auth, tenantId, meta, expected, "plan:audience", json.write(List.of(planRef, audience)), (old, subject) -> {
            if (old.audiences().stream().noneMatch(entry -> entry.planRef().equals(planRef))) {
                return Mono.error(error(PlatformErrorCodeEnum.NOT_FOUND));
            }
            return verifyWorkspaceAudience(tenantId, audience).thenReturn(old.withAudience(old.catalog(), planRef, audience));
        });
    }

    public Mono<CommandReceipt<View>> activateAdoption(Authentication auth, String tenantId, CommandMeta meta,
                                                        long expected, String approvalReference) {
        PlatformChecks.id(approvalReference, "approvalReference");
        return change(auth, tenantId, meta, expected, "activate-adoption", approvalReference, (old, subject) ->
                old.catalog().adoptableModelPlans().isEmpty() ? Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT)) : Mono.just(old),
                true);
    }

    public Mono<CommandReceipt<View>> importLegacyPlan(Authentication auth, CommandMeta meta, Scope scope, long expected,
            DefinitionRef sourceBinding, String connectionId, String planId, boolean continueRate, String approvalReference,
            R2dbcModelAclOperations models) {
        sourceBinding.requireType("binding");
        PlatformChecks.id(approvalReference, "approvalReference");
        var intent = json.write(List.of(scope, sourceBinding, connectionId, planId, continueRate, approvalReference));
        return change(auth, scope.tenantId(), meta, expected, "import-legacy-plan", intent, (old, subject) ->
                new R2dbcWorkspaceAiConfigurationStore(database, json).read(scope, true).flatMap(settings -> {
                    if (settings.configuration() == null || !settings.configuration().enabled()) {
                        return Mono.error(error(PlatformErrorCodeEnum.NOT_FOUND));
                    }
                    var selected = settings.configuration().models().stream().filter(model -> model.binding().equals(sourceBinding))
                            .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.NOT_FOUND));
                    return models.scopePublications(scope).flatMap(releases -> {
                        var release = releases.stream().filter(candidate -> candidate.binding().equals(sourceBinding)
                                && candidate.resource().resourceId().equals(selected.resourceId()) && !TenantAiCatalog.tenantPlan(candidate.planRef()))
                                .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.NOT_FOUND));
                        return models.lockedPublicationVersion(release).flatMap(version -> R2dbcModelDispatchControl.currentCatalog(database, json)
                                .flatMap(legacy -> {
                                    var prior = legacy.getT2().reviewedPlans().stream().filter(plan -> plan.planRef().equals(release.planRef()))
                                            .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                                    var link = legacy.getT2().connections().stream().filter(item -> item.definition().equals(prior.connection()))
                                            .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                                    var rate = legacy.getT2().rates().stream().filter(item -> item.definition().equals(prior.rate()))
                                            .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                                    if (legacy.getT2().connectionDisabled(link) || !version.publication().rate().equals(asRateDefinition(rate))
                                            || !release.template().equals(prior.connection())
                                            || !release.planDigest().equals(com.arte.ai.application.model.ReviewedModelPlanChecks.digest(prior))
                                            || !release.templateDigest().equals(ReviewedModelConnectionTemplates.templateDigest(legacy.getT2().effectiveConnection(link)))) {
                                        return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
                                    }
                                    var connectionSettings = new ConnectionSettings(connectionId, link.providerId(), link.endpoint(),
                                            link.connectTimeout().toSeconds(), link.responseTimeout().toSeconds(), link.maxResponseBytes(), link.protocol());
                                    return platform.requireConnectionOrigin(link.endpoint()).then(Mono.fromSupplier(() -> {
                                        var suffix = TenantAiCatalog.versionSuffix(scope.tenantId());
                                        var newConnection = connectionSettings.define(expected, platform.generationRoutes(), suffix);
                                        var staged = R2dbcAiConfigurationService.appendConnection(old.catalog(), newConnection);
                                        var review = new ReviewedModelSettings(planId, newConnection.definition(), prior.remoteModel(),
                                                prior.contextWindowTokens(), rate.currency().getCurrencyCode(),
                                                rate.inputPerMillion() == null ? null : rate.inputPerMillion().amount().toPlainString(),
                                                rate.outputPerMillion() == null ? null : rate.outputPerMillion().amount().toPlainString(),
                                                prior.features().contains(com.arte.ai.pojo.control.CapabilityDescriptor.Feature.USAGE_REPORTING),
                                                prior.features().contains(com.arte.ai.pojo.control.CapabilityDescriptor.Feature.TOOL_CALLS),
                                                prior.features().contains(com.arte.ai.pojo.control.CapabilityDescriptor.Feature.THINKING), rate.image());
                                        var next = AiCatalogRules.appendReviewedPlan(staged, expected, review, newConnection, subject,
                                                PlatformTimes.businessNow(clock), gateways.getIfAvailable(), false, suffix);
                                        if (continueRate) next = inheritRate(staged, next, rate);
                                        var plan = next.reviewedPlans().getLast();
                                        var source = new LegacySource(scope.workspaceId(), sourceBinding, prior.planRef(),
                                                link.definition(), rate.definition(), continueRate, approvalReference);
                                        return old.withAudience(next, new PlanAudience(plan.planRef(), new Audience(false, List.of(scope.workspaceId())), source));
                                    }));
                                }));
                    });
                }));
    }

    private static RateDefinition asRateDefinition(ControlConfiguration.Rate rate) {
        return new RateDefinition(rate.definition(), rate.inputPerMillion(), rate.outputPerMillion(), rate.toolPerCall(), rate.image());
    }

    private static Catalog inheritRate(Catalog before, Catalog next, ControlConfiguration.Rate rate) {
        var plans = new ArrayList<>(next.reviewedPlans());
        var plan = plans.removeLast();
        plans.add(new ReviewedModelPlan(plan.planRef(), plan.displayName(), plan.connection(), plan.remoteModel(), plan.features(),
                plan.contextWindowTokens(), rate.definition(), plan.publishedAt(), plan.publishedBy(), plan.catalogRevision(), plan.image()));
        var rates = new ArrayList<>(before.rates());
        if (rates.stream().noneMatch(existing -> existing.definition().equals(rate.definition()))) rates.add(rate);
        return new Catalog(next.capabilities(), next.bindings(), next.connections(), rates, next.legacyGrants(), next.legacyBudgets(),
                next.defaults(), next.disabledConnections(), plans, next.disabledModelPlans(), next.disabledConnectionVersions(), next.enabledConnectionVersions());
    }

    private Mono<Void> verifyWorkspaceAudience(String tenantId, Audience audience) {
        if (audience.workspaceIds().isEmpty()) {
            return Mono.empty();
        }
        return database.sql("""
                        SELECT COUNT(*) FROM arte_platform_workspace WHERE tenant_id = :tenant AND state = 0 AND id IN (:ids)
                        """).bind("tenant", tenantId).bind("ids", audience.workspaceIds())
                .mapValue(Long.class).one().filter(count -> count == audience.workspaceIds().size())
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND))).then();
    }

    private Mono<String> authorizedSubject(Authentication auth, String tenantId) {
        PlatformChecks.id(tenantId, "tenantId");
        return identities.requireCurrentActor(auth).flatMap(actor -> {
            var principal = actor.actor().principal();
            return access.currentTenantSnapshot(principal, tenantId)
                    .filter(snapshot -> DefaultRolePermissions.tenant(TENANT_AI_CATALOG_MANAGE, snapshot) == AccessReasonEnum.ALLOWED)
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)))
                    .thenReturn(principal.subjectId());
        });
    }

    private Mono<CommandReceipt<View>> change(Authentication auth, String tenantId, CommandMeta meta, long expected,
                                                String action, String intent, BiFunction<State, String, Mono<State>> update) {
        return change(auth, tenantId, meta, expected, action, intent, update, false);
    }

    private Mono<CommandReceipt<View>> change(Authentication auth, String tenantId, CommandMeta meta, long expected,
                                                String action, String intent, BiFunction<State, String, Mono<State>> update, boolean activateAdoption) {
        if (expected < 0) {
            throw new IllegalArgumentException("Invalid tenant catalog version");
        }
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(expected), intent));
        return transactions.required(() -> authorizedSubject(auth, tenantId).flatMap(subject -> {
            var identity = new CommandIdentity(subject, new CommandScope(tenantId, null), "tenant:ai-catalog:" + action, meta.operationKey());
            return receipts.findCurrent(identity).flatMap(stored -> replay(stored, tenantId, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> currentOrEmpty(tenantId).flatMap(current -> {
                        if (current.version() != expected || activateAdoption && current.adoptionEnabled()) {
                            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                        }
                        return update.apply(current.state(), subject).flatMap(next -> publish(identity, digest, current, next, activateAdoption));
                    })));
        }));
    }

    private Mono<View> currentOrEmpty(String tenantId) {
        return current(database, json, tenantId).defaultIfEmpty(new View(tenantId, 0, State.empty(), false));
    }

    static Mono<View> current(DatabaseClient database, PlatformJson json, String tenantId) {
        return database.sql("""
                        SELECT h.version, r.payload, h.adoption_enabled FROM arte_ai_tenant_catalog_head h
                        JOIN arte_ai_tenant_catalog_revision r ON r.tenant_id = h.tenant_id AND r.version = h.version
                        WHERE h.tenant_id = :tenant FOR SHARE OF h
                        """).bind("tenant", tenantId)
                .map((row, metadata) -> new View(tenantId, row.get("version", Long.class),
                        json.read(row.get("payload", String.class), State.class), Boolean.TRUE.equals(row.get("adoption_enabled", Boolean.class)))).one();
    }

    record Adoption(long version, AiControlData.Catalog catalog, boolean tenantOwned) {
    }

    static Mono<Adoption> forAdoption(DatabaseClient database, PlatformJson json, Scope scope) {
        return current(database, json, scope.tenantId()).filter(View::adoptionEnabled)
                .map(view -> new Adoption(view.version(), view.state().forWorkspace(scope.workspaceId()), true))
                .switchIfEmpty(Mono.defer(() -> R2dbcLegacyModelRetirement.read(database, true).flatMap(state -> state.retired()
                        ? Mono.just(new Adoption(0, Catalog.empty(), true))
                        : R2dbcModelDispatchControl.currentCatalog(database, json)
                                .map(legacy -> new Adoption(legacy.getT1(), legacy.getT2(), false)))));
    }

    static Mono<AiControlData.Catalog> forRelease(DatabaseClient database, PlatformJson json, Scope scope, DefinitionRef planRef) {
        if (!TenantAiCatalog.tenantPlan(planRef)) {
            return R2dbcModelDispatchControl.currentCatalog(database, json)
                    .filter(current -> current.getT1() > 0).map(Tuple2::getT2);
        }
        if (!planRef.version().endsWith(TenantAiCatalog.versionSuffix(scope.tenantId()))) {
            return Mono.empty();
        }
        return current(database, json, scope.tenantId()).filter(view -> view.state().allows(planRef, scope.workspaceId()))
                .map(view -> view.state().catalog());
    }

    private Mono<CommandReceipt<View>> publish(CommandIdentity identity, String digest, View previous, State next, boolean activateAdoption) {
        AiCatalogRules.validateCatalog(next.catalog(), next.catalog().defaults(), infrastructure);
        long expected = previous.version();
        long version = Math.incrementExact(expected);
        String operation = ids.nextId();
        String tenantId = identity.scope().tenantId();
        var accepted = PlatformTimes.businessNow(clock);
        var revision = database.sql("""
                        INSERT INTO arte_ai_tenant_catalog_revision (tenant_id, version, payload, published_by, published_at)
                        VALUES (:tenant, :version, :payload, :subject, UTC_TIMESTAMP(6))
                        """).bind("tenant", tenantId).bind("version", version).bind("payload", json.write(next))
                .bind("subject", identity.actorSubjectId());
        var head = expected == 0 ? database.sql("""
                        INSERT INTO arte_ai_tenant_catalog_head (tenant_id, version) VALUES (:tenant, :version)
                        """) : database.sql("""
                        UPDATE arte_ai_tenant_catalog_head SET version = :version, adoption_enabled = adoption_enabled OR :activate
                        WHERE tenant_id = :tenant AND version = :expected
                        """).bind("expected", expected).bind("activate", activateAdoption);
        return changed(revision).then(changed(head.bind("tenant", tenantId).bind("version", version)))
                .then(Mono.defer(() -> effects.appendChange(identity, identity.commandType(), operation, accepted, version,
                        ids, outbox, Map.of("operationId", operation))))
                .then(Mono.defer(() -> effects.saveApplied(receipts, identity, RESULT_SCHEMA, digest, operation, accepted,
                        new View(tenantId, version, next, previous.adoptionEnabled() || activateAdoption), version)));
    }

    private static Mono<Void> changed(DatabaseClient.GenericExecuteSpec query) {
        return query.fetch().rowsUpdated().filter(count -> count == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT))).then();
    }

    private static Mono<CommandReceipt<View>> replay(StoredCommandReceipt stored, String tenantId, String digest, CommandMeta meta) {
        if (!digest.equals(stored.requestDigest())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var saved = stored.receipt();
        if (!RESULT_SCHEMA.equals(stored.resultSchema()) || !(saved.value() instanceof View view)
                || !tenantId.equals(view.tenantId()) || saved.resultVersion() != view.version() || saved.status() != CommandStatusEnum.APPLIED) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(saved.operationId(), saved.status(), CommandDeliveryEnum.REPLAYED, view,
                saved.resultVersion(), saved.acceptedAt(), saved.completedAt()));
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "tenant-ai-catalog");
    }
}
