package com.arte.app.platform.ai;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.control.BudgetAccountQueryService;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.budget.BudgetCommands;
import com.arte.ainew.pojo.budget.Reconciliation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.spi.auth.BudgetReconciliationAccess;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.GrantRecipient;
import com.arte.core.pojo.access.ResourceAccessCommands.GrantResource;
import com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant;
import com.arte.core.pojo.access.ResourceAccessViews.AccessView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantResult;
import com.arte.core.pojo.access.GrantTarget;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;
import static com.arte.app.platform.persistence.PlatformJson.resourceGrantSourceKey;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.BUDGET_ACCOUNT_RECONCILE;
import static com.arte.core.constant.platform.PlatformActions.BUDGET_ACCOUNT_ASSIGN_RECONCILER;
import static com.arte.core.constant.platform.PlatformResourceTypes.BUDGET_ACCOUNT;

/**
 * 在人工核对实际事务内按现有顺序锁定当前操作者、两级成员及预算账户授权。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 18:58 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "platform.identity.enabled", "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
public final class R2dbcBudgetReviewAuthorization implements BudgetReconciliationAccess {
    private static final int MAX_GRANTS = 10_000;
    private final DatabaseClient database;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcBudgetSettlementService budgets;
    private final R2dbcWorkspaceAccessStore workspace;
    private final R2dbcCurrentOperations operations;
    private final PublicTransactionRunner transactions;
    private final R2dbcResourceAcl acl;
    private final PlatformJson json;
    private final Clock clock;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;

    public R2dbcBudgetReviewAuthorization(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                          R2dbcBudgetSettlementService budgets, @Qualifier("newAiClock") Clock clock,
                                          R2dbcCommandReceiptStore receipts, PublicOutboxStore outbox, PlatformIdGenerator ids) {
        this.database = database;
        this.identities = identities;
        this.budgets = budgets;
        this.json = new PlatformJson();
        this.workspace = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.operations = new R2dbcCurrentOperations(database);
        this.transactions = transactions;
        this.acl = new R2dbcResourceAcl(database, json, clock);
        this.clock = clock;
        this.receipts = receipts;
        this.outbox = outbox;
        this.ids = ids;
    }

    @Override
    public Mono<Permit> authorize(ResourceRef ref, ExecutionContext actor, boolean submitting) {
        return Mono.defer(() -> {
            Duration remaining = Duration.between(clock.instant(), actor.deadline());
            if (!remaining.isPositive() || !BUDGET_ACCOUNT.equals(ref.type()) || !ref.tenantId().equals(actor.authorization().tenantId()))
                return Mono.error(denied());
            return transactions.required(() -> budgets.reviewAccount(ref.resourceId())
                            .switchIfEmpty(Mono.error(R2dbcBudgetReviewAuthorization::denied))
                            .flatMap(account -> {
                                Permit permit = new ReviewPermit(account, ref, submitting, actor);
                                return lockScope(permit, actor).flatMap(scope -> requireCurrent(permit, actor, scope, submitting))
                                        .thenReturn(permit);
                            })).timeout(remaining).onErrorMap(PlatformException.class, failure ->
                            failure.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE ? failure : denied());
        });
    }

    @Override
    public Mono<Handling> handling(BudgetCommands.Account supplied, ExecutionContext context, boolean budgetAdmin) {
        var ref = BudgetAccountQueryService.accountRef(supplied);
        var owner = ExecutionOwners.from(context);
        var scope = new Scope(owner.tenantId(), owner.workspaceId());
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        return transactions.readOnly(() -> budgets.reviewAccount(ref.resourceId())
                .filter(account -> account.owner().equals(owner) && ref.equals(BudgetAccountQueryService.accountRef(account)))
                .switchIfEmpty(Mono.error(R2dbcBudgetReviewAuthorization::denied))
                .then(identities.findExecutionActorInSnapshot(owner.subjectId()).switchIfEmpty(Mono.error(R2dbcBudgetReviewAuthorization::denied)))
                .flatMap(caller -> acl.grants(ref, false).flatMap(grants ->
                        acl.access(new ResourceDescriptor(ref, ownership, "ACTIVE", 0, owner.subjectId()), false).singleOptional()
                                .flatMap(access -> decideHandling(scope, caller, budgetAdmin, access, grants)))));
    }

    private Mono<Handling> decideHandling(Scope scope, R2dbcRbacIdentityService.CurrentActor caller, boolean budgetAdmin,
                                          Optional<ResourceAccess> access, List<ResourceGrant> grants) {
        var unassigned = new Handling("UNASSIGNED", null);
        if (access.isEmpty()) return Mono.just(unassigned);
        var root = access.orElseThrow();
        Mono<Boolean> self = budgetAdmin ? canHandle(caller, scope, root, grants) : Mono.just(false);
        return self.flatMap(canHandle -> {
            if (canHandle) return Mono.just(new Handling("SELF_SERVICE", null));
            var now = clock.instant();
            var primaries = grants.stream().filter(grant -> grant.action().equals(BUDGET_ACCOUNT_RECONCILE)
                            && grant.state() == GrantStateEnum.ACTIVE && (grant.expiresAt() == null || grant.expiresAt().isAfter(now))
                            && grant.target() instanceof GrantTarget.Subject)
                    .limit(2).toList();
            if (primaries.size() != 1) return Mono.just(unassigned);
            var primary = (GrantTarget.Subject) primaries.getFirst().target();
            return identities.findExecutionActorInSnapshot(primary.subjectId()).flatMap(candidate ->
                            canHandle(candidate, scope, root, grants).filter(Boolean::booleanValue)
                                    .map(allowed -> new Handling("ASSIGNED", new Responsible(primary.subjectId(), null))))
                    .defaultIfEmpty(unassigned);
        });
    }

    private Mono<Boolean> canHandle(R2dbcRbacIdentityService.CurrentActor candidate, Scope scope, ResourceAccess root,
                                    List<ResourceGrant> grants) {
        var principal = candidate.actor().principal();
        return operations.permittedInSnapshot(candidate.accountName(), AdmissionAuthorization.BUDGET_ADMIN).flatMap(permitted -> {
            if (!permitted) return Mono.just(false);
            return workspace.displayWorkspaces(principal, Set.of(scope), true).flatMap(facts -> facts.getOrDefault(scope, Mono.empty()))
                    .map(snapshot -> ResourceAclSupport.policy(BUDGET_ACCOUNT_RECONCILE, snapshot, false) == AccessReasonEnum.ALLOWED
                            && grants.stream().anyMatch(grant -> BUDGET_ACCOUNT_RECONCILE.equals(grant.action())
                            && grant.source() != GrantSourceEnum.COLLECTION && ResourceAclSupport.matches(grant, root, snapshot, clock.instant())))
                    .onErrorReturn(PlatformException.class, false).defaultIfEmpty(false);
        });
    }

    public Mono<AccessView> managedAccess(Authentication authentication, Scope scope, ResourceRef ref) {
        return withManagedAccess(authentication, scope, ref, (root, grants) -> DefaultResourceAccessService.view(root));
    }

    public Mono<PageResult<GrantView>> managedGrants(Authentication authentication, Scope scope, ResourceRef ref, PageQuery query) {
        return withManagedAccess(authentication, scope, ref, (root, grants) -> {
            long offset = Math.multiplyExact(query.current() - 1, query.size());
            var records = grants.stream().skip(offset).limit(query.size()).map(DefaultResourceAccessService::view).toList();
            return new PageResult<>(query.current(), query.size(), grants.size(), records);
        });
    }

    private <T> Mono<T> withManagedAccess(Authentication authentication, Scope scope, ResourceRef ref,
                                          BiFunction<ResourceAccess, List<ResourceGrant>, T> result) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current ->
                workspace.currentSnapshot(current.actor().principal(), scope).flatMap(snapshot -> currentManagedAccount(scope, ref)
                        .flatMap(root -> requireAssignments(root, snapshot).map(grants -> result.apply(root, grants))))));
    }

    private Mono<List<ResourceGrant>> requireAssignments(ResourceAccess root, WorkspaceSnapshot snapshot) {
        var policy = ResourceAclSupport.policy(BUDGET_ACCOUNT_ASSIGN_RECONCILER, snapshot, false);
        if (policy == AccessReasonEnum.LIFECYCLE_DENIED) return Mono.error(error(PlatformErrorCodeEnum.SPACE_READ_ONLY));
        return acl.currentGrants(root.resource()).filter(grants -> {
            var now = clock.instant();
            return grants.stream().anyMatch(grant -> BUDGET_ACCOUNT_ASSIGN_RECONCILER.equals(grant.action())
                    && grant.source() != GrantSourceEnum.COLLECTION && ResourceAclSupport.matches(grant, root, snapshot, now));
        }).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)));
    }

    public Mono<CommandReceipt<GrantResult>> grant(Authentication authentication, GrantResource command) {
        if (!Set.of(BUDGET_ACCOUNT_ASSIGN_RECONCILER, BUDGET_ACCOUNT_RECONCILE).containsAll(command.actions())) {
            return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
        }
        var scope = command.scope();
        var ref = command.resource();
        var meta = command.meta();
        var related = command.recipient() instanceof GrantRecipient.Subject subject ? List.of(subject.subjectId()) : List.<String>of();
        String digest = DefaultCommandExecutor.digest(DefaultResourceAccessService.grantFields(command));
        return transactions.required(() -> identities.requireCurrentActorAndLockSubjects(authentication, related).flatMap(actors -> {
            var principal = actors.actor().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "resource:grant", meta.operationKey());
            return workspace.currentSnapshot(principal, scope).flatMap(snapshot -> currentManagedAccount(scope, ref).flatMap(root ->
                    requireAssignments(root, snapshot).flatMap(grants -> receipts.findCurrent(identity)
                            .flatMap(saved -> R2dbcResourceAcl.replayGrant(saved, ref, digest, meta)).switchIfEmpty(Mono.defer(() -> {
                                if (root.aclVersion() != command.expectedAclVersion()) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                                return acl.resolveRecipient(snapshot, false, command.recipient(), actors.principals(), command.expiresAt())
                                        .flatMap(resolved -> resolved instanceof GrantTarget.Subject subject
                                                ? assign(command, root, snapshot, grants, subject, identity, digest)
                                                : Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED)));
                            })))));
        }));
    }

    private Mono<CommandReceipt<GrantResult>> assign(GrantResource command, ResourceAccess root, WorkspaceSnapshot snapshot,
                                                      List<ResourceGrant> currentGrants, GrantTarget.Subject target, CommandIdentity identity, String digest) {
        var at = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        boolean assignsPrimary = command.actions().contains(BUDGET_ACCOUNT_RECONCILE);
        String event = assignsPrimary ? "budget-account:reconciler-assigned" : "budget-account:governor-granted";
        var requested = command.actions().stream().sorted(Comparator.comparing(Action::value)).toList();
        return Flux.fromIterable(currentGrants).filter(grant -> assignsPrimary && grant.action().equals(BUDGET_ACCOUNT_RECONCILE)
                        && grant.state() == GrantStateEnum.ACTIVE).concatMap(acl::revokeGrant, 1)
                .thenMany(Flux.fromIterable(requested).concatMap(action -> {
                    var grant = new ResourceGrant(ids.nextId(), root.resource(), target, action, GrantStateEnum.ACTIVE, command.expiresAt(),
                            GrantSourceEnum.MANAGEMENT, operation, identity.actorSubjectId(), PlatformTimes.businessNow(clock), 0);
                    return acl.insertGrant(grant).thenReturn(DefaultResourceAccessService.view(grant));
                }, 1)).collectList().flatMap(grants -> acl.advance(root).flatMap(version ->
                        acl.publishChange(root, snapshot, identity, event, operation, at, version, ids, outbox)
                                .then(Mono.defer(() -> acl.saveApplied(receipts, identity, "resource:grant:v1", digest, operation, at,
                                        new GrantResult(List.copyOf(grants), version), version)))));
    }

    public Mono<CommandReceipt<Void>> revoke(Authentication authentication, RevokeGrant command) {
        var scope = command.scope();
        var ref = command.resource();
        var meta = command.meta();
        String digest = DefaultCommandExecutor.digest(DefaultResourceAccessService.revokeFields(command));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "resource:revoke", meta.operationKey());
            return workspace.currentSnapshot(principal, scope).flatMap(snapshot -> currentManagedAccount(scope, ref).flatMap(root ->
                    requireAssignments(root, snapshot).then(receipts.findCurrent(identity))
                            .flatMap(saved -> R2dbcResourceAcl.replayRevocation(saved, digest, meta))
                            .switchIfEmpty(Mono.defer(() -> revokeCurrent(root, snapshot, command, identity, digest)))));
        }));
    }

    private Mono<CommandReceipt<Void>> revokeCurrent(ResourceAccess root, WorkspaceSnapshot snapshot, RevokeGrant command,
                                                     CommandIdentity identity, String digest) {
        if (root.aclVersion() != command.expectedAclVersion()) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        var at = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return acl.currentGrant(root.resource(), command.grantId()).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                .filter(grant -> grant.version() == command.expectedGrantVersion() && grant.state() == GrantStateEnum.ACTIVE)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .flatMap(grant -> {
                    String event = BUDGET_ACCOUNT_RECONCILE.equals(grant.action())
                            ? "budget-account:responsibility-revoked" : "budget-account:governor-revoked";
                    return acl.revokeGrant(grant).then(Mono.defer(() -> acl.advance(root))).flatMap(version ->
                            acl.publishChange(root, snapshot, identity, event, operation, at, version, ids, outbox)
                                    .then(Mono.defer(() -> acl.saveApplied(receipts, identity, "resource:void:v1", digest, operation, at, null, version))));
                });
    }

    public Mono<AccessDecision> checkInSnapshot(AccessRequest request, WorkspaceSnapshot snapshot) {
        return accountDescriptor(request.scope().requireWorkspace(), request.resource(), false)
                .flatMap(descriptor -> acl.checkInSnapshot(descriptor, snapshot, request.action(), AccessReasonEnum.ALLOWED));
    }

    private Mono<ResourceAccess> currentManagedAccount(Scope scope, ResourceRef ref) {
        return accountDescriptor(scope, ref, true).flatMap(acl::currentAccess)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private Mono<ResourceDescriptor> accountDescriptor(Scope scope, ResourceRef ref, boolean lock) {
        return budgets.reviewAccount(ref.resourceId(), lock).filter(account ->
                        ref.equals(BudgetAccountQueryService.accountRef(account)) && scope.tenantId().equals(account.owner().tenantId())
                                && scope.workspaceId().equals(account.owner().workspaceId()))
                .map(account -> new ResourceDescriptor(ref, new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE,
                        scope.tenantId(), scope.workspaceId()), "ACTIVE", 0, account.owner().subjectId()))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-acl");
    }

    Mono<WorkspaceSnapshot> lockScope(BudgetReconciliationAccess.Permit permit, ExecutionContext actor) {
        return Mono.defer(() -> {
            var target = permit.account();
            var ref = permit.accountRef();
            var scope = new Scope(actor.authorization().tenantId(), actor.authorization().workspaceId());
            if (!actor.authorization().scopes().contains(AdmissionAuthorization.READ) || !clock.instant().isBefore(actor.deadline())
                    || !BUDGET_ACCOUNT.equals(ref.type()) || !ref.equals(BudgetAccountQueryService.accountRef(target))
                    || !scope.tenantId().equals(target.owner().tenantId()) || !scope.workspaceId().equals(target.owner().workspaceId())) {
                return Mono.error(denied());
            }
            return identities.requireCurrentExecutionPrincipal(actor.authorization().principal())
                    .flatMap(principal -> workspace.currentReconciliationSnapshot(principal, scope));
        });
    }

    Mono<String> requireCurrent(BudgetReconciliationAccess.Permit permit, ExecutionContext actor, WorkspaceSnapshot scope, boolean write) {
        var target = permit.account();
        var ref = permit.accountRef();
        return budgets.lockAccount(target.owner(), target.budgetRef(), StoreOutcome.Code.OWNER_MISMATCH)
                .onErrorMap(R2dbcBudgetSettlementService.Rejected.class, failure -> denied())
                .flatMap(current -> {
                    if (!ref.equals(BudgetAccountQueryService.accountRef(current))) return Mono.error(denied());
                    return lockAccess(ref, scope.workspace().scope());
                }).flatMap(access -> requireGrant(access, scope).then(Mono.defer(() -> {
                    if (!clock.instant().isBefore(actor.deadline())) return Mono.error(denied());
                    if (!write) return Mono.empty();
                    if (!permit.allowsConfirmation() || !actor.authorization().scopes().contains(AdmissionAuthorization.BUDGET_ADMIN))
                        return Mono.error(denied());
                    return operations.permitted(actor.authorization().principal().subjectName(), AdmissionAuthorization.BUDGET_ADMIN)
                            .flatMap(allowed -> allowed ? Mono.empty() : Mono.error(denied()));
                })).thenReturn(ref.type().value() + ":" + DefaultCommandExecutor.digest(
                        List.of(ref.tenantId(), ref.type().value(), ref.resourceId())) + ":acl=" + access.aclVersion()));
    }

    Mono<Void> audit(BudgetReconciliationAccess.Permit permit, ExecutionContext actor, Reconciliation.Receipt receipt) {
        if (!permit.allowsConfirmation() || !permit.account().owner().equals(receipt.targetOwner())
                || !actor.authorization().principal().equals(receipt.reviewer())) return Mono.error(denied());
        String reason = "owner=" + receipt.targetOwner().subjectId() + ";authority=" + receipt.authorizationRef()
                + ";evidence=" + receipt.evidenceRef() + ";trace=" + receipt.traceId();
        var at = clock.instant();
        return writeOne(database.sql("""
                        INSERT INTO arte_platform_audit (id, actor_subject_id, tenant_id, workspace_id, action, operation_id,
                            reason, occurred_sec, occurred_nano)
                        VALUES (:id, :actor, :tenant, :workspace, 'budget-account:reconciled', :operation, :reason, :sec, :nano)
                        """).bind("id", UUID.randomUUID().toString()).bind("actor", receipt.reviewer().subjectId())
                .bind("tenant", receipt.targetOwner().tenantId()).bind("workspace", receipt.targetOwner().workspaceId())
                .bind("operation", receipt.invocationId()).bind("reason", reason).bind("sec", at.getEpochSecond()).bind("nano", at.getNano()));
    }

    private Mono<ResourceAccess> lockAccess(ResourceRef ref, Scope scope) {
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        return database.sql("""
                        SELECT resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version
                        FROM arte_platform_resource_access WHERE resource_key = :id FOR UPDATE
                        """).bind("id", resourceKey(ref)).map((row, metadata) -> {
                    var access = json.read(row.get("payload", String.class), ResourceAccess.class);
                    if (!ref.equals(access.resource()) || !ownership.equals(access.ownership()) || access.aclVersion() != row.get("acl_version", Long.class)
                            || !resourceKey(ref).equals(row.get("resource_key", String.class)) || !ref.resourceId().equals(row.get("resource_id", String.class))
                            || !scope.tenantId().equals(row.get("tenant_id", String.class)) || !scope.workspaceId().equals(row.get("workspace_id", String.class))
                            || !ref.type().value().equals(row.get("resource_type", String.class))) throw denied();
                    return access;
                }).one().switchIfEmpty(Mono.error(R2dbcBudgetReviewAuthorization::denied));
    }

    private Mono<Void> requireGrant(ResourceAccess access, WorkspaceSnapshot scope) {
        if (ResourceAclSupport.policy(BUDGET_ACCOUNT_RECONCILE, scope, false) != AccessReasonEnum.ALLOWED) return Mono.error(denied());
        var ref = access.resource();
        return database.sql("""
                        SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                        WHERE resource_key = :id ORDER BY id LIMIT :limit FOR UPDATE
                        """).bind("id", resourceKey(ref)).bind("limit", MAX_GRANTS + 1).map((row, metadata) -> {
                    var grant = json.read(row.get("payload", String.class), ResourceGrant.class);
                    if (!ref.equals(grant.resource()) || !resourceKey(ref).equals(row.get("resource_key", String.class))
                            || !grant.id().equals(row.get("id", String.class)) || grant.version() != row.get("version", Long.class)
                            || !resourceGrantSourceKey(grant).equals(row.get("source_identity_digest", String.class))) throw denied();
                    return grant;
                }).all().collectList().flatMap(grants -> grants.size() <= MAX_GRANTS && grants.stream().anyMatch(grant ->
                        BUDGET_ACCOUNT_RECONCILE.equals(grant.action()) && grant.source() != GrantSourceEnum.COLLECTION
                                && ResourceAclSupport.matches(grant, access, scope, clock.instant()))
                        ? Mono.empty() : Mono.error(denied()));
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Budget account access denied");
    }

    /**
     * 固定原始身份及账户，供实际读取或确认事务重新核验。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 19:04 ✾
     */
    private record ReviewPermit(BudgetCommands.Account account, ResourceRef accountRef, boolean allowsConfirmation,
                                ExecutionContext actor) implements Permit {
        @Override
        public Optional<ExecutionContext> actorContext() {
            return Optional.of(actor);
        }

        @Override
        public void lockScopeInCurrentTransaction() {
            throw invalidTransaction();
        }

        @Override
        public String requireInCurrentTransaction() {
            throw invalidTransaction();
        }

        @Override
        public void auditInCurrentTransaction(Reconciliation.Receipt receipt) {
            throw invalidTransaction();
        }

        private static IllegalStateException invalidTransaction() {
            return new IllegalStateException("Budget account permit requires the R2DBC transaction");
        }
    }
}
