package com.arte.app.platform.ai;

import com.arte.ai.application.model.ModelDraftChecks;
import com.arte.ai.application.model.ModelPublicationRules;
import com.arte.ai.application.model.ReviewedModelPlanChecks;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.model.*;
import com.arte.ai.pojo.model.ModelResourceCommands.Associate;
import com.arte.ai.pojo.model.ModelResourceCommands.Create;
import com.arte.ai.pojo.model.ModelResourceCommands.Disable;
import com.arte.ai.pojo.model.ModelResourceCommands.ModelKind;
import com.arte.ai.spi.credential.ConnectionCredentialResolver.BearerCredential;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultActionRegistry;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.*;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.access.ResourceAccessCommands.ChangeVisibility;
import com.arte.core.pojo.access.ResourceAccessCommands.GrantResource;
import com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant;
import com.arte.core.pojo.access.ResourceAccessViews.AccessView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantResult;
import com.arte.core.pojo.access.ResourceAccessViews.GrantView;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.workspace.TenantMembership;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.MODEL;

/**
 * 在当前主体治理门控内读取和变更模型 ACL。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 15:03 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcModelAclOperations {
    private static final DefaultActionRegistry ACTIONS = DefaultActionRegistry.standard();
    private static final List<Action> MANAGEMENT_ACTIONS = List.of(MODEL_READ, MODEL_EDIT, MODEL_VALIDATE, MODEL_PUBLISH, MODEL_DISABLE, MODEL_USE);
    private static final String MODEL_DISABLE_RESULT = "model:resource:v1";
    private static final String MODEL_VERSION_STATE_COMMAND = "model:version:set-enabled";
    private static final String MODEL_CREATE_RESULT = "model:resource:v2";
    private static final String MODEL_SHARING_RESULT = "model:sharing:v1";
    private static final String CREDENTIAL_RESULT = "model:credential:view:v1";
    private static final String DRAFT_RESULT = "model:draft:v2";
    private static final String CREATE_DRAFT_RESULT = "model:create-draft:v1";
    private final DatabaseClient database;
    private final R2dbcModelDraftStateStore draftState;
    private final PlatformJson json;
    private final Clock clock;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCurrentOperations operations;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcResourceAcl acl;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final boolean sharingEnabled;

    public R2dbcModelAclOperations(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                   PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock, R2dbcCommandReceiptStore receipts,
                                   PublicOutboxStore outbox, PlatformIdGenerator ids,
                                   @Value("${arte.ai.enabled:false}") boolean sharingEnabled) {
        this.database = database;
        this.draftState = new R2dbcModelDraftStateStore(database, json);
        this.json = json;
        this.clock = clock;
        this.transactions = transactions;
        this.identities = identities;
        this.operations = new R2dbcCurrentOperations(database);
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.acl = new R2dbcResourceAcl(database, json, clock);
        this.receipts = receipts;
        this.outbox = outbox;
        this.ids = ids;
        this.sharingEnabled = sharingEnabled;
    }

    public Mono<AccessView> get(Authentication authentication, Scope scope, ResourceRef ref) {
        return withManagedAcl(authentication, scope, ref, (root, grants) -> DefaultResourceAccessService.view(root));
    }

    public record ManagedAccess(AccessView access, List<GrantView> sharedGrants) {
    }

    public Mono<ManagedAccess> getWithSharedGrants(Authentication authentication, Scope scope, ResourceRef ref) {
        return withManagedAcl(authentication, scope, ref, (root, grants) -> {
            List<GrantView> sharedGrants = root.visibility() == ResourceVisibilityEnum.SPACE_SHARED ? grants.stream()
                    .filter(grant -> grant.state() == GrantStateEnum.ACTIVE && grant.source() == GrantSourceEnum.SHARE
                            && grant.sourceOperationId().startsWith(ResourceAclSupport.VISIBILITY_SOURCE))
                    .map(DefaultResourceAccessService::view).toList() : List.of();
            return new ManagedAccess(DefaultResourceAccessService.view(root), sharedGrants);
        });
    }

    public Mono<PageResult<GrantView>> list(Authentication authentication, Scope scope, ResourceRef ref, PageQuery query) {
        return withManagedAcl(authentication, scope, ref, (root, grants) -> {
            long offset = Math.multiplyExact(query.current() - 1, query.size());
            var page = grants.stream().skip(offset).limit(query.size()).map(DefaultResourceAccessService::view).toList();
            return new PageResult<>(query.current(), query.size(), grants.size(), page);
        });
    }

    public Mono<ManagedModel> managedModel(Authentication authentication, Scope scope, ResourceRef ref) {
        return transactions.required(() -> readManagementModel(authentication, scope, ref, true));
    }

    public Mono<ManagedModelList> managedModels(Authentication authentication, Scope scope, String cursor, int size,
                                                ModelListFilter filter, ModelCredentialCipher cipher) {
        if (size < 1 || size > 100) {
            return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        }
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> {
                String namespace = ModelDraftChecks.listCursorNamespace(filter, size);
                String after = ModelDraftChecks.cursorKey(cipher, principal.subjectId(), scope, cursor, namespace);
                return candidateModels(scope, after).collectList().flatMap(candidates ->
                        Flux.fromIterable(candidates).index().concatMap(indexed -> {
                            var candidate = indexed.getT2();
                            return candidateView(snapshot, scope, candidate, filter).map(view -> Tuples.of(indexed.getT1(), view));
                        }, 1).take(size).collectList().map(matched -> {
                            int scanned = matched.size() < size ? candidates.size() : Math.toIntExact(matched.getLast().getT1() + 1);
                            String next = scanned < candidates.size() || candidates.size() == 100
                                    ? ModelDraftChecks.signedCursor(cipher, principal.subjectId(), scope,
                                            resourceKey(candidates.get(scanned - 1).resource()), namespace)
                                    : null;
                            return new ManagedModelList(matched.stream().map(view -> view.getT2()).toList(), next);
                        }));
            });
        }));
    }

    private Flux<ModelResource> candidateModels(Scope scope, String after) {
        return database.sql("""
                        SELECT resource_key, tenant_id, resource_id, workspace_id, payload, version FROM arte_ai_model_resource
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND resource_key > :after ORDER BY resource_key LIMIT 100
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("after", after)
                .map((row, metadata) -> decodeModel(json, new ResourceRef(scope.tenantId(), MODEL, row.get("resource_id", String.class)), row))
                .all();
    }

    private Mono<ManagedModel> candidateView(WorkspaceSnapshot snapshot, Scope scope, ModelResource candidate, ModelListFilter filter) {
        return lockModel(scope, candidate.resource(), snapshot)
                .flatMap(locked -> requireModelAction(locked, MODEL_READ).thenReturn(locked))
                .onErrorResume(PlatformException.class, failure -> Set.of(PlatformErrorCodeEnum.ACCESS_DENIED,
                                PlatformErrorCodeEnum.POLICY_DENIED, PlatformErrorCodeEnum.NOT_FOUND).contains(failure.getCode())
                        ? Mono.empty() : Mono.error(failure))
                .flatMap(locked -> {
                    var current = filter.unfiltered() ? candidate : locked.model();
                    return filter.matches(current) ? modelActions(locked).map(actions -> new ManagedModel(current, actions)) : Mono.empty();
                });
    }

    public Mono<List<ModelDrafts.TemplateView>> connectionTemplates(Authentication auth, Scope scope) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current ->
                        workspaces.currentSnapshot(current.actor().principal(), scope))
                .flatMap(snapshot -> R2dbcTenantAiCatalog.forAdoption(database, json, scope)
                        .flatMap(current -> availableTemplates(snapshot, current.catalog()))
                        .map(connections -> connections.stream().map(connection -> new ModelDrafts.TemplateView(
                                connection.definition(), connection.providerId(), connection.protocol())).toList())));
    }

    public Mono<ModelDrafts.ReviewedPlanList> reviewedPlans(Authentication auth, Scope scope, ResourceRef ref, String cursor, int size,
                                                            ModelCredentialCipher cipher, ModelGateway gateway) {
        if (size < 1 || size > 100) {
            return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        }
        return transactions.required(() -> lockManagementModel(auth, scope, ref).flatMap(locked ->
                requireModelAction(locked, MODEL_EDIT).then(Mono.defer(() -> reviewedPlanPage(locked.snapshot(), scope,
                        "reviewed-plans:" + ref.resourceId(), cursor, size, cipher, gateway)))));
    }

    public Mono<ModelDrafts.ReviewedPlanList> creationPlans(Authentication auth, Scope scope, ModelKind kind, String cursor, int size,
                                                            ModelCredentialCipher cipher, ModelGateway gateway) {
        if (size < 1 || size > 100) return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current ->
                workspaces.currentSnapshot(current.actor().principal(), scope).flatMap(snapshot ->
                        requireModelCreation(snapshot, current.accountName(), kind)
                                .then(Mono.defer(() -> reviewedPlanPage(snapshot, scope, "model-creation-plans:" + kind.name(),
                                        cursor, size, cipher, gateway))))));
    }

    private Mono<ModelDrafts.ReviewedPlanList> reviewedPlanPage(WorkspaceSnapshot snapshot, Scope scope, String cursorScope,
                                                                String cursor, int size, ModelCredentialCipher cipher, ModelGateway gateway) {
        return reviewedCatalog(scope).flatMap(current -> availableTemplates(snapshot, current.catalog()).map(templates ->
                ModelDraftChecks.reviewedPlanPage(current.catalog().adoptableModelPlans(), current.version(), cipher,
                        snapshot.tenant().principal().subjectId(), scope, current.tenantOwned() ? "tenant:" + cursorScope : cursorScope, cursor, size, plan ->
                                templates.stream().filter(template -> template.definition().equals(plan.connection())).findFirst()
                                        .filter(template -> ModelDraftChecks.supportsPlan(gateway, plan, template)).isPresent())));
    }

    Mono<List<ConnectionDefinition>> availableTemplates(WorkspaceSnapshot workspace, AiControlData.Catalog catalog) {
        var candidates = catalog.connections().stream()
                .filter(connection -> !catalog.connectionDisabled(connection)).map(catalog::effectiveConnection).toList();
        return R2dbcModelDispatchEligibility.currentEgress(database, json).map(egress ->
                ReviewedModelConnectionTemplates.available(candidates, workspace.tenant().policy().rules(), workspace.policy().rules(),
                        egress.origins().stream().map(URI::create).toList(), true));
    }

    Mono<R2dbcTenantAiCatalog.Adoption> reviewedCatalog(Scope scope) {
        return R2dbcTenantAiCatalog.forAdoption(database, json, scope).filter(current -> current.version() > 0)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
    }

    Mono<Tuple2<ReviewedModelPlan, ConnectionDefinition>> requireReviewedPlan(WorkspaceSnapshot workspace, ModelDrafts.Settings settings, ModelGateway gateway) {
        return requireReviewedPlan(workspace, settings, gateway, true);
    }

    Mono<Tuple2<ReviewedModelPlan, ConnectionDefinition>> requireReviewedPlan(WorkspaceSnapshot workspace, ModelDrafts.Settings settings,
                                                                              ModelGateway gateway, boolean requireAdoptable) {
        return reviewedCatalog(workspace.workspace().scope()).flatMap(current -> {
            var catalog = current.catalog();
            var plans = requireAdoptable ? catalog.adoptableModelPlans() : catalog.reviewedPlans();
            var plan = plans.stream().filter(candidate -> candidate.planRef().equals(settings.planRef())).findFirst()
                    .orElseThrow(() -> error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
            if (settings.contextWindowTokens() > plan.contextWindowTokens()) {
                return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
            }
            return availableTemplates(workspace, catalog).map(templates -> {
                var connection = templates.stream().filter(candidate -> candidate.definition().equals(plan.connection())).findFirst()
                        .orElseThrow(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED));
                if (!ModelDraftChecks.supportsPlan(gateway, plan, connection)) {
                    throw error(PlatformErrorCodeEnum.INVALID_ARGUMENT);
                }
                return Tuples.of(plan, connection);
            });
        });
    }

    public Mono<ModelDrafts.DraftView> managedDraft(Authentication authentication, Scope scope, ResourceRef ref, boolean publicationEnabled) {
        return transactions.required(() -> lockManagementModel(authentication, scope, ref).flatMap(locked -> {
            String subject = locked.snapshot().tenant().principal().subjectId();
            String missingKind = tenantModel(locked) ? "TENANT" : "PERSONAL";
            return requireModelAction(locked, MODEL_READ).then(Mono.defer(() -> currentDraft(scope, ref).singleOptional()))
                    .flatMap(draft -> credentialView(scope, ref, subject, missingKind).flatMap(credential ->
                            currentDraftRelease(locked, scope, publicationEnabled).singleOptional().flatMap(release -> {
                                Boolean matches = release.map(value -> "CONFIGURED".equals(credential.state())
                                        && value.credentialVersion() == credential.version()
                                        && draft.filter(current -> value.draftVersion() == current.version()).isPresent()).orElse(null);
                                if (draft.isEmpty())
                                    return Mono.just(new ModelDrafts.DraftView(null, credential, matches));
                                var current = draft.get();
                                return R2dbcTenantAiCatalog.forAdoption(database, json, scope).map(catalog ->
                                        new ModelDrafts.DraftView(current, credential, matches,
                                                catalog.catalog().adoptableModelPlans().stream()
                                                        .noneMatch(plan -> plan.planRef().equals(current.settings().planRef()))));
                            })));
        }));
    }

    Mono<ModelDrafts.Draft> currentDraft(Scope scope, ResourceRef ref) {
        return draftState.lockDraft(scope, ref);
    }

    public Mono<CommandReceipt<ModelDrafts.Draft>> saveDraft(Authentication auth, CommandMeta meta, Scope scope, ResourceRef ref,
                                                           long expected, String name, ModelDrafts.Settings settings, ModelGateway gateway) {
        String displayName = PlatformChecks.name(name);
        String digest = DefaultCommandExecutor.digest(List.of(ref.resourceId(), Long.toString(expected), displayName,
                settings.planRef().id(), settings.planRef().version(), Long.toString(settings.contextWindowTokens()),
                Integer.toString(settings.maxOutputTokens())));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:draft:save", meta.operationKey());
            var editable = workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> lockModel(scope, ref, snapshot))
                    .flatMap(locked -> requireModelAction(locked, MODEL_EDIT).thenReturn(locked));
            return workspaces.lockGovernanceScope(principal, scope).then(receipts.findCurrent(identity))
                    .flatMap(stored -> replayDraft(stored, digest, meta, ref, scope).flatMap(receipt -> editable.thenReturn(receipt)))
                    .switchIfEmpty(Mono.defer(() -> editable.flatMap(locked ->
                            requireReviewedPlan(locked.snapshot(), settings, gateway).flatMap(plan ->
                                    currentDraft(scope, ref).singleOptional().flatMap(old -> {
                                        if (old.map(ModelDrafts.Draft::version).orElse(0L) != expected) {
                                            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                                        }
                                        return writeDraft(identity, digest, ref, scope, expected, displayName, settings, plan.getT1());
                                    })))));
        }));
    }

    private static Mono<CommandReceipt<ModelDrafts.Draft>> replayDraft(StoredCommandReceipt stored, String digest, CommandMeta meta,
                                                                     ResourceRef ref, Scope scope) {
        if (!digest.equals(stored.requestDigest())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!DRAFT_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ModelDrafts.Draft result) || !ref.equals(result.resource()) || !scope.equals(result.scope())
                || result.version() != receipt.resultVersion()) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, result,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<ModelDrafts.Draft>> writeDraft(CommandIdentity identity, String digest, ResourceRef ref, Scope scope,
                                                              long expected, String name, ModelDrafts.Settings settings, ReviewedModelPlan plan) {
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        long version = Math.incrementExact(expected);
        var draft = new ModelDrafts.Draft(ref, scope, name, settings, plan, version, PlatformTimes.businessNow(clock));
        return persistDraft(draft, expected, identity, operation)
                .then(Mono.defer(() -> saveReceipt(identity, DRAFT_RESULT, digest, operation, accepted, draft, version)));
    }

    private Mono<Void> persistDraft(ModelDrafts.Draft draft, long expected, CommandIdentity identity, String operation) {
        var ref = draft.resource();
        long version = draft.version();
        return draftState.writeDraft(draft, expected)
                .then(Mono.defer(() -> acl.appendChange(identity, "model:draft:saved", operation, PlatformTimes.businessNow(clock),
                        version, ids, outbox, Map.of("resourceId", ref.resourceId(), "operationId", operation))));
    }

    private Mono<ModelPublications.Release> currentDraftRelease(LockedModel locked, Scope scope, boolean enabled) {
        var model = locked.model();
        var ref = model.resource();
        if (!enabled || model.state() != ModelResource.State.PUBLISHED || !ModelPublicationRules.family(ref).equals(model.bindingId())) {
            return Mono.empty();
        }
        var binding = ModelPublicationRules.binding(ref, model.latestPublicationVersion());
        return storedManagementRelease(scope, binding).flatMap(release -> {
            if (!ref.equals(release.resource())) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
            return checkReleaseSharing(locked, release).thenReturn(release);
        });
    }

    public Mono<ModelPublications.Status> publicationStatus(Authentication auth, Scope scope, ResourceRef ref, DefinitionRef binding) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            return workspaces.lockGovernanceScope(principal, scope).then(storedManagementRelease(scope, binding))
                    .filter(release -> ref.equals(release.resource()))
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                    .flatMap(release -> workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> lockModel(scope, ref, snapshot))
                            .flatMap(locked -> checkReleaseSharing(locked, release).then(requireModelAction(locked, MODEL_READ))
                                    .then(Mono.defer(() -> publicationReadiness(locked, release)))));
        }));
    }

    Mono<ModelPublications.Release> storedManagementRelease(Scope scope, DefinitionRef binding) {
        Mono<Void> sharingChecked = sharingEnabled ? validateTenantSharing(scope.tenantId(), true) : Mono.empty();
        return sharingChecked.then(database.sql("""
                        SELECT binding_key, resource_key, scope_key, digest, payload FROM arte_ai_model_publication
                        WHERE binding_key = :binding AND scope_key = :scope FOR UPDATE
                        """).bind("binding", R2dbcModelDispatchEligibility.bindingKey(scope.tenantId(), binding))
                        .bind("scope", R2dbcModelDispatchEligibility.scopeKey(scope))
                        .map((row, metadata) -> R2dbcModelDispatchEligibility.release(json, scope, row)).one())
                .doOnNext(release -> {
                    if (!scope.equals(release.scope()) || !binding.equals(release.binding())) {
                        throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    }
                });
    }

    Mono<Void> checkReleaseSharing(LockedModel model, ModelPublications.Release release) {
        if (!sharingEnabled || !tenantModel(model)) return Mono.empty();
        return sharingPolicy(release.resource(), true).filter(policy -> release.scope().equals(policy.managementScope()))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE))).then();
    }

    private Mono<ModelPublications.Status> publicationReadiness(LockedModel locked, ModelPublications.Release release) {
        if (locked.model().state() != ModelResource.State.PUBLISHED) {
            return Mono.just(publicationStatus(release, "MODEL_DISABLED"));
        }
        if (!locked.model().versionEnabled(release.binding())) {
            return Mono.just(publicationStatus(release, "MODEL_VERSION_DISABLED"));
        }
        return currentCredential(release.scope(), release.resource())
                .filter(credential -> !credential.revoked() && credential.version() == release.credentialVersion()
                        && credential.kind() == release.credentialKind() && WorkspaceModelCredentials.matches(locked.model(), credential.kind())
                        && new DefinitionRef("secret", credential.secret().id(), "v" + credential.version()).equals(release.secret()))
                .flatMap(credential -> currentWorkspaceApproval(locked.snapshot(), credential).flatMap(approved -> {
                    if (!approved) return Mono.just(publicationStatus(release, "WORKSPACE_CREDENTIAL_USE_REQUIRED"));
                    return R2dbcTenantAiCatalog.forRelease(database, json, release.scope(), release.planRef()).map(catalog -> {
                    var plan = catalog.reviewedPlans().stream().filter(candidate -> candidate.planRef().equals(release.planRef()))
                            .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    if (!ReviewedModelPlanChecks.digest(plan).equals(release.planDigest())) {
                        throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    }
                    var template = catalog.connections().stream().filter(candidate -> candidate.definition().equals(release.template()))
                            .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    if (catalog.connectionDisabled(template)) {
                        return publicationStatus(release, catalog.disabledConnections().contains(template.definition().id())
                                ? "CONNECTION_DISABLED" : "CONNECTION_VERSION_DISABLED");
                    }
                    return publicationStatus(release, ReviewedModelConnectionTemplates.templateDigest(catalog.effectiveConnection(template)).equals(release.templateDigest())
                            ? "VALID" : "TEMPLATE_STALE");
                    }).defaultIfEmpty(publicationStatus(release, "PLAN_WORKSPACE_REVOKED"));
                }))
                .defaultIfEmpty(publicationStatus(release, "CREDENTIAL_STALE"));
    }

    private static ModelPublications.Status publicationStatus(ModelPublications.Release release, String reason) {
        return new ModelPublications.Status(release.binding(), "VALID".equals(reason), reason, release.maxOutputTokens());
    }

    Mono<ModelResourceVersion> cutoverTarget(WorkspaceSnapshot snapshot, ModelPublications.Release release) {
        var scope = snapshot.workspace().scope();
        return lockModel(scope, release.resource(), snapshot)
                .filter(locked -> scope.workspaceId().equals(locked.model().ownership().workspaceId()))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.POLICY_DENIED)))
                .flatMap(locked -> requireModelAction(locked, MODEL_READ).then(publicationReadiness(locked, release)))
                .filter(ModelPublications.Status::valid)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.POLICY_DENIED)))
                .then(lockedPublicationVersion(release)).flatMap(version -> {
                    var connection = version.publication().connection();
                    if (!WorkspaceModelCredentials.allowsConnection(snapshot, connection, release.credentialKind())) {
                        return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
                    }
                    return R2dbcModelDispatchEligibility.currentEgress(database, json).filter(policy ->
                            com.arte.ai.infrastructure.http.HttpEgressPolicy.allows(policy.origins().stream().map(URI::create).toList(), connection.endpoint()))
                            .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.POLICY_DENIED))).thenReturn(version);
                });
    }

    Mono<List<ModelPublications.Release>> scopePublications(Scope scope) {
        return scopePublications(scope, true);
    }

    Mono<List<ModelPublications.Release>> scopePublications(Scope scope, boolean lock) {
        return scopePublications(scope, lock, lock);
    }

    Mono<List<ModelPublications.Release>> previewPublications(Scope scope) {
        return scopePublications(scope, false, true);
    }

    Mono<List<ModelPublications.Release>> lockedAdmissionPublications(Scope scope) {
        if (!sharingEnabled) return scopePublications(scope, true);
        // 共享策略及其使用空间索引在当前事务内已校验并加锁。
        return transactions.requireWritable().thenMany(validatedTenantSharing(scope.tenantId(), true))
                .collectMap(ModelSharingPolicy::resource)
                .flatMap(policies -> scopePublications(scope, true, true, policies));
    }

    private Mono<List<ModelPublications.Release>> scopePublications(Scope scope, boolean lock, boolean batchModels) {
        return scopePublications(scope, lock, batchModels, null);
    }

    private Mono<List<ModelPublications.Release>> scopePublications(Scope scope, boolean lock, boolean batchModels,
                                                                     Map<ResourceRef, ModelSharingPolicy> lockedSharing) {
        String suffix = lock ? " FOR UPDATE" : "";
        var local = database.sql("""
                        SELECT binding_key, resource_key, scope_key, digest, payload FROM arte_ai_model_publication
                        WHERE scope_key = :scope ORDER BY binding_key LIMIT 257
                        """ + suffix).bind("scope", R2dbcModelDispatchEligibility.scopeKey(scope))
                .map((row, metadata) -> R2dbcModelDispatchEligibility.release(json, scope, row)).all();
        if (!sharingEnabled) {
            return local.doOnNext(release -> {
                if (!scope.equals(release.scope())) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }).collectList();
        }
        var shared = database.sql("""
                        SELECT p.binding_key, p.resource_key, p.scope_key, p.digest, p.payload
                        FROM arte_ai_model_publication p JOIN arte_ai_model_use_scope s ON s.resource_key = p.resource_key
                        WHERE s.tenant_id = :tenant AND s.workspace_id = :workspace
                        ORDER BY p.binding_key LIMIT 257
                        """ + suffix).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .map((row, metadata) -> R2dbcModelDispatchEligibility.release(json, scope, row)).all();
        var sharingValidated = lockedSharing == null ? validateTenantSharing(scope.tenantId(), lock) : Mono.<Void>empty();
        return sharingValidated.thenMany(Flux.concat(local, shared))
                .collect(LinkedHashMap<DefinitionRef, ModelPublications.Release>::new, (unique, release) -> {
                    var old = unique.putIfAbsent(release.binding(), release);
                    if (old != null && !old.equals(release)) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                }).flatMap(releases -> {
                    boolean batch = batchModels && releases.size() <= 256;
                    var models = batch ? readModels(database, json,
                            releases.values().stream().map(ModelPublications.Release::resource).toList(), lock)
                            : Mono.<Map<ResourceRef, ModelResource>>just(Map.of());
                    return models.flatMapMany(resources -> Flux.fromIterable(releases.values()).concatMap(release -> {
                        var modelRead = batch ? Mono.justOrEmpty(resources.get(release.resource()))
                                : model(database, json, release.resource(), lock);
                        return modelRead.flatMap(model -> {
                            if (model.ownership().workspaceId() != null) {
                                return scope.equals(release.scope()) ? Mono.just(release)
                                        : Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                            }
                            var currentPolicy = lockedSharing == null ? sharingPolicy(model.resource(), lock)
                                    : Mono.justOrEmpty(lockedSharing.get(model.resource()));
                            return currentPolicy
                                    .filter(policy -> model.managementScope().equals(release.scope()) && policy.managementScope().equals(release.scope())
                                            && (scope.equals(release.scope()) || policy.workspaceIds().contains(scope.workspaceId())))
                                    .map(policy -> release);
                        }).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
                    }, 1)).collectList();
                });
    }

    Mono<ModelResourceVersion> lockedPublicationVersion(ModelPublications.Release release) {
        return publicationVersion(release, true);
    }

    Mono<ModelResourceVersion> publicationVersion(ModelPublications.Release release, boolean lock) {
        return version(release.resource(), release.binding(), lock)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
    }

    Mono<List<ModelPublication>> publicationDefinitions(List<ModelPublications.Release> releases, boolean lock) {
        return publicationVersions(database, json, releases, lock)
                .map(versions -> versions.stream().map(ModelResourceVersion::publication).toList());
    }

    static Mono<List<ModelResourceVersion>> publicationVersions(DatabaseClient database, PlatformJson json,
            List<ModelPublications.Release> releases, boolean lock) {
        if (releases.isEmpty()) return Mono.just(List.of());
        var byKey = new LinkedHashMap<String, ModelPublications.Release>();
        for (var release : releases) {
            var key = R2dbcModelDispatchEligibility.bindingKey(release.scope().tenantId(), release.binding());
            if (byKey.putIfAbsent(key, release) != null) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return database.sql("""
                        SELECT binding_key, resource_key, tenant_id, binding_id, binding_version, snapshot_digest, payload
                        FROM arte_ai_model_version WHERE binding_key IN (:keys) ORDER BY binding_key
                        """ + (lock ? " FOR UPDATE" : "")).bind("keys", byKey.keySet())
                .map((row, metadata) -> {
                    var key = row.get("binding_key", String.class);
                    var release = byKey.get(key);
                    if (release == null) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    var resource = release.resource();
                    var resourceKey = resourceKey(resource);
                    if (!resourceKey.equals(row.get("resource_key", String.class))) {
                        throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    }
                    var checked = ModelPublicationRules.requireVersion(release, version(json, resource, resourceKey, row));
                    return Tuples.of(key, checked);
                }).all().collectMap(Tuple2::getT1, Tuple2::getT2)
                .map(found -> {
                    if (found.size() != byKey.size()) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    return byKey.keySet().stream().map(found::get).toList();
                });
    }

    Mono<ModelResourceVersion> lockedVersion(ResourceRef ref, DefinitionRef binding) {
        return version(ref, binding, true);
    }

    private Mono<ModelResourceVersion> version(ResourceRef ref, DefinitionRef binding, boolean lock) {
        return database.sql("""
                        SELECT binding_key, resource_key, tenant_id, binding_id, binding_version, snapshot_digest, payload
                        FROM arte_ai_model_version WHERE binding_key = :key AND resource_key = :resource
                        """ + (lock ? " FOR UPDATE" : "")).bind("key", R2dbcModelDispatchEligibility.bindingKey(ref.tenantId(), binding))
                .bind("resource", resourceKey(ref))
                .map((row, metadata) -> {
                    var current = version(ref, resourceKey(ref), row);
                    if (!binding.equals(current.publication().binding().definition())) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    return current;
                }).one();
    }

    public Mono<ManagedSharing> managedSharing(Authentication authentication, Scope scope, ResourceRef ref) {
        return transactions.required(() -> lockManagementModel(authentication, scope, ref).filter(R2dbcModelAclOperations::tenantModel)
                .switchIfEmpty(Mono.error(() -> modelSharingError(PlatformErrorCodeEnum.NOT_FOUND))).flatMap(locked -> {
            String subject = locked.snapshot().tenant().principal().subjectId();
            return requireModelAction(locked, MODEL_READ).then(Mono.defer(() -> sharingPolicy(ref, true)))
                    .flatMap(policy -> credentialView(scope, ref, subject, "TENANT").flatMap(credential -> requireModelAction(locked, RESOURCE_ACCESS_MANAGE)
                            .thenReturn(true).onErrorResume(PlatformException.class, failure -> Set.of(PlatformErrorCodeEnum.ACCESS_DENIED,
                                    PlatformErrorCodeEnum.POLICY_DENIED, PlatformErrorCodeEnum.NOT_FOUND).contains(failure.getCode())
                                    ? Mono.just(false) : Mono.error(failure))
                            .flatMap(manage -> legacyExpansionFrozen(scope.tenantId())
                                    .map(frozen -> new ManagedSharing(policy, credential, manage, !frozen)))));
        }));
    }

    private static boolean tenantModel(LockedModel locked) {
        return locked.model().ownership().workspaceId() == null;
    }

    public Mono<CommandReceipt<ModelSharingPolicy>> updateUseScopes(Authentication auth, CommandMeta meta, Scope scope, ResourceRef ref,
                                                                    long expected, Set<String> workspaceIds) {
        if (workspaceIds.size() > 256) return Mono.error(modelSharingError(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        var selected = workspaceIds.stream().sorted().map(id -> new Scope(scope.tenantId(), id)).toList();
        var scopes = new ArrayList<>(selected);
        scopes.add(scope);
        var fields = new ArrayList<>(List.of(ref.resourceId(), Long.toString(expected)));
        selected.stream().map(Scope::workspaceId).forEach(fields::add);
        String digest = DefaultCommandExecutor.digest(fields);
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:use-scopes", meta.operationKey());
            return workspaces.lockGovernanceScopes(principal, scopes).then(workspaces.currentSnapshot(principal, scope))
                    .flatMap(snapshot -> lockModel(scope, ref, snapshot)).filter(R2dbcModelAclOperations::tenantModel)
                    .switchIfEmpty(Mono.error(() -> modelSharingError(PlatformErrorCodeEnum.NOT_FOUND)))
                    .flatMap(locked -> {
                        var visible = Flux.fromIterable(selected).concatMap(target -> workspaces.currentSnapshot(principal, target), 1).then();
                        return requireModelAction(locked, RESOURCE_ACCESS_MANAGE).then(Mono.defer(() -> changeSharing(locked, identity,
                                meta, expected, digest, old -> forbidLegacyExpansion(scope.tenantId(), old.workspaceIds().containsAll(workspaceIds))
                                        .then(visible).then(Mono.fromSupplier(() -> new ModelSharingPolicy(ref, scope, workspaceIds,
                                        old.credentialVersion(), old.consumers(), Math.incrementExact(old.version())))))));
                    });
        }));
    }

    public Mono<CommandReceipt<ModelSharingPolicy>> updateCredentialConsumers(Authentication auth, CommandMeta meta, Scope scope,
            ResourceRef ref, long expected, long credentialVersion, Set<String> subjects) {
        if (subjects.size() > 256 || credentialVersion < 1) return Mono.error(modelSharingError(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        var ordered = subjects.stream().sorted().toList();
        var fields = new ArrayList<>(List.of(ref.resourceId(), Long.toString(expected)));
        fields.addAll(ordered);
        fields.add(Long.toString(credentialVersion));
        String digest = DefaultCommandExecutor.digest(fields);
        return transactions.required(() -> identities.requireCurrentActorAndLockSubjects(auth, ordered).flatMap(current -> {
            var principal = current.actor().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:credential-consumers", meta.operationKey());
            return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> lockModel(scope, ref, snapshot))
                    .filter(R2dbcModelAclOperations::tenantModel).switchIfEmpty(Mono.error(() -> modelSharingError(PlatformErrorCodeEnum.NOT_FOUND)))
                    .flatMap(locked -> requireModelAction(locked, MODEL_EDIT).then(Mono.defer(() -> currentCredential(scope, ref)))
                            .switchIfEmpty(Mono.error(() -> modelSharingError(PlatformErrorCodeEnum.NOT_FOUND)))
                            .filter(credential -> credential.kind() == ModelDrafts.CredentialKind.TENANT && !credential.revoked()
                                    && credential.responsibleSubjectId().equals(principal.subjectId()))
                            .switchIfEmpty(Mono.error(() -> modelSharingError(PlatformErrorCodeEnum.ACCESS_DENIED)))
                            .flatMap(credential -> changeSharing(locked, identity, meta, expected, digest, old -> {
                                if (credential.version() != credentialVersion) return Mono.error(modelSharingError(PlatformErrorCodeEnum.VERSION_CONFLICT));
                                return consumerGenerations(scope.tenantId(), ordered).flatMap(members ->
                                        forbidLegacyExpansion(scope.tenantId(), credentialVersion == old.credentialVersion()
                                                && old.consumers().entrySet().containsAll(members.entrySet()) || members.isEmpty())
                                                .thenReturn(new ModelSharingPolicy(ref, scope, old.workspaceIds(), credentialVersion,
                                                        members, Math.incrementExact(old.version()))));
                            })));
        }));
    }

    private Mono<Void> forbidLegacyExpansion(String tenantId, boolean reduction) {
        if (reduction) return Mono.empty();
        return legacyExpansionFrozen(tenantId)
                .flatMap(frozen -> frozen ? Mono.error(modelSharingError(PlatformErrorCodeEnum.ACCESS_DENIED)) : Mono.empty());
    }

    private Mono<Boolean> legacyExpansionFrozen(String tenantId) {
        return R2dbcLegacyModelRetirement.read(database, true).flatMap(state -> state.retired() ? Mono.just(true)
                : R2dbcTenantAiCatalog.current(database, json, tenantId).map(TenantAiCatalog.View::adoptionEnabled).defaultIfEmpty(false));
    }

    private Mono<Map<String, Long>> consumerGenerations(String tenant, List<String> subjects) {
        if (subjects.isEmpty()) return Mono.just(Map.of());
        return database.sql("""
                        SELECT tenant_id, subject_id, state, generation FROM arte_platform_tenant_member
                        WHERE tenant_id = :tenant AND subject_id IN (:subjects) ORDER BY subject_id FOR UPDATE
                        """).bind("tenant", tenant).bind("subjects", subjects).map((row, metadata) -> {
                    if (!tenant.equals(row.get("tenant_id", String.class))) throw modelSharingError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    if (!MembershipStateEnum.ACTIVE.getValue().equals(row.get("state", Integer.class))) {
                        throw modelSharingError(PlatformErrorCodeEnum.ACCESS_DENIED);
                    }
                    return Map.entry(row.get("subject_id", String.class), row.get("generation", Long.class));
                }).all().collectMap(Map.Entry::getKey, Map.Entry::getValue).flatMap(members ->
                        members.keySet().containsAll(subjects) ? Mono.just(members) : Mono.error(modelSharingError(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private Mono<CommandReceipt<ModelSharingPolicy>> changeSharing(LockedModel locked, CommandIdentity identity, CommandMeta meta,
            long expected, String digest, Function<ModelSharingPolicy, Mono<ModelSharingPolicy>> change) {
        var ref = locked.model().resource();
        var scope = locked.model().managementScope();
        return receipts.findCurrent(identity).flatMap(stored -> replaySharing(stored, digest, meta, ref, scope))
                .switchIfEmpty(Mono.defer(() -> sharingPolicy(ref, true).flatMap(old -> {
                    if (old.version() != expected) return Mono.error(modelSharingError(PlatformErrorCodeEnum.VERSION_CONFLICT));
                    Instant accepted = PlatformTimes.businessNow(clock);
                    String operation = ids.nextId();
                    return change.apply(old).flatMap(next -> replaceSharing(next, expected)
                            .then(Mono.defer(() -> acl.publishChange(locked.root(), locked.snapshot(), identity, identity.commandType(), operation,
                                    PlatformTimes.businessNow(clock), next.version(), ids, outbox,
                                    Map.of("resourceId", ref.resourceId(), "operationId", operation))))
                            .then(Mono.defer(() -> saveReceipt(identity, MODEL_SHARING_RESULT, digest, operation, accepted, next, next.version()))));
                })));
    }

    private static Mono<CommandReceipt<ModelSharingPolicy>> replaySharing(StoredCommandReceipt stored, String digest, CommandMeta meta,
                                                                           ResourceRef ref, Scope scope) {
        if (!digest.equals(stored.requestDigest())) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!MODEL_SHARING_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ModelSharingPolicy saved) || !ref.equals(saved.resource()) || !scope.equals(saved.managementScope())
                || saved.version() != receipt.resultVersion()) {
            return Mono.error(modelSharingError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, saved,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<Void> replaceSharing(ModelSharingPolicy next, long expected) {
        var key = resourceKey(next.resource());
        var tenant = next.managementScope().tenantId();
        return database.sql("""
                        UPDATE arte_ai_model_sharing SET version = :version, payload = :payload
                        WHERE resource_key = :key AND tenant_id = :tenant AND version = :expected
                        """).bind("key", key).bind("tenant", tenant).bind("expected", expected).bind("version", next.version())
                .bind("payload", json.write(next)).fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> modelSharingError(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .then(database.sql("DELETE FROM arte_ai_model_use_scope WHERE resource_key = :key").bind("key", key).then())
                .thenMany(Flux.fromIterable(next.workspaceIds().stream().sorted().toList()).concatMap(space -> inserted(database.sql("""
                                INSERT INTO arte_ai_model_use_scope (resource_key, tenant_id, workspace_id) VALUES (:key, :tenant, :space)
                                """).bind("key", key).bind("tenant", tenant).bind("space", space)), 1)).then();
    }

    private static PlatformException modelSharingError(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "model-sharing");
    }

    private Mono<ModelDrafts.CredentialView> credentialView(Scope scope, ResourceRef ref, String subject, String missingKind) {
        return currentCredential(scope, ref).map(credential -> credentialView(credential, subject))
                .defaultIfEmpty(new ModelDrafts.CredentialView(ref.resourceId(), "MISSING", 0, false, missingKind));
    }

    private static ModelDrafts.CredentialView credentialView(ModelDrafts.Credential credential, String subject) {
        var use = credential.workspaceUse();
        return new ModelDrafts.CredentialView(credential.resource().resourceId(), credential.revoked() ? "REVOKED" : "CONFIGURED",
                credential.version(), credential.responsibleSubjectId().equals(subject), credential.kind().name(),
                use == null ? null : new ModelDrafts.WorkspaceUseView(use.approved(), use.version()));
    }

    private Mono<Boolean> currentWorkspaceApproval(WorkspaceSnapshot snapshot, ModelDrafts.Credential credential) {
        return credential.kind() == ModelDrafts.CredentialKind.WORKSPACE
                ? WorkspaceModelCredentials.mayUse(database, snapshot, credential) : Mono.just(true);
    }

    Mono<Boolean> credentialUseAllowed(WorkspaceSnapshot snapshot, ModelDrafts.Credential credential) {
        String subject = snapshot.tenant().principal().subjectId();
        if (credential.kind() == ModelDrafts.CredentialKind.WORKSPACE) {
            return WorkspaceModelCredentials.mayUse(database, snapshot, credential);
        }
        if (subject.equals(credential.responsibleSubjectId())) return Mono.just(true);
        if (credential.kind() != ModelDrafts.CredentialKind.TENANT) return Mono.just(false);
        return sharingPolicy(credential.resource(), true).map(policy -> policy.credentialVersion() == credential.version()
                && Objects.equals(policy.consumers().get(subject), snapshot.tenant().member().generation()));
    }

    Mono<ModelDrafts.Credential> currentCredential(Scope scope, ResourceRef ref) {
        return draftState.lockCredential(scope, ref);
    }

    public Mono<CommandReceipt<ModelDrafts.CredentialView>> replaceCredential(Authentication auth, CommandMeta meta, Scope scope, ResourceRef ref,
            long expected, String token, ModelDrafts.CredentialKind requestedKind, ModelCredentialCipher cipher, ModelGateway gateway) {
        new BearerCredential(token);
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            String subject = principal.subjectId();
            var identity = new CommandIdentity(subject, new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:credential:replace", meta.operationKey());
            return workspaces.lockGovernanceScope(principal, scope)
                    .then(currentModel(database, json, ref).filter(model -> scope.equals(model.managementScope())))
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                    .flatMap(model -> {
                        var requiredKind = model.ownership().workspaceId() == null ? ModelDrafts.CredentialKind.TENANT : ModelDrafts.CredentialKind.PERSONAL;
                        var kind = requestedKind == null ? requiredKind : requestedKind;
                        String fingerprint = cipher.fingerprint(token);
                        String digest = DefaultCommandExecutor.digest(kind == ModelDrafts.CredentialKind.PERSONAL
                                ? List.of(ref.resourceId(), Long.toString(expected), fingerprint)
                                : List.of(ref.resourceId(), Long.toString(expected), fingerprint, kind.name()));
                        var editable = workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> lockModel(scope, ref, snapshot))
                                .flatMap(locked -> requireModelAction(locked, MODEL_EDIT).thenReturn(locked));
                        return receipts.findCurrent(identity)
                                .flatMap(stored -> replayCredential(stored, digest, meta, ref).flatMap(receipt ->
                                        editable.then(responsibleCredential(scope, ref, subject)).thenReturn(receipt)))
                                .switchIfEmpty(Mono.defer(() -> editable.flatMap(locked -> {
                                    if (!WorkspaceModelCredentials.matches(model, kind)) return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
                                    return currentDraft(scope, ref).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                                            .flatMap(draft -> requireReviewedPlan(locked.snapshot(), draft.settings(), gateway))
                                            .filter(plan -> WorkspaceModelCredentials.allowsConnection(locked.snapshot(), plan.getT2(), kind))
                                            .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.POLICY_DENIED)))
                                            .then(currentCredential(scope, ref).singleOptional())
                                            .flatMap(old -> writeCredentialReplacement(identity, digest, ref, scope, expected, token, kind,
                                                    cipher, old.orElse(null)));
                                })));
                    });
        }));
    }

    public Mono<CommandReceipt<ModelDrafts.CredentialView>> setWorkspaceCredentialUse(Authentication auth, CommandMeta meta,
            Scope scope, ResourceRef ref, long credentialVersion, long approvalVersion, boolean approved) {
        String digest = DefaultCommandExecutor.digest(List.of(ref.resourceId(), Long.toString(credentialVersion),
                Long.toString(approvalVersion), Boolean.toString(approved)));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:credential:workspace-use", meta.operationKey());
            return workspaces.currentSnapshot(principal, scope).flatMap(snapshot ->
                    responsibleCredential(scope, ref, principal.subjectId()).flatMap(credential -> {
                        if (credential.kind() != ModelDrafts.CredentialKind.WORKSPACE || credential.revoked()
                                || !WorkspaceModelCredentials.formalMember(snapshot)) {
                            return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                        }
                        return receipts.findCurrent(identity).flatMap(stored -> replayCredential(stored, digest, meta, ref).flatMap(saved -> {
                            if (credential.version() != credentialVersion || credential.workspaceUse() == null
                                    || credential.workspaceUse().version() != saved.value().workspaceUse().version()) {
                                return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                            }
                            return Mono.just(saved);
                        }))
                                .switchIfEmpty(Mono.defer(() -> {
                                    long currentVersion = credential.workspaceUse() == null ? 0 : credential.workspaceUse().version();
                                    if (credential.version() != credentialVersion || currentVersion != approvalVersion) {
                                        return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                                    }
                                    if (approved && (!Boolean.TRUE.equals(snapshot.tenant().policy().rules().workspaceCredentialsAllowed())
                                            || !Boolean.TRUE.equals(snapshot.policy().rules().workspaceCredentialsAllowed()))) {
                                        return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
                                    }
                                    return saveWorkspaceCredentialUse(identity, digest, snapshot, credential, currentVersion, approved);
                                }));
                    }));
        }));
    }

    private Mono<CommandReceipt<ModelDrafts.CredentialView>> saveWorkspaceCredentialUse(CommandIdentity identity, String digest,
            WorkspaceSnapshot snapshot, ModelDrafts.Credential old, long approvalVersion, boolean approved) {
        var accepted = PlatformTimes.businessNow(clock);
        var operation = ids.nextId();
        var use = new ModelDrafts.WorkspaceUse(approved, Math.incrementExact(approvalVersion),
                snapshot.tenant().member().generation(), snapshot.member().generation());
        var next = new ModelDrafts.Credential(old.resource(), old.scope(), old.secret(), old.responsibleSubjectId(),
                old.keyId(), old.ciphertext(), false, old.version(), old.updatedAt(), old.kind(), use);
        return updateCredential(next, old.version())
                .then(Mono.defer(() -> acl.appendChange(identity, identity.commandType(), operation, accepted, use.version(), ids, outbox,
                        Map.of("resourceId", old.resource().resourceId(), "approved", Boolean.toString(approved)))))
                .then(Mono.defer(() -> saveReceipt(identity, CREDENTIAL_RESULT, digest, operation, accepted,
                        credentialView(next, identity.actorSubjectId()), next.version())));
    }

    private Mono<CommandReceipt<ModelDrafts.CredentialView>> writeCredentialReplacement(CommandIdentity identity, String digest, ResourceRef ref,
            Scope scope, long expected, String token, ModelDrafts.CredentialKind kind, ModelCredentialCipher cipher, ModelDrafts.Credential old) {
        String subject = identity.actorSubjectId();
        if (old != null && !subject.equals(old.responsibleSubjectId())) {
            return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
        }
        if ((old == null ? 0 : old.version()) != expected) {
            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        }
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        long version = Math.incrementExact(expected);
        String ciphertext = cipher.encrypt(token, ModelDraftChecks.associatedData(ref, scope, subject, version, kind));
        var secret = old == null ? new DefinitionRef("secret", "model-resource-" + ids.nextId(), "v1") : old.secret();
        var credential = new ModelDrafts.Credential(ref, scope, secret, subject, cipher.activeKeyId(), ciphertext,
                false, version, PlatformTimes.businessNow(clock), kind);
        var write = old == null ? draftState.insertCredential(credential)
                : updateCredential(credential, expected);
        return write.then(Mono.defer(() -> acl.appendChange(identity, "model:credential:replaced", operation,
                        PlatformTimes.businessNow(clock), version, ids, outbox, Map.of("resourceId", ref.resourceId(), "operationId", operation))))
                .then(Mono.defer(() -> saveReceipt(identity, CREDENTIAL_RESULT, digest, operation, accepted, credentialView(credential, subject), version)));
    }

    public Mono<CommandReceipt<ModelDrafts.CredentialView>> revokeCredential(Authentication auth, CommandMeta meta, Scope scope,
                                                                             ResourceRef ref, long expected) {
        String digest = DefaultCommandExecutor.digest(List.of(ref.resourceId(), Long.toString(expected)));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            String subject = principal.subjectId();
            var identity = new CommandIdentity(subject, new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:credential:revoke", meta.operationKey());
            return workspaces.lockGovernanceScope(principal, scope).then(receipts.findCurrent(identity))
                    .flatMap(stored -> replayCredential(stored, digest, meta, ref).flatMap(receipt ->
                            responsibleCredential(scope, ref, subject).thenReturn(receipt)))
                    .switchIfEmpty(Mono.defer(() -> currentModel(database, json, ref).filter(model -> scope.equals(model.managementScope()))
                            .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                            .then(responsibleCredential(scope, ref, subject))
                            .flatMap(old -> applyCredentialRevocation(identity, digest, old, expected))));
        }));
    }

    Mono<ModelDrafts.Credential> responsibleCredential(Scope scope, ResourceRef ref, String subject) {
        return currentCredential(scope, ref).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                .filter(credential -> subject.equals(credential.responsibleSubjectId()))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)));
    }

    private static Mono<CommandReceipt<ModelDrafts.CredentialView>> replayCredential(StoredCommandReceipt stored, String digest,
                                                                                    CommandMeta meta, ResourceRef ref) {
        if (!digest.equals(stored.requestDigest())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!CREDENTIAL_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ModelDrafts.CredentialView value) || !ref.resourceId().equals(value.resourceId())
                || value.version() != receipt.resultVersion()) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, value,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<ModelDrafts.CredentialView>> applyCredentialRevocation(CommandIdentity identity, String digest,
                                                                                        ModelDrafts.Credential old, long expected) {
        if (old.version() != expected) {
            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        }
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var next = old.revoked() ? old : new ModelDrafts.Credential(old.resource(), old.scope(), old.secret(), old.responsibleSubjectId(),
                old.keyId(), null, true, Math.incrementExact(expected), PlatformTimes.businessNow(clock), old.kind());
        var update = old.revoked() ? Mono.<Void>empty() : updateCredential(next, expected);
        return update.then(Mono.defer(() -> acl.appendChange(identity, "model:credential:revoked", operation,
                        PlatformTimes.businessNow(clock), next.version(), ids, outbox,
                        Map.of("resourceId", old.resource().resourceId(), "operationId", operation))))
                .then(Mono.defer(() -> saveReceipt(identity, CREDENTIAL_RESULT, digest, operation, accepted,
                        credentialView(next, identity.actorSubjectId()), next.version())));
    }

    private Mono<Void> updateCredential(ModelDrafts.Credential credential, long expected) {
        return draftState.updateCredential(credential, expected);
    }

    public Mono<PageResult<SharingMember>> sharingMembers(Authentication authentication, Scope scope, PageQuery page) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            return workspaces.lockGovernanceScopes(principal, List.of(scope))
                    .then(workspaces.currentTenantSnapshot(principal, scope.tenantId())).flatMap(snapshot -> {
                        var decision = DefaultRolePermissions.tenant(TENANT_MEMBER_MANAGE, snapshot);
                        if (decision != AccessReasonEnum.ALLOWED) return Mono.error(actionDenied(decision));
                        return sharingMemberPage(scope.tenantId(), page).flatMap(result -> Flux.fromIterable(result.records())
                                .concatMap(member -> {
                                    var name = member.state() == MembershipStateEnum.ACTIVE
                                            ? identities.displayName(member.subjectId()) : Mono.<String>empty();
                                    return name.singleOptional().map(displayName -> new SharingMember(member.subjectId(),
                                            displayName.orElse(null), member.role(), member.state()));
                                }, 1)
                                .collectList().map(records -> new PageResult<>(result.current(), result.size(), result.total(), records)));
                    });
        }));
    }

    public record SharingMember(String subjectId, String displayName, TenantRoleEnum role, MembershipStateEnum state) {
    }

    private Mono<PageResult<TenantMembership>> sharingMemberPage(String tenant, PageQuery page) {
        return database.sql("SELECT COUNT(*) FROM arte_platform_tenant_member WHERE tenant_id = :tenant")
                .bind("tenant", tenant).mapValue(Long.class).one().flatMap(total -> database.sql("""
                        SELECT id, subject_id, role, state, generation, version FROM arte_platform_tenant_member
                        WHERE tenant_id = :tenant ORDER BY id LIMIT :size OFFSET :offset
                        """).bind("tenant", tenant).bind("size", page.size()).bind("offset", Math.multiplyExact(page.current() - 1, page.size()))
                .map((row, metadata) -> {
                    var role = Arrays.stream(TenantRoleEnum.values()).filter(value -> value.getValue().equals(row.get("role", Integer.class)))
                            .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    var state = Arrays.stream(MembershipStateEnum.values()).filter(value -> value.getValue().equals(row.get("state", Integer.class)))
                            .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    return new TenantMembership(row.get("id", String.class), tenant, row.get("subject_id", String.class), role, state,
                            row.get("generation", Long.class), row.get("version", Long.class));
                }).all().collectList().map(records -> new PageResult<>(page.current(), page.size(), total, records)));
    }

    public Mono<PageResult<ManagedVersion>> managedVersions(Authentication authentication, Scope scope, ResourceRef ref, PageQuery page) {
        return transactions.required(() -> readManagementModel(authentication, scope, ref, false).flatMap(model ->
                versions(ref, page).map(result -> result.map(version -> new ManagedVersion(version,
                        model.resource().versionEnabled(version.publication().binding().definition()))))));
    }

    public record ManagedVersion(ModelResourceVersion version, boolean enabled) {
    }

    public Mono<List<ModelKind>> creationOptions(Authentication authentication, Scope scope) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current ->
                workspaces.currentSnapshot(current.actor().principal(), scope).flatMapMany(snapshot -> Flux.fromArray(ModelKind.values())
                                .concatMap(kind -> requireModelCreation(snapshot, current.accountName(), kind).thenReturn(kind)
                                        .onErrorResume(PlatformException.class, failure -> Set.of(PlatformErrorCodeEnum.ACCESS_DENIED,
                                                PlatformErrorCodeEnum.POLICY_DENIED, PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED).contains(failure.getCode())
                                                ? Mono.empty() : Mono.error(failure)), 1))
                        .collectList().map(List::copyOf)));
    }

    private Mono<Void> requireModelCreation(WorkspaceSnapshot snapshot, String accountName, ModelKind kind) {
        boolean tenantOwned = kind == ModelKind.TENANT;
        if (tenantOwned && !sharingEnabled) return Mono.error(error(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
        var creation = DefaultRolePermissions.workspace(MODEL_CREATE, snapshot);
        if (creation != AccessReasonEnum.ALLOWED) return Mono.error(actionDenied(creation));
        if (!tenantOwned) return Mono.empty();
        var tenantPolicy = DefaultRolePermissions.tenant(TENANT_POLICY_WRITE, snapshot.tenant());
        if (tenantPolicy != AccessReasonEnum.ALLOWED) return Mono.error(actionDenied(tenantPolicy));
        return forbidLegacyExpansion(snapshot.workspace().scope().tenantId(), false)
                .then(operations.permitted(accountName, List.of("tenantModel:create", "aiConfiguration:manage", "admin")))
                .filter(Boolean::booleanValue).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED))).then();
    }

    public Mono<CommandReceipt<ModelResource>> createModel(Authentication authentication, Create command) {
        boolean tenantOwned = command.modelKind() == ModelKind.TENANT;
        if (tenantOwned && !sharingEnabled) return Mono.error(error(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
        var scope = command.scope();
        var meta = command.meta();
        String digest = DefaultCommandExecutor.digest(List.of(command.name(), command.modelKind().name()));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:create", meta.operationKey());
            return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(saved -> replayModelCreate(snapshot, current.accountName(), command, saved, digest))
                    .switchIfEmpty(Mono.defer(() -> requireModelCreation(snapshot, current.accountName(), command.modelKind())
                            .then(Mono.defer(() -> applyModelCreate(snapshot, command, identity, digest))))));
        }));
    }

    public record InitialDraft(ModelResource model, ModelDrafts.Draft draft, List<String> actions) {
    }

    public Mono<CommandReceipt<InitialDraft>> createModelDraft(Authentication auth, Create command, ModelDrafts.Settings settings,
                                                               ModelGateway gateway) {
        var scope = command.scope();
        var meta = command.meta();
        String digest = DefaultCommandExecutor.digest(List.of(command.name(), command.modelKind().name(),
                settings.planRef().id(), settings.planRef().version(), Long.toString(settings.contextWindowTokens()),
                Integer.toString(settings.maxOutputTokens())));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:create-draft", meta.operationKey());
            return workspaces.lockGovernanceScope(principal, scope).then(workspaces.currentSnapshot(principal, scope))
                    .flatMap(snapshot -> requireModelCreation(snapshot, current.accountName(), command.modelKind())
                            .then(receipts.findCurrent(identity))
                            .flatMap(stored -> replayInitialDraft(snapshot, command, stored, digest))
                            .switchIfEmpty(Mono.defer(() -> requireReviewedPlan(snapshot, settings, gateway).flatMap(plan -> {
                                Instant now = PlatformTimes.businessNow(clock);
                                String operation = ids.nextId();
                                var model = newModel(command, identity, now);
                                var draft = new ModelDrafts.Draft(model.resource(), scope, command.name(), settings, plan.getT1(), 1, now);
                                return persistModel(model, snapshot, identity, operation)
                                        .then(Mono.defer(() -> initialDraftActions(scope, model.resource(), snapshot)))
                                        .flatMap(actions -> persistDraft(draft, 0, identity, operation)
                                                .then(Mono.defer(() -> saveReceipt(identity, CREATE_DRAFT_RESULT, digest, operation, now,
                                                        new InitialDraft(model, draft, actions), draft.version()))));
                            }))));
        }));
    }

    private Mono<CommandReceipt<InitialDraft>> replayInitialDraft(WorkspaceSnapshot snapshot, Create command,
                                                                  StoredCommandReceipt saved, String digest) {
        String trace = command.meta().traceId();
        if (!digest.equals(saved.requestDigest()))
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, trace));
        var receipt = saved.receipt();
        if (!CREATE_DRAFT_RESULT.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof InitialDraft result) || !command.scope().equals(result.model().managementScope())
                || !command.scope().equals(result.draft().scope()) || !result.model().resource().equals(result.draft().resource())
                || result.draft().version() != receipt.resultVersion() || result.draft().version() != 1
                || (result.model().ownership().workspaceId() == null) != (command.modelKind() == ModelKind.TENANT)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, trace));
        }
        return initialDraftActions(command.scope(), result.model().resource(), snapshot)
                .map(actions -> new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                        new InitialDraft(result.model(), result.draft(), actions), receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<List<String>> initialDraftActions(Scope scope, ResourceRef ref, WorkspaceSnapshot snapshot) {
        return lockModel(scope, ref, snapshot).flatMap(locked ->
                requireModelAction(locked, MODEL_EDIT).then(requireModelAction(locked, MODEL_READ)).then(modelActions(locked)));
    }

    private Mono<CommandReceipt<ModelResource>> replayModelCreate(WorkspaceSnapshot snapshot, String actorName, Create command,
                                                                    StoredCommandReceipt saved, String digest) {
        String trace = command.meta().traceId();
        if (!digest.equals(saved.requestDigest())) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, trace));
        var receipt = saved.receipt();
        if (!MODEL_CREATE_RESULT.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ModelResource result) || !command.scope().equals(result.managementScope())
                || result.version() != receipt.resultVersion() || result.state() != ModelResource.State.DRAFT
                || (result.ownership().workspaceId() == null) != (command.modelKind() == ModelKind.TENANT)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, trace));
        }
        return lockModel(command.scope(), result.resource(), snapshot).flatMap(locked -> requireModelCreation(snapshot, actorName, command.modelKind())
                .then(requireModelAction(locked, MODEL_READ))).thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(),
                CommandDeliveryEnum.REPLAYED, result, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<ModelResource>> applyModelCreate(WorkspaceSnapshot snapshot, Create command, CommandIdentity identity, String digest) {
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var model = newModel(command, identity, accepted);
        return persistModel(model, snapshot, identity, operation)
                .then(Mono.defer(() -> saveReceipt(identity, MODEL_CREATE_RESULT, digest, operation, accepted, model, 0)));
    }

    private ModelResource newModel(Create command, CommandIdentity identity, Instant now) {
        var scope = command.scope();
        boolean tenantOwned = command.modelKind() == ModelKind.TENANT;
        var ownership = new ResourceOwnership(tenantOwned ? ResourceOwnershipTypeEnum.TENANT : ResourceOwnershipTypeEnum.WORKSPACE,
                scope.tenantId(), tenantOwned ? null : scope.workspaceId());
        var ref = new ResourceRef(scope.tenantId(), MODEL, ids.nextId());
        return new ModelResource(ref, ownership, command.name(), identity.actorSubjectId(), ModelResource.State.DRAFT,
                null, 0, now, scope);
    }

    private Mono<Void> persistModel(ModelResource model, WorkspaceSnapshot snapshot, CommandIdentity identity, String operation) {
        var scope = model.managementScope();
        var ref = model.resource();
        return inserted(database.sql("""
                        INSERT INTO arte_ai_model_resource (resource_key, tenant_id, resource_id, workspace_id, payload, version)
                        VALUES (:key, :tenant, :resource, :space, :payload, 0)
                        """).bind("key", resourceKey(ref)).bind("tenant", scope.tenantId()).bind("resource", ref.resourceId())
                .bind("space", scope.workspaceId()).bind("payload", json.write(model)))
                .then(model.ownership().workspaceId() == null ? insertInitialSharing(model) : Mono.empty())
                .then(Mono.defer(() -> registerModel(model, snapshot, identity.scope(), operation)))
                .then(Mono.defer(() -> acl.appendChange(identity, "model:created", operation, PlatformTimes.businessNow(clock), 0, ids, outbox,
                        Map.of("resourceId", ref.resourceId(), "operationId", operation))));
    }

    private Mono<Void> registerModel(ModelResource model, WorkspaceSnapshot snapshot, CommandScope range, String parentOperation) {
        var ref = model.resource();
        var root = new ResourceAccess(ref, model.ownership(), ResourceVisibilityEnum.EXPLICIT, 0);
        boolean tenantOwned = model.ownership().workspaceId() == null;
        String operation = ids.nextId();
        Instant accepted = PlatformTimes.businessNow(clock);
        var identity = new CommandIdentity(model.createdBy(), range, "resource:register", "model-register:" + parentOperation);
        var recipient = new GrantTarget.Subject(model.createdBy(), tenantOwned ? new CommandScope(range.tenantId(), null) : range,
                tenantOwned ? snapshot.tenant().member().generation() : snapshot.member().generation());
        String digest = DefaultCommandExecutor.digest(List.of(range.tenantId(), range.workspaceId(), MODEL.value(), ref.resourceId(),
                "0", model.createdBy(), model.state().name()));
        var insert = database.sql("""
                        INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                        VALUES (:key, :tenant, :space, 'model', :resource, :payload, 0)
                        """).bind("key", resourceKey(ref)).bind("tenant", ref.tenantId()).bind("resource", ref.resourceId()).bind("payload", json.write(root));
        insert = tenantOwned ? insert.bindNull("space", String.class) : insert.bind("space", range.workspaceId());
        return inserted(insert).thenMany(Flux.fromIterable(DefaultResourceAccessService.initialActions(MODEL)).concatMap(action ->
                        acl.insertGrant(new ResourceGrant(ids.nextId(), ref, recipient, action, GrantStateEnum.ACTIVE, null,
                                GrantSourceEnum.CREATION, operation, model.createdBy(), PlatformTimes.businessNow(clock), 0)), 1))
                .then(Mono.defer(() -> acl.publishChange(root, snapshot, identity, "resource:registered", operation,
                        PlatformTimes.businessNow(clock), 0, ids, outbox)))
                .then(Mono.defer(() -> saveReceipt(identity, "resource:access:v1", digest, operation, accepted, DefaultResourceAccessService.view(root), 0))).then();
    }

    private Mono<Void> insertInitialSharing(ModelResource model) {
        var initial = ModelSharingPolicy.initial(model);
        var scope = initial.managementScope();
        var key = resourceKey(model.resource());
        return inserted(database.sql("""
                        INSERT INTO arte_ai_model_sharing (resource_key, tenant_id, payload, version) VALUES (:key, :tenant, :payload, 0)
                        """).bind("key", key).bind("tenant", scope.tenantId()).bind("payload", json.write(initial)))
                .then(inserted(database.sql("""
                        INSERT INTO arte_ai_model_use_scope (resource_key, tenant_id, workspace_id) VALUES (:key, :tenant, :space)
                        """).bind("key", key).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())))
                .then(Mono.defer(() -> validateTenantSharing(scope.tenantId(), true)));
    }

    private Mono<Void> validateTenantSharing(String tenant, boolean lock) {
        return validatedTenantSharing(tenant, lock).then();
    }

    private Flux<ModelSharingPolicy> validatedTenantSharing(String tenant, boolean lock) {
        return database.sql("""
                        SELECT payload FROM arte_ai_model_sharing WHERE tenant_id = :tenant ORDER BY resource_key LIMIT 257
                        """ + (lock ? " FOR UPDATE" : "")).bind("tenant", tenant).mapValue(String.class).all().collectList().flatMapMany(rows -> {
            if (rows.size() > 256) return Flux.error(new IllegalStateException("Tenant model policy limit exceeded"));
            return Flux.fromIterable(rows).map(payload -> json.read(payload, ModelSharingPolicy.class)).concatMap(policy -> {
                if (!tenant.equals(policy.resource().tenantId())) return Mono.error(new IllegalStateException("Cross tenant model policy"));
                return sharingPolicy(policy.resource(), lock);
            }, 1);
        });
    }

    static Mono<Void> inserted(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class, failure -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)).then();
    }

    public Mono<ModelAclScope> managedAclScope(Authentication authentication, Scope scope) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current ->
                workspaces.currentSnapshot(current.actor().principal(), scope).flatMap(snapshot -> {
                    var policy = DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot);
                    if (policy != AccessReasonEnum.ALLOWED) return Mono.error(actionDenied(policy));
                    return operations.permitted(current.accountName(), List.of("aiConfiguration:manage", "admin"));
                }).flatMap(allowed -> allowed ? aclScope(scope) : Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED)))));
    }

    public Mono<CommandReceipt<ModelAclScope>> rejectLegacyAclUpdate(Authentication authentication) {
        return transactions.required(() -> identities.requireCurrentActor(authentication))
                .then(Mono.error(new PlatformException(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED, "model-acl-migration")));
    }

    public Mono<CommandReceipt<ModelResourceVersion>> associateLegacyModel(Authentication authentication, Associate command) {
        var ref = command.resource();
        var scope = command.scope();
        var fields = new ArrayList<>(List.of(ref.type().value(), ref.resourceId(), Long.toString(command.expectedVersion()),
                command.binding().id(), command.binding().version(), command.source().name()));
        fields.add(command.catalogRevision() == null ? null : command.catalogRevision().toString());
        String digest = DefaultCommandExecutor.digest(fields);
        return transactions.required(() -> lockManagementModel(authentication, scope, ref).flatMap(locked -> {
            var identity = new CommandIdentity(locked.snapshot().tenant().principal().subjectId(),
                    new CommandScope(scope.tenantId(), scope.workspaceId()), "model:associate", command.meta().operationKey());
            return receipts.findCurrent(identity).flatMap(saved -> replayLegacyAssociation(locked, command, saved, digest))
                    .switchIfEmpty(Mono.defer(() -> requireModelAction(locked, MODEL_PUBLISH).then(Mono.defer(() -> {
                        var model = locked.model();
                        if (model.ownership().workspaceId() == null) return Mono.error(modelManagementError(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
                        if (model.version() != command.expectedVersion()) return Mono.error(modelManagementError(PlatformErrorCodeEnum.VERSION_CONFLICT));
                        if (model.bindingId() != null && !model.bindingId().equals(command.binding().id())) {
                            return Mono.error(modelManagementError(PlatformErrorCodeEnum.INVALID_ARGUMENT));
                        }
                        return Mono.error(new PlatformException(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED, "model-source"));
                    }))));
        }));
    }

    private Mono<CommandReceipt<ModelResourceVersion>> replayLegacyAssociation(LockedModel locked, Associate command,
                                                                                 StoredCommandReceipt saved, String digest) {
        var meta = command.meta();
        if (!digest.equals(saved.requestDigest())) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = saved.receipt();
        if (!"model:version:v1".equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ModelResourceVersion result) || !command.resource().equals(result.resource())
                || !command.binding().equals(result.publication().binding().definition())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        var ref = command.resource();
        var binding = command.binding();
        var key = DefaultCommandExecutor.digest(List.of(ref.tenantId(), binding.type(), binding.id(), binding.version()));
        return requireModelAction(locked, MODEL_PUBLISH).then(Mono.defer(() -> database.sql("""
                        SELECT binding_key, resource_key, tenant_id, binding_id, binding_version, snapshot_digest, payload
                        FROM arte_ai_model_version WHERE binding_key = :key FOR UPDATE
                        """).bind("key", key).map((row, metadata) -> version(ref, resourceKey(ref), row)).one()))
                .filter(result::equals).switchIfEmpty(Mono.error(() -> modelManagementError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)))
                .thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, result,
                        receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private static PlatformException modelManagementError(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "model-management");
    }

    private Mono<ModelAclScope> aclScope(Scope scope) {
        String key = DefaultCommandExecutor.digest(List.of(scope.tenantId(), scope.workspaceId()));
        return database.sql("""
                        SELECT scope_key, tenant_id, workspace_id, payload, version FROM arte_ai_model_acl_scope
                        WHERE scope_key = :key FOR UPDATE
                        """).bind("key", key).map((row, metadata) -> {
            var saved = json.read(row.get("payload", String.class), ModelAclScope.class);
            if (!scope.equals(saved.scope()) || !key.equals(row.get("scope_key", String.class)) || saved.version() != row.get("version", Long.class)
                    || !scope.tenantId().equals(row.get("tenant_id", String.class)) || !scope.workspaceId().equals(row.get("workspace_id", String.class))) {
                throw new IllegalStateException("Corrupt model ACL scope");
            }
            return saved;
        }).one();
    }

    private Mono<ManagedModel> readManagementModel(Authentication authentication, Scope scope, ResourceRef ref, boolean includeActions) {
        return lockManagementModel(authentication, scope, ref).flatMap(locked -> requireModelAction(locked, MODEL_READ)
                .then(includeActions ? modelActions(locked) : Mono.just(List.<String>of()))
                .map(actions -> new ManagedModel(locked.model(), actions)));
    }

    private Mono<LockedModel> lockManagementModel(Authentication authentication, Scope scope, ResourceRef ref) {
        return identities.requireCurrentActor(authentication).flatMap(current -> workspaces.currentSnapshot(current.actor().principal(), scope)
                .flatMap(snapshot -> lockModel(scope, ref, snapshot)));
    }

    Mono<WorkspaceSnapshot> requireValidationAccess(Principal principal, Scope scope, ResourceRef ref) {
        return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> lockModel(scope, ref, snapshot)
                .flatMap(locked -> requireModelAction(locked, MODEL_VALIDATE).thenReturn(snapshot)));
    }

    Mono<LockedModel> lockModel(Scope scope, ResourceRef ref, WorkspaceSnapshot snapshot) {
        return currentModel(database, json, ref).filter(model -> scope.equals(model.managementScope()))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                .flatMap(model -> currentAccess(model).flatMap(root -> acl.currentGrants(ref)
                        .map(grants -> new LockedModel(model, snapshot, root, grants))));
    }

    private Mono<List<String>> modelActions(LockedModel locked) {
        return Flux.fromIterable(MANAGEMENT_ACTIONS).concatMap(action -> requireModelAction(locked, action)
                .thenReturn(action.value()).onErrorResume(PlatformException.class, failure ->
                        failure.getCode() == PlatformErrorCodeEnum.ACCESS_DENIED || failure.getCode() == PlatformErrorCodeEnum.POLICY_DENIED
                                ? Mono.empty() : Mono.error(failure)), 1).collectList().map(List::copyOf);
    }

    Mono<Void> requireModelAction(LockedModel locked, Action action) {
        var policy = ResourceAclSupport.policy(action, locked.snapshot(), false);
        var decision = policy == AccessReasonEnum.ALLOWED ? grantDecision(locked.model(), locked.root(), locked.snapshot(), action, locked.grants(), true)
                : Mono.just(denied(policy));
        return decision.flatMap(verified -> verified.allowed() ? Mono.empty() : Mono.error(actionDenied(verified.reason())));
    }

    public Mono<CommandReceipt<ModelResource>> disableModel(Authentication authentication, Disable command) {
        var ref = command.resource();
        var scope = command.scope();
        var meta = command.meta();
        String digest = DefaultCommandExecutor.digest(List.of(ref.type().value(), ref.resourceId(), Long.toString(command.expectedVersion())));
        return transactions.required(() -> lockManagementModel(authentication, scope, ref).flatMap(locked -> {
            var identity = new CommandIdentity(locked.snapshot().tenant().principal().subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:disable", meta.operationKey());
            return receipts.findCurrent(identity).flatMap(saved -> replayModelDisable(locked, saved, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> requireModelAction(locked, MODEL_DISABLE)
                            .then(Mono.defer(() -> applyModelDisable(locked, command, identity, digest)))));
        }));
    }

    public Mono<CommandReceipt<ModelResource>> setVersionEnabled(Authentication authentication, CommandMeta meta, Scope scope,
                                                                 ResourceRef ref, DefinitionRef binding, long expectedVersion, boolean enabled) {
        binding.requireType("binding");
        var digest = DefaultCommandExecutor.digest(List.of(ref.resourceId(), binding.id(), binding.version(),
                Long.toString(expectedVersion), Boolean.toString(enabled)));
        return transactions.required(() -> lockManagementModel(authentication, scope, ref).flatMap(locked ->
                requireModelAction(locked, MODEL_DISABLE).then(Mono.defer(() -> {
                    var identity = new CommandIdentity(locked.snapshot().tenant().principal().subjectId(),
                            new CommandScope(scope.tenantId(), scope.workspaceId()), MODEL_VERSION_STATE_COMMAND, meta.operationKey());
                    return receipts.findCurrent(identity).map(saved -> {
                        if (!digest.equals(saved.requestDigest())) {
                            throw new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId());
                        }
                        var receipt = saved.receipt();
                        if (!MODEL_DISABLE_RESULT.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                                || !(receipt.value() instanceof ModelResource result) || !ref.equals(result.resource())
                                || result.version() != receipt.resultVersion() || result.versionEnabled(binding) != enabled) {
                            throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                        }
                        return new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                                result, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt());
                    }).switchIfEmpty(Mono.defer(() -> changeVersionState(locked, binding, expectedVersion, enabled, identity, digest)));
                }))));
    }

    private Mono<CommandReceipt<ModelResource>> changeVersionState(LockedModel locked, DefinitionRef binding, long expectedVersion,
                                                                   boolean enabled, CommandIdentity identity, String digest) {
        var model = locked.model();
        if (model.version() != expectedVersion) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        if (model.state() != ModelResource.State.PUBLISHED || !binding.id().equals(model.bindingId())) {
            return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        }
        return version(model.resource(), binding, false).filter(version -> version.publication().source() == ModelPublication.Source.RESOURCE)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND))).flatMap(version -> {
                    var at = PlatformTimes.businessNow(clock);
                    var operation = ids.nextId();
                    if (model.versionEnabled(binding) == enabled) {
                        return saveReceipt(identity, MODEL_DISABLE_RESULT, digest, operation, at, model, model.version());
                    }
                    var disabled = new HashSet<>(model.disabledVersions());
                    if (enabled) disabled.remove(binding.version());
                    else disabled.add(binding.version());
                    var next = new ModelResource(model.resource(), model.ownership(), model.name(), model.createdBy(), model.state(),
                            model.bindingId(), Math.incrementExact(expectedVersion), model.createdAt(), model.managementScope(),
                            disabled, model.latestPublicationVersion());
                    return replaceModel(next, expectedVersion).then(Mono.defer(() -> acl.appendChange(
                                    identity, enabled ? "model:version:enabled" : "model:version:disabled", operation, at, next.version(), ids, outbox,
                                    Map.of("resourceId", model.resource().resourceId(), "bindingVersion", binding.version(), "operationId", operation))))
                            .then(Mono.defer(() -> saveReceipt(identity, MODEL_DISABLE_RESULT, digest, operation, at, next, next.version())));
                });
    }

    private Mono<CommandReceipt<ModelResource>> replayModelDisable(LockedModel locked, StoredCommandReceipt saved, String digest, CommandMeta meta) {
        if (!digest.equals(saved.requestDigest())) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = saved.receipt();
        if (!MODEL_DISABLE_RESULT.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ModelResource result) || !locked.model().resource().equals(result.resource())
                || result.version() != receipt.resultVersion() || result.state() != ModelResource.State.DISABLED) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return requireModelAction(locked, MODEL_DISABLE).thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(),
                CommandDeliveryEnum.REPLAYED, result, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<ModelResource>> applyModelDisable(LockedModel locked, Disable command, CommandIdentity identity, String digest) {
        var model = locked.model();
        if (model.version() != command.expectedVersion()) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        if (model.bindingId() == null) return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        if (model.state() == ModelResource.State.DISABLED) {
            return saveReceipt(identity, MODEL_DISABLE_RESULT, digest, operation, accepted, model, model.version());
        }
        var next = new ModelResource(model.resource(), model.ownership(), model.name(), model.createdBy(), ModelResource.State.DISABLED,
                model.bindingId(), Math.incrementExact(model.version()), model.createdAt(), model.managementScope(),
                model.disabledVersions(), model.latestPublicationVersion());
        return replaceModel(next, model.version())
                .then(Mono.defer(() -> acl.publishChange(locked.root(), locked.snapshot(), identity, "model:disabled", operation,
                        PlatformTimes.businessNow(clock), next.version(), ids, outbox,
                        Map.of("resourceId", model.resource().resourceId(), "operationId", operation))))
                .then(Mono.defer(() -> saveReceipt(identity, MODEL_DISABLE_RESULT, digest, operation, accepted, next, next.version())));
    }

    private Mono<Void> replaceModel(ModelResource next, long expectedVersion) {
        return database.sql("""
                        UPDATE arte_ai_model_resource SET payload = :payload, version = :version
                        WHERE resource_key = :key AND version = :expected
                        """).bind("payload", json.write(next)).bind("version", next.version()).bind("key", resourceKey(next.resource()))
                .bind("expected", expectedVersion).fetch().rowsUpdated().filter(updated -> updated == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .then();
    }

    private static PlatformException actionDenied(AccessReasonEnum reason) {
        return error(switch (reason) {
            case NOT_FOUND -> PlatformErrorCodeEnum.NOT_FOUND;
            case UNKNOWN_ACTION -> PlatformErrorCodeEnum.UNKNOWN_ACTION;
            case POLICY_DENIED -> PlatformErrorCodeEnum.POLICY_DENIED;
            case LIFECYCLE_DENIED -> PlatformErrorCodeEnum.SPACE_READ_ONLY;
            case TENANT_INACTIVE -> PlatformErrorCodeEnum.TENANT_INACTIVE;
            case AUTHORITY_UNAVAILABLE -> PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE;
            default -> PlatformErrorCodeEnum.ACCESS_DENIED;
        });
    }

    private Mono<PageResult<ModelResourceVersion>> versions(ResourceRef ref, PageQuery page) {
        var key = resourceKey(ref);
        return database.sql("""
                        SELECT binding_key FROM arte_ai_model_version WHERE resource_key = :key ORDER BY binding_key LIMIT 10001 FOR UPDATE
                        """).bind("key", key).mapValue(String.class).all().count().flatMap(total -> {
            if (total > 10000) return Mono.error(new IllegalStateException("Model version scan limit exceeded"));
            return database.sql("""
                            SELECT binding_key, resource_key, tenant_id, binding_id, binding_version, snapshot_digest, payload
                            FROM arte_ai_model_version WHERE resource_key = :key ORDER BY binding_key LIMIT :size OFFSET :offset FOR UPDATE
                            """).bind("key", key).bind("size", page.size()).bind("offset", Math.multiplyExact(page.current() - 1, page.size()))
                    .map((row, metadata) -> version(ref, key, row)).all().collectList()
                    .map(versions -> new PageResult<>(page.current(), page.size(), total, versions));
        });
    }

    private ModelResourceVersion version(ResourceRef ref, String key, Row row) {
        return version(json, ref, key, row);
    }

    private static ModelResourceVersion version(PlatformJson json, ResourceRef ref, String key, Row row) {
        var version = json.read(row.get("payload", String.class), ModelResourceVersion.class);
        var binding = new DefinitionRef("binding", row.get("binding_id", String.class), row.get("binding_version", String.class));
        String bindingKey = DefaultCommandExecutor.digest(List.of(ref.tenantId(), binding.type(), binding.id(), binding.version()));
        if (!ref.equals(version.resource()) || !version.publication().binding().definition().equals(binding)
                || !bindingKey.equals(row.get("binding_key", String.class)) || !ref.tenantId().equals(row.get("tenant_id", String.class))
                || !key.equals(row.get("resource_key", String.class)) || !PlatformJson.modelVersionDigest(version).equals(row.get("snapshot_digest", String.class))) {
            throw new PlatformException(PlatformErrorCodeEnum.IDENTITY_CONFLICT, "model-definition");
        }
        return version;
    }

    /**
     * 模型管理页的资源与当前可展示的动作。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 21:30 ✾
     */
    public record ManagedModel(ModelResource resource, List<String> actions) {
    }

    /**
     * 模型管理列表的脱敏元数据、已核验动作和后续候选游标。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 22:45 ✾
     */
    public record ManagedModelList(List<ManagedModel> records, String nextCursor) {
    }

    /**
     * 租户共享策略、脱敏凭据状态和当前范围管理资格。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 21:57 ✾
     */
    public record ManagedSharing(ModelSharingPolicy policy, ModelDrafts.CredentialView credential, boolean mayManageScopes, boolean mayExpand) {
    }

    /**
     * 同一治理事务内已锁定的模型、空间及访问根。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 21:39 ✾
     */
    record LockedModel(ModelResource model, WorkspaceSnapshot snapshot, ResourceAccess root, List<ResourceGrant> grants) {
    }

    public Mono<List<AccessDecision>> check(Authentication authentication, List<AccessRequest> requests) {
        var inputs = List.copyOf(requests);
        if (inputs.isEmpty() || inputs.size() > 100 || inputs.stream().anyMatch(request -> !MODEL.equals(request.resource().type()))) {
            return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        }
        var scopes = inputs.stream().map(request -> request.scope().requireWorkspace()).collect(Collectors.toUnmodifiableSet());
        return transactions.required(() -> identities.requireCurrentActor(authentication)).flatMap(current -> {
            var principal = current.actor().principal();
            return transactions.readOnly(() -> identities.displayName(principal.subjectId())
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.UNAUTHENTICATED)))
                    .then(workspaces.displayWorkspaces(principal, scopes, false))
                    .flatMapMany(facts -> Flux.fromIterable(inputs)
                            .concatMap(request -> prepareDecision(request, facts.getOrDefault(request.scope().requireWorkspace(), Mono.empty())), 1))
                    .collectList().map(List::copyOf));
        });
    }

    public Mono<AccessDecision> checkInSnapshot(AccessRequest request, WorkspaceSnapshot snapshot) {
        return prepareDecision(request, Mono.just(snapshot));
    }

    private Mono<AccessDecision> prepareDecision(AccessRequest request, Mono<WorkspaceSnapshot> facts) {
        var action = request.action();
        var definition = ACTIONS.find(action);
        if (definition.isEmpty()) return Mono.just(denied(AccessReasonEnum.UNKNOWN_ACTION));
        if (!definition.orElseThrow().resourceTypes().contains(MODEL)) return Mono.just(denied(AccessReasonEnum.ACTION_NOT_GRANTED));
        var scope = request.scope().requireWorkspace();
        var ref = request.resource();
        return facts.flatMap(snapshot -> model(database, json, ref, false).filter(model -> inScope(scope, model)).flatMap(model ->
                        acl.access(model.descriptor(), false).flatMap(root -> checkDecision(model, root, snapshot, action))))
                .switchIfEmpty(Mono.fromSupplier(() -> denied(AccessReasonEnum.NOT_FOUND)))
                .onErrorResume(PlatformException.class, failure -> Mono.just(denied(switch (failure.getCode()) {
                    case UNAUTHENTICATED, ACCESS_DENIED -> AccessReasonEnum.SUBJECT_INACTIVE;
                    case TENANT_INACTIVE -> AccessReasonEnum.TENANT_INACTIVE;
                    case NOT_FOUND -> AccessReasonEnum.NOT_FOUND;
                    case SPACE_CLOSING, SPACE_READ_ONLY -> AccessReasonEnum.LIFECYCLE_DENIED;
                    default -> AccessReasonEnum.AUTHORITY_UNAVAILABLE;
                })))
                .onErrorResume(failure -> Mono.just(denied(AccessReasonEnum.AUTHORITY_UNAVAILABLE)));
    }

    private Mono<AccessDecision> checkDecision(ModelResource model, ResourceAccess root, WorkspaceSnapshot snapshot, Action action) {
        var policy = ResourceAclSupport.policy(action, snapshot, false);
        if (policy != AccessReasonEnum.ALLOWED) return Mono.just(denied(policy));
        return acl.grants(root.resource(), false).flatMap(grants -> grantDecision(model, root, snapshot, action, grants, false));
    }

    private Mono<AccessDecision> grantDecision(ModelResource model, ResourceAccess root, WorkspaceSnapshot snapshot, Action action,
                                              List<ResourceGrant> grants, boolean lock) {
        if (!allowed(root, snapshot, grants, action)) return Mono.just(denied(AccessReasonEnum.ACTION_NOT_GRANTED));
        if (!MODEL_USE.equals(action)) return Mono.just(verified(model, root, snapshot));
        if (model.state() != ModelResource.State.PUBLISHED) return Mono.just(denied(AccessReasonEnum.DOMAIN_DENIED));
        if (model.ownership().workspaceId() == null) {
            return modelScopeAllows(model, snapshot.workspace().scope(), lock)
                    .map(allowed -> allowed ? verified(model, root, snapshot) : denied(AccessReasonEnum.DOMAIN_DENIED));
        }
        return Mono.just(verified(model, root, snapshot));
    }

    private AccessDecision verified(ModelResource model, ResourceAccess root, WorkspaceSnapshot snapshot) {
        var previous = snapshot.verified().versions();
        var versions = new AuthorizationVersions(previous.tenantEpoch(), previous.workspaceEpoch(), previous.tenantMembershipGeneration(),
                previous.tenantMembershipVersion(), previous.workspaceMembershipGeneration(), previous.workspaceMembershipVersion(),
                root.aclVersion(), model.version());
        return new AccessDecision(true, AccessReasonEnum.ALLOWED, versions, clock.instant());
    }

    private AccessDecision denied(AccessReasonEnum reason) {
        return new AccessDecision(false, reason, null, clock.instant());
    }

    private <T> Mono<T> withManagedAcl(Authentication authentication, Scope scope, ResourceRef ref,
                                       BiFunction<ResourceAccess, List<ResourceGrant>, T> result) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current ->
                workspaces.currentSnapshot(current.actor().principal(), scope).flatMap(snapshot -> currentAccess(scope, ref)
                        .flatMap(root -> {
                            var decision = ResourceAclSupport.policy(RESOURCE_ACCESS_MANAGE, snapshot, false);
                            if (decision != AccessReasonEnum.ALLOWED) {
                                return Mono.error(error(decision == AccessReasonEnum.LIFECYCLE_DENIED
                                        ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED));
                            }
                            return acl.currentGrants(ref).map(grants -> {
                                if (!allowed(root, snapshot, grants, RESOURCE_ACCESS_MANAGE)) throw error(PlatformErrorCodeEnum.ACCESS_DENIED);
                                return result.apply(root, grants);
                            });
                        }))));
    }

    private Mono<ResourceAccess> currentAccess(Scope scope, ResourceRef ref) {
        return scopedModel(scope, ref).flatMap(this::currentAccess);
    }

    Mono<ModelResource> scopedModel(Scope scope, ResourceRef ref) {
        return currentModel(database, json, ref).filter(model -> inScope(scope, model))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private static boolean inScope(Scope scope, ModelResource model) {
        var ownership = model.ownership();
        return scope.tenantId().equals(ownership.tenantId())
                && (ownership.workspaceId() == null || ownership.workspaceId().equals(scope.workspaceId()));
    }

    private Mono<ResourceAccess> currentAccess(ModelResource model) {
        return acl.currentAccess(model.descriptor()).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    Mono<ModelResource> requireCurrentUse(WorkspaceSnapshot snapshot, ResourceRef ref) {
        return scopedModel(snapshot.workspace().scope(), ref).flatMap(model -> requireCurrentAction(snapshot, model, MODEL_USE).thenReturn(model));
    }

    Mono<Boolean> allowsCurrentAction(WorkspaceSnapshot snapshot, ModelResource model, Action action) {
        return requireCurrentAction(snapshot, model, action).thenReturn(true).onErrorResume(PlatformException.class, failure -> switch (failure.getCode()) {
            case ACCESS_DENIED, POLICY_DENIED, NOT_FOUND, SPACE_READ_ONLY, SPACE_CLOSING -> Mono.just(false);
            default -> Mono.error(failure);
        });
    }

    private Mono<Void> requireCurrentAction(WorkspaceSnapshot snapshot, ModelResource model, Action action) {
        return currentAccess(model).flatMap(root -> acl.currentGrants(model.resource()).flatMap(grants ->
                requireAction(model, root, snapshot, grants, action)));
    }

    private boolean allowed(ResourceAccess root, WorkspaceSnapshot snapshot, List<ResourceGrant> grants, Action action) {
        var now = clock.instant();
        return grants.stream().anyMatch(grant -> action.equals(grant.action()) && grant.source() != GrantSourceEnum.COLLECTION
                && ResourceAclSupport.matches(grant, root, snapshot, now));
    }

    public Mono<CommandReceipt<GrantResult>> grant(Authentication authentication, GrantResource command) {
        var scope = command.scope();
        var meta = command.meta();
        var ref = command.resource();
        var related = command.recipient() instanceof GrantRecipient.Subject subject ? List.of(subject.subjectId()) : List.<String>of();
        String digest = DefaultCommandExecutor.digest(DefaultResourceAccessService.grantFields(command));
        var requested = command.actions().stream().sorted(Comparator.comparing(Action::value)).toList();
        return transactions.required(() -> identities.requireCurrentActorAndLockSubjects(authentication, related).flatMap(actors -> {
            var principal = actors.actor().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "resource:grant", meta.operationKey());
            return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> scopedModel(scope, ref).flatMap(model ->
                    currentAccess(model).flatMap(root -> acl.currentGrants(ref).flatMap(grants -> grantPermission(model, root, snapshot, grants, requested)
                            .flatMap(manager -> receipts.findCurrent(identity).flatMap(saved -> R2dbcResourceAcl.replayGrant(saved, ref, digest, meta))
                                    .switchIfEmpty(Mono.defer(() -> {
                                        if (root.aclVersion() != command.expectedAclVersion()) {
                                            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                                        }
                                        boolean expands = model.ownership().workspaceId() == null && requested.contains(MODEL_USE);
                                        return forbidLegacyExpansion(scope.tenantId(), !expands).then(acl.resolveRecipient(snapshot,
                                                        root.ownership().workspaceId() == null, command.recipient(), actors.principals(), command.expiresAt()))
                                                .flatMap(target -> applyGrant(command, root, snapshot, identity, digest, requested, target,
                                                        manager ? GrantSourceEnum.MANAGEMENT : GrantSourceEnum.SHARE));
                                    })))))));
        }));
    }

    private Mono<Boolean> grantPermission(ModelResource model, ResourceAccess root, WorkspaceSnapshot snapshot, List<ResourceGrant> grants,
                                           List<Action> actions) {
        boolean manager = ResourceAclSupport.policy(RESOURCE_ACCESS_MANAGE, snapshot, false) == AccessReasonEnum.ALLOWED
                && allowed(root, snapshot, grants, RESOURCE_ACCESS_MANAGE);
        return (manager ? Mono.<Void>empty() : requireAction(model, root, snapshot, grants, MODEL_SHARE))
                .thenMany(Flux.fromIterable(actions).concatMap(action -> {
                    var definition = ACTIONS.find(action).orElseThrow(() -> error(PlatformErrorCodeEnum.UNKNOWN_ACTION));
                    if (!definition.resourceTypes().contains(model.resource().type()) || !manager && !definition.shareDelegable()) {
                        return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                    }
                    return requireAction(model, root, snapshot, grants, action);
                }, 1)).then().thenReturn(manager);
    }

    private Mono<Void> requireAction(ModelResource model, ResourceAccess root, WorkspaceSnapshot snapshot, List<ResourceGrant> grants, Action action) {
        var policy = ResourceAclSupport.policy(action, snapshot, false);
        if (policy == AccessReasonEnum.LIFECYCLE_DENIED) return Mono.error(error(PlatformErrorCodeEnum.SPACE_READ_ONLY));
        if (policy == AccessReasonEnum.POLICY_DENIED) return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
        if (!allowed(root, snapshot, grants, action)) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
        if (!MODEL_USE.equals(action)) return Mono.empty();
        if (model.state() != ModelResource.State.PUBLISHED) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
        return model.ownership().workspaceId() == null ? requireModelUseScope(model, snapshot.workspace().scope()) : Mono.empty();
    }

    private Mono<Void> requireModelUseScope(ModelResource model, Scope scope) {
        return modelScopeAllows(model, scope, true).flatMap(allowed ->
                allowed ? Mono.empty() : Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED)));
    }

    private Mono<Boolean> modelScopeAllows(ModelResource model, Scope scope, boolean lock) {
        if (!sharingEnabled) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        return sharingPolicy(model.resource(), lock).map(policy -> policy.workspaceIds().contains(scope.workspaceId()));
    }

    Mono<ModelSharingPolicy> sharingPolicy(ResourceRef ref, boolean lock) {
        String key = resourceKey(ref);
        return database.sql("""
                        SELECT resource_key, tenant_id, payload, version FROM arte_ai_model_sharing WHERE resource_key = :key
                        """ + (lock ? " FOR UPDATE" : "")).bind("key", key).map((row, metadata) -> {
            var policy = json.read(row.get("payload", String.class), ModelSharingPolicy.class);
            if (!ref.equals(policy.resource()) || !key.equals(row.get("resource_key", String.class))
                    || !ref.tenantId().equals(row.get("tenant_id", String.class)) || policy.version() != row.get("version", Long.class)) {
                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }
            return policy;
        }).one().switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)))
                .flatMap(policy -> database.sql("""
                                SELECT tenant_id, workspace_id FROM arte_ai_model_use_scope WHERE resource_key = :key ORDER BY workspace_id
                                """ + (lock ? " FOR UPDATE" : "")).bind("key", key).map((row, metadata) ->
                                new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)))
                        .all().collectList().map(scopes -> {
                            if (scopes.stream().anyMatch(indexed -> !ref.tenantId().equals(indexed.tenantId()))
                                    || !scopes.stream().map(Scope::workspaceId).collect(Collectors.toSet()).equals(policy.workspaceIds())) {
                                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                            }
                            return policy;
                        }));
    }

    private Mono<CommandReceipt<GrantResult>> applyGrant(GrantResource command, ResourceAccess root, WorkspaceSnapshot snapshot,
                                                         CommandIdentity identity, String digest, List<Action> actions, GrantTarget target,
                                                         GrantSourceEnum source) {
        var at = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var ref = root.resource();
        return Flux.fromIterable(actions).concatMap(action -> {
            var grant = new ResourceGrant(ids.nextId(), ref, target, action, GrantStateEnum.ACTIVE, command.expiresAt(),
                    source, operation, identity.actorSubjectId(), PlatformTimes.businessNow(clock), 0);
            return acl.insertGrant(grant).thenReturn(DefaultResourceAccessService.view(grant));
        }, 1).collectList().flatMap(grants -> acl.advance(root).flatMap(version ->
                publishChange(root, snapshot, identity, "resource:granted", operation, at, version)
                        .then(Mono.defer(() -> saveReceipt(identity, "resource:grant:v1", digest, operation, at,
                                new GrantResult(List.copyOf(grants), version), version)))));
    }

    public Mono<CommandReceipt<AccessView>> changeVisibility(Authentication authentication, ChangeVisibility command) {
        var scope = command.scope();
        var meta = command.meta();
        var ref = command.resource();
        String digest = DefaultCommandExecutor.digest(DefaultResourceAccessService.changeVisibilityFields(command));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "resource:visibility", meta.operationKey());
            return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> scopedModel(scope, ref).flatMap(model ->
                    currentAccess(model).flatMap(root -> acl.currentGrants(ref).flatMap(grants ->
                            requireAction(model, root, snapshot, grants, RESOURCE_ACCESS_MANAGE).then(receipts.findCurrent(identity))
                                    .flatMap(saved -> replayVisibility(saved, ref, digest, meta))
                                    .switchIfEmpty(Mono.defer(() -> applyVisibility(model, root, snapshot, grants, command, identity, digest)))))));
        }));
    }

    private Mono<CommandReceipt<AccessView>> applyVisibility(ModelResource model, ResourceAccess root, WorkspaceSnapshot snapshot,
                                                             List<ResourceGrant> grants, ChangeVisibility command, CommandIdentity identity,
                                                             String digest) {
        if (root.aclVersion() != command.expectedAclVersion()) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        var at = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var ref = root.resource();
        var seen = new HashMap<GrantTarget, Set<Action>>();
        return Flux.fromIterable(command.sharedGrants()).concatMap(shared ->
                        acl.resolveRecipient(snapshot, root.ownership().workspaceId() == null, shared.recipient(), Map.of(), shared.expiresAt())
                                .flatMapMany(target -> Flux.fromIterable(shared.actions()).concatMap(action -> {
                                    var definition = ACTIONS.find(action).orElseThrow(() -> error(PlatformErrorCodeEnum.UNKNOWN_ACTION));
                                    if (!definition.resourceTypes().contains(ref.type()) || !definition.shareDelegable()) {
                                        return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                                    }
                                    return requireAction(model, root, snapshot, grants, action).then(Mono.fromSupplier(() -> {
                                        if (!seen.computeIfAbsent(target, ignored -> new HashSet<>()).add(action)) {
                                            throw error(PlatformErrorCodeEnum.INVALID_ARGUMENT);
                                        }
                                        return new ResourceGrant(ids.nextId(), ref, target, action, GrantStateEnum.ACTIVE, shared.expiresAt(),
                                                GrantSourceEnum.SHARE, ResourceAclSupport.VISIBILITY_SOURCE + operation,
                                                identity.actorSubjectId(), PlatformTimes.businessNow(clock), 0);
                                    }));
                                }, 1)), 1).collectList()
                .flatMap(pending -> {
                    var visibilityGrants = grants.stream().filter(grant -> grant.state() == GrantStateEnum.ACTIVE
                            && grant.source() == GrantSourceEnum.SHARE && grant.sourceOperationId().startsWith(ResourceAclSupport.VISIBILITY_SOURCE)).toList();
                    boolean expands = model.ownership().workspaceId() == null && pending.stream().filter(grant -> grant.action().equals(MODEL_USE))
                            .anyMatch(next -> visibilityGrants.stream().noneMatch(old -> old.action().equals(next.action())
                                    && old.target().equals(next.target()) && (old.expiresAt() == null
                                    || next.expiresAt() != null && !next.expiresAt().isAfter(old.expiresAt()))));
                    return forbidLegacyExpansion(ref.tenantId(), !expands).thenMany(Flux.fromIterable(visibilityGrants))
                            .concatMap(acl::revokeGrant, 1).thenMany(Flux.fromIterable(pending).concatMap(acl::insertGrant, 1)).then();
                })
                .then(Mono.defer(() -> acl.advance(root, command.visibility())))
                .flatMap(version -> publishChange(root, snapshot, identity, "resource:visibility:changed", operation, at, version)
                        .then(Mono.defer(() -> saveReceipt(identity, "resource:access:v1", digest, operation, at,
                                new AccessView(ref, root.ownership(), command.visibility(), version), version))));
    }

    private static Mono<CommandReceipt<AccessView>> replayVisibility(StoredCommandReceipt stored, ResourceRef ref, String digest,
                                                                     CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!"resource:access:v1".equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof AccessView value) || !ref.equals(value.resource()) || receipt.resultVersion() != value.aclVersion()) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, value,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    public Mono<CommandReceipt<Void>> revoke(Authentication authentication, RevokeGrant command) {
        var scope = command.scope();
        var meta = command.meta();
        var ref = command.resource();
        String digest = DefaultCommandExecutor.digest(DefaultResourceAccessService.revokeFields(command));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "resource:revoke", meta.operationKey());
            return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> currentAccess(scope, ref).flatMap(root ->
                    requireRevocation(root, snapshot, command).then(receipts.findCurrent(identity))
                            .flatMap(saved -> R2dbcResourceAcl.replayRevocation(saved, digest, meta))
                            .switchIfEmpty(Mono.defer(() -> applyRevocation(root, snapshot, command, identity, digest)))));
        }));
    }

    private Mono<Void> requireRevocation(ResourceAccess root, WorkspaceSnapshot snapshot, RevokeGrant command) {
        var managerPolicy = ResourceAclSupport.policy(RESOURCE_ACCESS_MANAGE, snapshot, false);
        var manager = managerPolicy == AccessReasonEnum.ALLOWED
                ? acl.currentGrants(root.resource()).map(grants -> allowed(root, snapshot, grants, RESOURCE_ACCESS_MANAGE)) : Mono.just(false);
        return manager.flatMap(manages -> {
            if (manages || root.ownership().workspaceId() != null
                    && DefaultRolePermissions.workspace(WORKSPACE_RESOURCE_GOVERN, snapshot) == AccessReasonEnum.ALLOWED) {
                return Mono.empty();
            }
            var sharePolicy = ResourceAclSupport.policy(MODEL_SHARE, snapshot, false);
            if (sharePolicy == AccessReasonEnum.LIFECYCLE_DENIED) return Mono.error(error(PlatformErrorCodeEnum.SPACE_READ_ONLY));
            return acl.currentGrants(root.resource()).filter(grants -> allowed(root, snapshot, grants, MODEL_SHARE))
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)))
                    .then(acl.currentGrant(root.resource(), command.grantId()))
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                    .filter(grant -> grant.source() == GrantSourceEnum.SHARE && grant.issuedBy().equals(snapshot.verified().principal().subjectId())
                            && !grant.sourceOperationId().startsWith(ResourceAclSupport.VISIBILITY_SOURCE))
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED))).then();
        });
    }

    private Mono<CommandReceipt<Void>> applyRevocation(ResourceAccess root, WorkspaceSnapshot snapshot, RevokeGrant command,
                                                       CommandIdentity identity, String digest) {
        if (root.aclVersion() != command.expectedAclVersion()) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        var at = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return acl.currentGrant(root.resource(), command.grantId()).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                .filter(grant -> grant.state() == GrantStateEnum.ACTIVE && grant.version() == command.expectedGrantVersion())
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT))).flatMap(acl::revokeGrant)
                .then(Mono.defer(() -> acl.advance(root)))
                .flatMap(version -> publishChange(root, snapshot, identity, "resource:revoked", operation, at, version)
                        .then(Mono.defer(() -> saveReceipt(identity, "resource:void:v1", digest, operation, at, null, version))));
    }

    private Mono<Void> publishChange(ResourceAccess root, WorkspaceSnapshot snapshot, CommandIdentity identity, String event,
                                     String operation, Instant at, long version) {
        return acl.publishChange(root, snapshot, identity, event, operation, at, version, ids, outbox);
    }

    private <T> Mono<CommandReceipt<T>> saveReceipt(CommandIdentity identity, String schema, String digest, String operation, Instant at,
                                                    T result, long version) {
        return acl.saveApplied(receipts, identity, schema, digest, operation, at, result, version);
    }

    static Mono<ModelResource> currentModel(DatabaseClient database, PlatformJson json, ResourceRef ref) {
        return model(database, json, ref, true);
    }

    static Mono<Map<ResourceRef, ModelResource>> lockModels(DatabaseClient database, PlatformJson json, List<ResourceRef> refs) {
        return readModels(database, json, refs, true);
    }

    private static Mono<Map<ResourceRef, ModelResource>> readModels(DatabaseClient database, PlatformJson json,
                                                                  List<ResourceRef> refs, boolean lock) {
        if (refs.isEmpty()) return Mono.just(Map.of());
        var byKey = new LinkedHashMap<String, ResourceRef>();
        for (var ref : refs) {
            var previous = byKey.putIfAbsent(resourceKey(ref), ref);
            if (previous != null && !previous.equals(ref)) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        if (byKey.size() == 1) {
            var ref = byKey.values().iterator().next();
            return model(database, json, ref, lock).map(model -> Map.of(ref, model))
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
        }
        return database.sql("""
                        SELECT resource_key, tenant_id, resource_id, workspace_id, payload, version
                        FROM arte_ai_model_resource WHERE resource_key IN (:keys)
                        ORDER BY resource_key
                        """ + (lock ? " FOR UPDATE" : "")).bind("keys", byKey.keySet())
                .map((row, metadata) -> {
                    var ref = byKey.get(row.get("resource_key", String.class));
                    if (ref == null) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    return decodeModel(json, ref, row);
                }).all().collectMap(ModelResource::resource)
                .map(models -> {
                    if (models.size() != byKey.size()) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    return models;
                });
    }

    private static Mono<ModelResource> model(DatabaseClient database, PlatformJson json, ResourceRef ref, boolean lock) {
        return database.sql("""
                        SELECT resource_key, tenant_id, resource_id, workspace_id, payload, version
                        FROM arte_ai_model_resource WHERE resource_key = :key
                        """ + (lock ? " FOR UPDATE" : "")).bind("key", resourceKey(ref))
                .map((row, metadata) -> decodeModel(json, ref, row)).one();
    }

    private static ModelResource decodeModel(PlatformJson json, ResourceRef ref, Row row) {
        var model = json.read(row.get("payload", String.class), ModelResource.class);
        if (!ref.equals(model.resource()) || !resourceKey(ref).equals(row.get("resource_key", String.class))
                || !ref.tenantId().equals(row.get("tenant_id", String.class)) || !ref.resourceId().equals(row.get("resource_id", String.class))
                || !model.managementScope().workspaceId().equals(row.get("workspace_id", String.class))
                || model.version() != row.get("version", Long.class)) {
            throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
        }
        return model;
    }

    static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-acl");
    }
}
