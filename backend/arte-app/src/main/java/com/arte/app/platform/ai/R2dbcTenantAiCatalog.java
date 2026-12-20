package com.arte.app.platform.ai;

import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.app.platform.ai.AiControlData.ConnectionSettings;
import com.arte.app.platform.ai.AiControlData.Catalog;
import com.arte.app.platform.ai.TenantAiCatalog.Audience;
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

import java.net.URI;
import java.time.Clock;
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
        if (expected < 0) {
            throw new IllegalArgumentException("Invalid tenant catalog version");
        }
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(expected), intent));
        return transactions.required(() -> authorizedSubject(auth, tenantId).flatMap(subject -> {
            var identity = new CommandIdentity(subject, new CommandScope(tenantId, null), "tenant:ai-catalog:" + action, meta.operationKey());
            return receipts.findCurrent(identity).flatMap(stored -> replay(stored, tenantId, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> currentOrEmpty(tenantId).flatMap(current -> {
                        if (current.version() != expected) {
                            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                        }
                        return update.apply(current.state(), subject).flatMap(next -> publish(identity, digest, current, next));
                    })));
        }));
    }

    private Mono<View> currentOrEmpty(String tenantId) {
        return current(database, json, tenantId).defaultIfEmpty(new View(tenantId, 0, State.empty()));
    }

    // 结算使用原租户不可变修订，允许已停用的费率，禁止借用其他租户的同名版本。
    static Mono<com.arte.ai.pojo.control.ControlConfiguration.Rate> historicalRate(
            DatabaseClient database, PlatformJson json, String tenantId, DefinitionRef reference) {
        reference.requireType("rate");
        var missing = new com.arte.ai.application.support.AdmissionException(com.arte.core.enums.ResultCodeEnum.AI_RATE_MISMATCH);
        if (tenantId == null || !reference.version().endsWith(TenantAiCatalog.versionSuffix(tenantId))) {
            return Mono.error(missing);
        }
        return database.sql("""
                SELECT payload FROM arte_ai_tenant_catalog_revision
                WHERE tenant_id = :tenant AND JSON_CONTAINS(payload,
                    JSON_OBJECT('definition', JSON_OBJECT('id', :id, 'version', :version)), '$.catalog.rates')
                ORDER BY version DESC LIMIT 1
                """).bind("tenant", tenantId).bind("id", reference.id()).bind("version", reference.version())
                .mapValue(String.class).one()
                .flatMap(payload -> Mono.justOrEmpty(json.read(payload, State.class).catalog().rates().stream()
                        .filter(rate -> reference.equals(rate.definition())).findFirst()))
                .switchIfEmpty(Mono.error(missing));
    }

    static Mono<View> current(DatabaseClient database, PlatformJson json, String tenantId) {
        return database.sql("""
                        SELECT h.version, r.payload FROM arte_ai_tenant_catalog_head h
                        JOIN arte_ai_tenant_catalog_revision r ON r.tenant_id = h.tenant_id AND r.version = h.version
                        WHERE h.tenant_id = :tenant FOR SHARE OF h
                        """).bind("tenant", tenantId)
                .map((row, metadata) -> new View(tenantId, row.get("version", Long.class),
                        json.read(row.get("payload", String.class), State.class))).one();
    }

    record WorkspaceCatalog(long version, Catalog catalog) {
    }

    static Mono<WorkspaceCatalog> forWorkspace(DatabaseClient database, PlatformJson json, Scope scope) {
        return current(database, json, scope.tenantId())
                .map(view -> new WorkspaceCatalog(view.version(), view.state().forWorkspace(scope.workspaceId())))
                .defaultIfEmpty(new WorkspaceCatalog(0, Catalog.empty()));
    }

    static Mono<AiControlData.Catalog> forRelease(DatabaseClient database, PlatformJson json, Scope scope, DefinitionRef planRef) {
        if (!planRef.version().endsWith(TenantAiCatalog.versionSuffix(scope.tenantId()))) {
            return Mono.empty();
        }
        return current(database, json, scope.tenantId()).filter(view -> view.state().allows(planRef, scope.workspaceId()))
                .map(view -> view.state().catalog());
    }

    private Mono<CommandReceipt<View>> publish(CommandIdentity identity, String digest, View previous, State next) {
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
                        UPDATE arte_ai_tenant_catalog_head SET version = :version
                        WHERE tenant_id = :tenant AND version = :expected
                        """).bind("expected", expected);
        return changed(revision).then(changed(head.bind("tenant", tenantId).bind("version", version)))
                .then(Mono.defer(() -> effects.appendChange(identity, identity.commandType(), operation, accepted, version,
                        ids, outbox, Map.of("operationId", operation))))
                .then(Mono.defer(() -> effects.saveApplied(receipts, identity, RESULT_SCHEMA, digest, operation, accepted,
                        new View(tenantId, version, next), version)));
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
