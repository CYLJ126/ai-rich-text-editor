package com.arte.app.platform.ai;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.control.BudgetAccountQueryService;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.pojo.budget.BudgetCommands;
import com.arte.ainew.pojo.budget.Reconciliation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.spi.auth.BudgetReconciliationAccess;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;
import static com.arte.app.platform.persistence.PlatformJson.resourceGrantSourceKey;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.BUDGET_ACCOUNT_RECONCILE;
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
    private final ObjectProvider<PlatformBudgetAccountAccess> legacy;
    private final PlatformJson json;
    private final Clock clock;

    public R2dbcBudgetReviewAuthorization(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                          R2dbcBudgetSettlementService budgets, @Qualifier("newAiClock") Clock clock,
                                          ObjectProvider<PlatformBudgetAccountAccess> legacy) {
        this.database = database;
        this.identities = identities;
        this.budgets = budgets;
        this.json = new PlatformJson();
        this.workspace = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.operations = new R2dbcCurrentOperations(database);
        this.transactions = transactions;
        this.legacy = legacy;
        this.clock = clock;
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
    public Mono<Handling> handling(BudgetCommands.Account account, ExecutionContext actor, boolean budgetAdmin) {
        return Mono.defer(() -> legacy.getObject().handling(account, actor, budgetAdmin));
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
