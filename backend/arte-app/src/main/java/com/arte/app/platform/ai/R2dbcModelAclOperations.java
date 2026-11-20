package com.arte.app.platform.ai;

import com.arte.ainew.pojo.model.ModelResource;
import com.arte.ainew.pojo.model.ModelSharingPolicy;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.access.DefaultActionRegistry;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.GrantRecipient;
import com.arte.core.pojo.access.GrantTarget;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceAccessCommands.ChangeVisibility;
import com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant;
import com.arte.core.pojo.access.ResourceAccessCommands.GrantResource;
import com.arte.core.pojo.access.ResourceAccessViews.AccessView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantResult;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.platform.AuthorizationVersions;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.MODEL_SHARE;
import static com.arte.core.constant.platform.PlatformActions.MODEL_USE;
import static com.arte.core.constant.platform.PlatformActions.RESOURCE_ACCESS_MANAGE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_RESOURCE_GOVERN;
import static com.arte.core.constant.platform.PlatformResourceTypes.MODEL;

/**
 * 在当前主体治理门控内读取和变更模型 ACL。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 15:03 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "platform.identity.enabled", "platform.persistence.enabled", "platform.workspace.enabled"},
        havingValue = "true")
public final class R2dbcModelAclOperations {
    private static final DefaultActionRegistry ACTIONS = DefaultActionRegistry.standard();
    private final DatabaseClient database;
    private final PlatformJson json;
    private final Clock clock;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcResourceAcl acl;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final boolean sharingEnabled;

    public R2dbcModelAclOperations(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                   PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock, R2dbcCommandReceiptStore receipts,
                                   PublicOutboxStore outbox, PlatformIdGenerator ids,
                                   @Value("${arte.ai-new-model-sharing.enabled:false}") boolean sharingEnabled) {
        this.database = database;
        this.json = json;
        this.clock = clock;
        this.transactions = transactions;
        this.identities = identities;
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

    public Mono<PageResult<GrantView>> list(Authentication authentication, Scope scope, ResourceRef ref, PageQuery query) {
        return withManagedAcl(authentication, scope, ref, (root, grants) -> {
            long offset = Math.multiplyExact(query.current() - 1, query.size());
            var page = grants.stream().skip(offset).limit(query.size()).map(DefaultResourceAccessService::view).toList();
            return new PageResult<>(query.current(), query.size(), grants.size(), page);
        });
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
        return acl.grants(root.resource(), false).flatMap(grants -> {
            if (!allowed(root, snapshot, grants, action)) {
                return Mono.just(denied(AccessReasonEnum.ACTION_NOT_GRANTED));
            }
            if (!MODEL_USE.equals(action)) return Mono.just(verified(model, root, snapshot));
            if (model.state() != ModelResource.State.PUBLISHED) return Mono.just(denied(AccessReasonEnum.DOMAIN_DENIED));
            if (model.ownership().workspaceId() == null) {
                return modelScopeAllows(model, snapshot.workspace().scope(), false)
                        .map(allowed -> allowed ? verified(model, root, snapshot) : denied(AccessReasonEnum.DOMAIN_DENIED));
            }
            return Mono.just(verified(model, root, snapshot));
        });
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

    private Mono<ModelResource> scopedModel(Scope scope, ResourceRef ref) {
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
                            .flatMap(manager -> receipts.findCurrent(identity).flatMap(saved -> replayGrant(saved, ref, digest, meta))
                                    .switchIfEmpty(Mono.defer(() -> {
                                        if (root.aclVersion() != command.expectedAclVersion()) {
                                            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                                        }
                                        return acl.resolveRecipient(snapshot, root.ownership().workspaceId() == null, command.recipient(),
                                                        actors.principals(), command.expiresAt())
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
        var ref = model.resource();
        String key = resourceKey(ref);
        return database.sql("""
                        SELECT resource_key, tenant_id, payload, version FROM arte_ai_model_sharing WHERE resource_key = :key
                        """ + (lock ? " FOR UPDATE" : "")).bind("key", key).map((row, metadata) -> {
            var policy = json.read(row.get("payload", String.class), ModelSharingPolicy.class);
            if (!ref.equals(policy.resource()) || !key.equals(row.get("resource_key", String.class))
                    || !scope.tenantId().equals(row.get("tenant_id", String.class)) || policy.version() != row.get("version", Long.class)) {
                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }
            return policy;
        }).one().switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)))
                .flatMap(policy -> database.sql("""
                                SELECT tenant_id, workspace_id FROM arte_ai_model_use_scope WHERE resource_key = :key ORDER BY workspace_id
                                """ + (lock ? " FOR UPDATE" : "")).bind("key", key).map((row, metadata) ->
                                new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)))
                        .all().collectList().map(scopes -> {
                            if (scopes.stream().anyMatch(indexed -> !scope.tenantId().equals(indexed.tenantId()))
                                    || !scopes.stream().map(Scope::workspaceId).collect(Collectors.toSet()).equals(policy.workspaceIds())) {
                                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                            }
                            return policy.workspaceIds().contains(scope.workspaceId());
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

    private static Mono<CommandReceipt<GrantResult>> replayGrant(StoredCommandReceipt stored, ResourceRef ref, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!"resource:grant:v1".equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof GrantResult value) || receipt.resultVersion() != value.aclVersion()
                || value.grants().stream().anyMatch(grant -> !ref.equals(grant.resource()))) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, value,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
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
                .flatMap(pending -> Flux.fromIterable(grants)
                        .filter(grant -> grant.state() == GrantStateEnum.ACTIVE && grant.source() == GrantSourceEnum.SHARE
                                && grant.sourceOperationId().startsWith(ResourceAclSupport.VISIBILITY_SOURCE))
                        .concatMap(acl::revokeGrant, 1).thenMany(Flux.fromIterable(pending).concatMap(acl::insertGrant, 1)).then())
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
                            .flatMap(saved -> replayRevocation(saved, digest, meta))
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

    private static Mono<CommandReceipt<Void>> replayRevocation(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!"resource:void:v1".equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || receipt.value() != null) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, null,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<Void> publishChange(ResourceAccess root, WorkspaceSnapshot snapshot, CommandIdentity identity, String event,
                                     String operation, Instant at, long version) {
        var scope = identity.scope();
        var resource = root.resource();
        return bumpAuthorizationEpoch(root, snapshot).then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), scope,
                        event, 1, version, at, Map.of("resourceType", resource.type().value(), "resourceId", resource.resourceId(), "operationId", operation)))))
                .then(Mono.defer(() -> database.sql("""
                        INSERT INTO arte_platform_audit (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                        VALUES (:id, :actor, :tenant, :workspace, :action, :operation, '', :seconds, :nanos)
                        """).bind("id", ids.nextId()).bind("actor", identity.actorSubjectId()).bind("tenant", scope.tenantId())
                        .bind("workspace", scope.workspaceId()).bind("action", event).bind("operation", operation)
                        .bind("seconds", at.getEpochSecond()).bind("nanos", at.getNano()).then()));
    }

    private Mono<Void> bumpAuthorizationEpoch(ResourceAccess root, WorkspaceSnapshot snapshot) {
        DatabaseClient.GenericExecuteSpec update;
        if (root.ownership().workspaceId() == null) {
            var tenant = snapshot.tenant().tenant();
            update = database.sql("""
                            UPDATE arte_platform_tenant SET version = version + 1, auth_epoch = auth_epoch + 1, updated_at = :time
                            WHERE id = :tenant AND version = :current
                            """).bind("tenant", tenant.id()).bind("current", tenant.version())
                    .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, tenant.updatedAt())));
        } else {
            var workspace = snapshot.workspace();
            update = database.sql("""
                            UPDATE arte_platform_workspace SET version = version + 1, auth_epoch = auth_epoch + 1, updated_at = :time
                            WHERE tenant_id = :tenant AND id = :workspace AND version = :current
                            """).bind("tenant", workspace.scope().tenantId()).bind("workspace", workspace.scope().workspaceId())
                    .bind("current", workspace.version()).bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, workspace.updatedAt())));
        }
        return update.fetch().rowsUpdated().filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT))).then();
    }

    private <T> Mono<CommandReceipt<T>> saveReceipt(CommandIdentity identity, String schema, String digest, String operation, Instant at,
                                                    T result, long version) {
        var saved = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED, result, version,
                at, PlatformTimes.notBefore(clock, at));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, schema, saved, 0)).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT))).thenReturn(saved);
    }

    static Mono<ModelResource> currentModel(DatabaseClient database, PlatformJson json, ResourceRef ref) {
        return model(database, json, ref, true);
    }

    private static Mono<ModelResource> model(DatabaseClient database, PlatformJson json, ResourceRef ref, boolean lock) {
        String key = resourceKey(ref);
        return database.sql("""
                        SELECT resource_key, tenant_id, resource_id, workspace_id, payload, version
                        FROM arte_ai_model_resource WHERE resource_key = :key
                        """ + (lock ? " FOR UPDATE" : "")).bind("key", key).map((row, metadata) -> {
            var model = json.read(row.get("payload", String.class), ModelResource.class);
            if (!ref.equals(model.resource()) || !key.equals(row.get("resource_key", String.class))
                    || !ref.tenantId().equals(row.get("tenant_id", String.class)) || !ref.resourceId().equals(row.get("resource_id", String.class))
                    || !model.managementScope().workspaceId().equals(row.get("workspace_id", String.class))
                    || model.version() != row.get("version", Long.class)) {
                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }
            return model;
        }).one();
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-acl");
    }
}
