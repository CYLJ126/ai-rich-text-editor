package com.arte.app.platform.ai;

import com.arte.ai.pojo.model.ModelDrafts;
import com.arte.ai.pojo.model.ModelPublications;
import com.arte.ai.pojo.model.ModelResource;
import com.arte.ai.pojo.model.ModelSelection;
import com.arte.app.platform.ai.AiControlData.WorkspaceConfiguration;
import com.arte.app.platform.ai.R2dbcWorkspaceAiConfigurationStore.ConfigurationState;
import com.arte.app.platform.ai.WorkspaceModelCutover.*;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import static com.arte.app.platform.ai.R2dbcWorkspaceAiGovernance.writeOne;
import static com.arte.core.constant.platform.PlatformActions.TENANT_AI_CATALOG_MANAGE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_POLICY_WRITE;
import static com.arte.core.constant.platform.PlatformActions.MODEL_USE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_AI_USE;

@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcWorkspaceModelCutover {
    public static final String RESULT_SCHEMA = "workspace:ai:cutover:v1";

    private final DatabaseClient database;
    private final PlatformJson json;
    private final Clock clock;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcModelAclOperations models;
    private final R2dbcWorkspaceAiConfigurationStore settings;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcResourceAcl effects;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;

    public R2dbcWorkspaceModelCutover(DatabaseClient database, PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock,
            PublicTransactionRunner transactions, R2dbcRbacIdentityService identities, R2dbcModelAclOperations models,
            R2dbcCommandReceiptStore receipts, PublicOutboxStore outbox, PlatformIdGenerator ids) {
        this.database = database;
        this.json = json;
        this.clock = clock;
        this.transactions = transactions;
        this.identities = identities;
        this.models = models;
        this.receipts = receipts;
        this.outbox = outbox;
        this.ids = ids;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.settings = new R2dbcWorkspaceAiConfigurationStore(database, json);
        this.effects = new R2dbcResourceAcl(database, json, clock);
    }

    public Mono<View> get(Authentication auth, Scope scope) {
        return transactions.required(() -> authorize(auth, scope).then(current(database, json, scope)));
    }

    public Mono<Preview> preview(Authentication auth, Plan plan) {
        return transactions.required(() -> authorize(auth, plan.scope()).flatMap(snapshot -> inspect(snapshot, plan)));
    }

    public Mono<CommandReceipt<View>> freeze(Authentication auth, CommandMeta meta, Plan plan) {
        return command(auth, meta, plan.scope(), "freeze", json.write(plan), snapshot ->
                current(database, json, plan.scope()).singleOptional().flatMap(existing -> {
                    if (existing.map(View::version).orElse(0L) != plan.expectedVersion()
                            || existing.filter(view -> view.state() != State.ROLLED_BACK).isPresent()) {
                        return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                    }
                    return inspect(snapshot, plan).flatMap(preview -> preview.inFlight() || preview.accessChanges().stream().anyMatch(AccessDelta::differs)
                            ? Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT))
                            : Mono.just(new View(plan, State.FROZEN, Math.incrementExact(plan.expectedVersion()), preview.before(), preview.after(),
                                    plan.workspaceVersion(), plan.configurationVersion())));
                }));
    }

    public Mono<CommandReceipt<View>> finish(Authentication auth, CommandMeta meta, Scope scope, long expected, boolean rollback) {
        return command(auth, meta, scope, rollback ? "rollback" : "switch", Long.toString(expected), snapshot ->
                current(database, json, scope).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                        .flatMap(view -> finish(snapshot, view, expected, rollback)));
    }

    public Mono<CommandReceipt<View>> retire(Authentication auth, CommandMeta meta, Scope scope, long expected) {
        return command(auth, meta, scope, "retire", Long.toString(expected), snapshot ->
                current(database, json, scope).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                        .flatMap(view -> retire(snapshot, view, expected)));
    }

    private Mono<View> retire(WorkspaceSnapshot snapshot, View view, long expected) {
        if (view.version() != expected || view.state() != State.SWITCHED) {
            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        }
        var scope = view.plan().scope();
        return settings.read(scope, true).flatMap(current -> {
            if (current.configuration() == null) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
            return models.scopePublications(scope).flatMap(releases -> {
                if (current.configuration().models().stream().map(selection -> selected(releases, selection))
                        .anyMatch(release -> !TenantAiCatalog.tenantPlan(release.planRef()))) {
                    return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
                }
                return hasInFlight(scope, view.plan().sources()).flatMap(busy -> busy
                        ? Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT))
                        : Mono.just(new View(view.plan(), State.RETIRED, Math.incrementExact(expected), view.before(), view.after(),
                                snapshot.workspace().version(), current.configuration().version())));
            });
        });
    }

    private Mono<Preview> inspect(WorkspaceSnapshot snapshot, Plan plan) {
        return settings.read(plan.scope(), true).flatMap(current -> settings.tenantCaps(plan.scope()).flatMap(caps -> {
            requireVersions(snapshot, current, plan.workspaceVersion(), plan.configurationVersion(), plan.ruleVersion(), plan.capVersion(), caps.version());
            if (!current.configuration().enabled()) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
            var before = current.configuration().models();
            var after = plan.replace(before);
            // Validate duplicate target resources and selection capacity before freezing.
            new WorkspaceConfiguration(plan.scope(), true, after, current.configuration().templateVersion(), current.configuration().version());
            return R2dbcTenantAiCatalog.current(database, json, plan.scope().tenantId()).filter(TenantAiCatalog.View::adoptionEnabled)
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)))
                    .then(validTargets(snapshot, plan, current))
                    .flatMap(changes -> hasInFlight(plan.scope(), plan.sources()).map(busy -> new Preview(plan, before, after, busy, changes)));
        }));
    }

    private Mono<View> finish(WorkspaceSnapshot snapshot, View view, long expected, boolean rollback) {
        var plan = view.plan();
        var scope = plan.scope();
        if (view.version() != expected || view.state() == State.ROLLED_BACK || view.state() == State.RETIRED
                || !rollback && view.state() != State.FROZEN) {
            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        }
        if (rollback && view.state() == State.FROZEN) {
            return Mono.just(new View(plan, State.ROLLED_BACK, Math.incrementExact(expected), view.before(), view.after(),
                    view.workspaceVersion(), view.configurationVersion()));
        }
        return R2dbcLegacyModelRetirement.read(database, true).filter(state -> !state.retired())
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)))
                .then(settings.read(scope, true)).flatMap(current -> settings.tenantCaps(scope).flatMap(caps -> {
            requireVersions(snapshot, current, view.workspaceVersion(), view.configurationVersion(), plan.ruleVersion(), plan.capVersion(), caps.version());
            if (!current.configuration().models().equals(rollback ? view.after() : view.before())) {
                return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
            }
            return hasInFlight(scope, rollback ? plan.targets() : plan.sources()).flatMap(busy -> {
                if (busy) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                var checked = rollback ? Mono.<Void>empty() : validTargets(snapshot, plan, current).flatMap(changes ->
                        changes.stream().anyMatch(AccessDelta::differs) ? Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED)) : Mono.empty());
                var next = new WorkspaceConfiguration(scope, current.configuration().enabled(), rollback ? view.before() : view.after(),
                        current.configuration().templateVersion(), Math.incrementExact(view.configurationVersion()));
                var workspace = snapshot.workspace();
                return checked.then(settings.update(scope, next, view.configurationVersion()))
                        .then(writeOne(database.sql("""
                                UPDATE arte_platform_workspace SET version = version + 1, auth_epoch = auth_epoch + 1, updated_at = :time
                                WHERE tenant_id = :tenant AND id = :space AND version = :expected
                                """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("expected", workspace.version())
                                .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, workspace.updatedAt())))))
                        .thenReturn(new View(plan, rollback ? State.ROLLED_BACK : State.SWITCHED, Math.incrementExact(expected),
                                view.before(), view.after(), Math.incrementExact(workspace.version()), next.version()));
            });
        }));
    }

    private Mono<List<AccessDelta>> validTargets(WorkspaceSnapshot snapshot, Plan plan, ConfigurationState current) {
        var scope = plan.scope();
        return models.scopePublications(scope).flatMap(releases -> settings.tenantCaps(scope).flatMap(caps ->
                R2dbcTenantAiCatalog.current(database, json, scope.tenantId())
                        .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE))).flatMap(directory ->
                Flux.fromIterable(plan.replacements()).concatMap(replacement -> {
                    var source = selected(releases, replacement.source());
                    var target = selected(releases, replacement.target());
                    if (TenantAiCatalog.tenantPlan(source.planRef()) || !TenantAiCatalog.tenantPlan(target.planRef())
                            || !scope.equals(target.scope()) || source.credentialKind() == ModelDrafts.CredentialKind.TENANT
                            && target.credentialKind() != ModelDrafts.CredentialKind.WORKSPACE) {
                        return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
                    }
                    return models.lockedPublicationVersion(source).flatMap(old ->
                            models.cutoverTarget(snapshot, target).doOnNext(next -> {
                                var oldRate = old.publication().rate();
                                var newRate = next.publication().rate();
                                boolean continues = replacement.budgetTreatment() == BudgetTreatment.CONTINUE_EXACT_RATE;
                                boolean approvedContinuation = directory.state().audiences().stream()
                                        .filter(entry -> entry.planRef().equals(target.planRef())).map(TenantAiCatalog.PlanAudience::legacySource)
                                        .filter(Objects::nonNull).anyMatch(sourcePlan -> sourcePlan.workspaceId().equals(scope.workspaceId())
                                                && sourcePlan.sourceBinding().equals(source.binding()) && sourcePlan.continuesRate());
                                var effective = R2dbcWorkspaceAiConfigurationStore.boundedRules(current.rules(), caps);
                                if (continues != oldRate.definition().equals(newRate.definition()) || continues && !oldRate.equals(newRate)
                                        || continues && !approvedContinuation
                                        || caps.rules().stream().noneMatch(cap -> cap.rate().equals(newRate.definition()) && cap.limit().amount().signum() > 0)
                                        || effective.rules().stream().noneMatch(rule -> rule.rate().equals(newRate.definition())
                                        && rule.limit().currency().equals(newRate.image() == null ? newRate.inputPerMillion().currency()
                                                : newRate.image().maximum().currency()) && rule.limit().amount().signum() > 0)) {
                                    throw error(PlatformErrorCodeEnum.POLICY_DENIED);
                                }
                            })).then(compareAccess(scope, replacement, source, target));
                }, 1).collectList())));
    }

    private Mono<AccessDelta> compareAccess(Scope scope, Replacement replacement, ModelPublications.Release source,
                                            ModelPublications.Release target) {
        return dbMembers(scope).concatMap(member -> identities.findExecutionActorInSnapshot(member).map(actor -> actor.actor().principal())
                        .flatMap(principal -> access.currentSnapshot(principal, scope))
                        .filter(workspace -> DefaultRolePermissions.workspace(WORKSPACE_AI_USE, workspace) == AccessReasonEnum.ALLOWED)
                        .flatMap(workspace -> allowsUse(workspace, source).flatMap(old ->
                                allowsUse(workspace, target).filter(next -> next != old).map(next -> Map.entry(member, next))))
                        .onErrorResume(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.NOT_FOUND
                                ? Mono.empty() : Mono.error(failure)), 1)
                .collectList().map(changes -> new AccessDelta(replacement.source(), replacement.target(),
                        changes.stream().filter(change -> !change.getValue()).map(Map.Entry::getKey).toList(),
                        changes.stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).toList()));
    }

    private Mono<Boolean> allowsUse(WorkspaceSnapshot snapshot, ModelPublications.Release release) {
        return models.scopedModel(snapshot.workspace().scope(), release.resource()).filter(model -> model.state() == ModelResource.State.PUBLISHED
                        && model.versionEnabled(release.binding()))
                .filterWhen(model -> models.allowsCurrentAction(snapshot, model, MODEL_USE))
                .flatMap(model -> models.currentCredential(release.scope(), release.resource()))
                .filter(credential -> !credential.revoked() && credential.version() == release.credentialVersion()
                        && credential.kind() == release.credentialKind())
                .flatMap(credential -> models.credentialUseAllowed(snapshot, credential)).defaultIfEmpty(false);
    }

    private Flux<String> dbMembers(Scope scope) {
        return database.sql("""
                        SELECT subject_id FROM arte_platform_workspace_member
                        WHERE tenant_id = :tenant AND workspace_id = :space AND state = 0 ORDER BY subject_id
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).mapValue(String.class).all().collectList()
                .flatMapMany(Flux::fromIterable);
    }

    private static ModelPublications.Release selected(List<ModelPublications.Release> releases, ModelSelection selection) {
        return releases.stream().filter(release -> release.binding().equals(selection.binding())
                && release.resource().resourceId().equals(selection.resourceId())).findFirst()
                .orElseThrow(() -> error(PlatformErrorCodeEnum.NOT_FOUND));
    }

    private static void requireVersions(WorkspaceSnapshot snapshot, ConfigurationState current, long workspaceVersion,
            long configurationVersion, long ruleVersion, long expectedCaps, long actualCaps) {
        if (current.configuration() == null || current.rules() == null || snapshot.workspace().version() != workspaceVersion
                || current.configuration().version() != configurationVersion || current.rules().version() != ruleVersion
                || expectedCaps != actualCaps) {
            throw error(PlatformErrorCodeEnum.VERSION_CONFLICT);
        }
    }

    private Mono<Boolean> hasInFlight(Scope scope, Set<DefinitionRef> bindings) {
        return database.sql("""
                        SELECT 1 FROM arte_ai_invocation i
                        JOIN JSON_TABLE(:bindings, '$[*]' COLUMNS (
                            binding_id varchar(256) PATH '$.id', binding_version varchar(256) PATH '$.version')) b
                        WHERE JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.request.context.authorization.tenantId')) = :tenant
                          AND JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.request.context.authorization.workspaceId')) = :space
                          AND JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.request.binding.id')) = b.binding_id COLLATE utf8mb4_bin
                          AND JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.request.binding.version')) = b.binding_version COLLATE utf8mb4_bin
                          AND JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.state')) IN ('ACCEPTED','WAITING_APPROVAL','QUEUED','RUNNING')
                        LIMIT 1 FOR SHARE OF i
                        """).bind("bindings", json.write(bindings.stream().sorted(java.util.Comparator.comparing(DefinitionRef::id)
                        .thenComparing(DefinitionRef::version)).toList())).bind("tenant", scope.tenantId())
                .bind("space", scope.workspaceId()).mapValue(Integer.class).one().hasElement();
    }

    private Mono<WorkspaceSnapshot> authorize(Authentication auth, Scope scope) {
        return identities.requireCurrentActor(auth).flatMap(actor -> access.currentSnapshot(actor.actor().principal(), scope))
                .filter(snapshot -> DefaultRolePermissions.tenant(TENANT_AI_CATALOG_MANAGE, snapshot.tenant()) == AccessReasonEnum.ALLOWED
                        && DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot) == AccessReasonEnum.ALLOWED)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)));
    }

    private Mono<CommandReceipt<View>> command(Authentication auth, CommandMeta meta, Scope scope, String action, String intent,
                                                   Function<WorkspaceSnapshot, Mono<View>> run) {
        var digest = DefaultCommandExecutor.digest(List.of(intent));
        return transactions.required(() -> authorize(auth, scope).flatMap(snapshot -> {
            var identity = new CommandIdentity(snapshot.tenant().principal().subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "workspace:ai:cutover:" + action, meta.operationKey());
            return receipts.findCurrent(identity).flatMap(stored -> {
                if (!digest.equals(stored.requestDigest())) return Mono.error(error(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT));
                var saved = stored.receipt();
                if (!RESULT_SCHEMA.equals(stored.resultSchema()) || saved.status() != CommandStatusEnum.APPLIED
                        || !(saved.value() instanceof View view) || !view.plan().scope().equals(scope) || view.version() != saved.resultVersion()) {
                    return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                }
                return Mono.just(new CommandReceipt<>(saved.operationId(), saved.status(), CommandDeliveryEnum.REPLAYED, view,
                        view.version(), saved.acceptedAt(), saved.completedAt()));
            }).switchIfEmpty(Mono.defer(() -> run.apply(snapshot).flatMap(view -> save(identity, digest, view))));
        }));
    }

    private Mono<CommandReceipt<View>> save(CommandIdentity identity, String digest, View view) {
        var scope = view.plan().scope();
        long version = view.version();
        var statement = version == 1 ? database.sql("""
                        INSERT INTO arte_ai_workspace_model_cutover (tenant_id, workspace_id, version, payload)
                        VALUES (:tenant, :space, :version, :payload)
                        """) : database.sql("""
                        UPDATE arte_ai_workspace_model_cutover SET version = :version, payload = :payload
                        WHERE tenant_id = :tenant AND workspace_id = :space AND version = :expected
                        """).bind("expected", version - 1);
        var at = PlatformTimes.businessNow(clock);
        var operation = ids.nextId();
        return writeOne(statement.bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                .bind("version", version).bind("payload", json.write(view)))
                .then(Mono.defer(() -> effects.appendChange(identity, identity.commandType(), operation, at, version, ids, outbox,
                        Map.of("approvalReference", view.plan().approvalReference()))))
                .then(Mono.defer(() -> effects.saveApplied(receipts, identity, RESULT_SCHEMA, digest, operation, at, view, version)));
    }

    static Mono<View> current(DatabaseClient database, PlatformJson json, Scope scope) {
        return database.sql("""
                        SELECT payload, version FROM arte_ai_workspace_model_cutover
                        WHERE tenant_id = :tenant AND workspace_id = :space FOR SHARE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).map((row, metadata) -> {
                    var value = json.read(row.get("payload", String.class), View.class);
                    if (!scope.equals(value.plan().scope()) || value.version() != row.get("version", Long.class)) {
                        throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    }
                    return value;
                }).one();
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "workspace-model-cutover");
    }
}
