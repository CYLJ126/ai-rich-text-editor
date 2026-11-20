package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.DefaultCommandReceiptQueryService;
import com.arte.core.application.workspace.DefaultWorkspacePolicyService;
import com.arte.core.application.workspace.WorkspaceAccessSupport.TenantSnapshot;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.pojo.workspace.TenantCommands.UpdateTenantPolicy;
import com.arte.core.pojo.workspace.TenantPolicy;
import com.arte.core.pojo.workspace.WorkspaceCommands.UpdateWorkspacePolicy;
import com.arte.core.pojo.workspace.WorkspacePolicy;
import com.arte.core.pojo.workspace.WorkspacePolicyViews.PolicyPreview;
import com.arte.core.pojo.workspace.WorkspacePolicyViews.TenantPolicyView;
import com.arte.core.pojo.workspace.WorkspacePolicyViews.WorkspacePolicyView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

import static com.arte.app.platform.workspace.R2dbcWorkspaceWriteService.writeOne;
import static com.arte.core.constant.platform.PlatformActions.TENANT_POLICY_WRITE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_POLICY_WRITE;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.ACCESS_DENIED;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.POLICY_DENIED;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.SPACE_READ_ONLY;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.VERSION_CONFLICT;

/**
 * 在当前治理锁下读取、预览和更新租户与空间策略，并原子保存版本、审计和回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 08:13 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcWorkspacePolicyService {
    private static final String TENANT_SCHEMA = "tenant:policy:v1";
    private static final String WORKSPACE_SCHEMA = "workspace:policy:v1";
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcWorkspaceWriteService workspaces;
    private final R2dbcWorkspaceMutationEffects effects;
    private final PlatformJson json;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    public R2dbcWorkspacePolicyService(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcCommandReceiptStore receipts, R2dbcWorkspaceWriteService workspaces, PublicOutboxStore outbox,
                                       PlatformJson json, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.workspaces = workspaces;
        this.effects = new R2dbcWorkspaceMutationEffects(database, transactions, outbox, ids, clock);
        this.json = json;
        this.ids = ids;
        this.clock = clock;
    }

    public Mono<TenantPolicyView> getTenantPolicy(Authentication authentication, String id) {
        return authorized(authentication, principal -> requireTenant(principal, id).map(snapshot ->
                new TenantPolicyView(snapshot.policy(), snapshot.tenant().version(), snapshot.tenant().authEpoch(),
                        snapshot.tenant().name(), snapshot.tenant().type())));
    }

    public Mono<WorkspacePolicyView> getWorkspacePolicy(Authentication authentication, Scope scope) {
        return authorized(authentication, principal -> requireWorkspace(principal, scope).map(snapshot ->
                new WorkspacePolicyView(snapshot.policy(), snapshot.workspace().version(), snapshot.workspace().authEpoch(),
                        snapshot.tenant().policy().version(), snapshot.tenant().tenant().authEpoch(), snapshot.tenant().tenant().name(),
                        snapshot.tenant().tenant().type(), DefaultWorkspacePolicyService.effect(snapshot.policy().rules(), snapshot.tenant().policy().rules()))));
    }

    public Mono<CommandReceipt<?>> receipt(Authentication authentication, String operationId) {
        PlatformChecks.id(operationId, "operationId");
        return authorized(authentication, principal -> receipts.findByOperationId(operationId, List.of("tenant:policy:update", "workspace:policy:update"))
                .flatMap(located -> {
                    if (!located.identity().actorSubjectId().equals(principal.subjectId())) {
                        return Mono.error(new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "command-receipt"));
                    }
                    var scopes = DefaultCommandReceiptQueryService.validateAndTargets(located);
                    var allowed = scopes.isEmpty() ? requireTenant(principal, located.identity().scope().tenantId()).then()
                            : access.currentSnapshot(principal, scopes.iterator().next())
                                    .onErrorMap(PlatformException.class, DefaultCommandReceiptQueryService::workspaceVisibilityError)
                                    .doOnNext(snapshot -> requirePermission(DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot))).then();
                    return allowed.then(receipts.lockUnchanged(located))
                            .<CommandReceipt<?>>map(stored -> DefaultCommandReceiptQueryService.replay(stored.receipt()));
                }));
    }

    public Mono<PolicyPreview> previewWorkspacePolicy(Authentication authentication, Scope scope, long workspaceVersion,
                                                       long policyVersion, long tenantVersion, PolicyRules rules) {
        return authorized(authentication, principal -> requireWorkspace(principal, scope).map(snapshot -> {
            requireVersions(snapshot, workspaceVersion, policyVersion, tenantVersion, "policy-preview");
            DefaultWorkspacePolicyService.validateNewDestinations(rules, snapshot.policy().rules());
            return new PolicyPreview(scope, workspaceVersion, policyVersion, tenantVersion,
                    DefaultWorkspacePolicyService.effect(rules, snapshot.tenant().policy().rules()));
        }));
    }

    public Mono<CommandReceipt<TenantPolicy>> updateTenantPolicy(Authentication authentication, UpdateTenantPolicy command) {
        var meta = command.meta();
        String digest = DefaultCommandExecutor.digest(DefaultWorkspacePolicyService.digestFields(command));
        return authorized(authentication, principal -> requireTenant(principal, command.tenantId()).flatMap(current -> {
            var scope = new CommandScope(command.tenantId(), null);
            var identity = new CommandIdentity(principal.subjectId(), scope, "tenant:policy:update", meta.operationKey());
            return receipts.findCurrent(identity).map(stored -> replay(stored, digest, meta, TENANT_SCHEMA, TenantPolicy.class,
                            value -> command.tenantId().equals(value.tenantId()) && value.version() == stored.receipt().resultVersion()))
                    .switchIfEmpty(Mono.defer(() -> saveTenantPolicy(identity, digest, current, command)));
        }));
    }

    private Mono<CommandReceipt<TenantPolicy>> saveTenantPolicy(CommandIdentity identity, String digest, TenantSnapshot current,
                                                               UpdateTenantPolicy command) {
        var tenant = current.tenant();
        var policy = current.policy();
        var meta = command.meta();
        if (tenant.version() != command.expectedTenantVersion() || policy.version() != command.expectedPolicyVersion())
            return Mono.error(new PlatformException(VERSION_CONFLICT, meta.traceId()));
        DefaultWorkspacePolicyService.validateNewDestinations(command.rules(), policy.rules());
        var updated = new TenantPolicy(tenant.id(), command.rules(), command.membersMayCreateWorkspace(), policy.policySchemaVersion(),
                policy.rolePresetVersion(), Math.incrementExact(policy.version()), policy.personalTemplateVersion());
        String operation = ids.nextId();
        var accepted = PlatformTimes.businessNow(clock);
        var change = database.sql("""
                        UPDATE arte_platform_tenant_policy
                        SET rules = :rules, members_may_create_workspace = :creation, version = :version
                        WHERE tenant_id = :tenant AND version = :expected
                        """).bind("rules", json.write(updated.rules())).bind("creation", updated.membersMayCreateWorkspace())
                .bind("version", updated.version()).bind("tenant", tenant.id()).bind("expected", policy.version());
        return writeOne(change, meta).then(workspaces.bump(tenant, meta))
                .then(effects.append(identity.actorSubjectId(), identity.scope(), "tenant:policy:updated", operation, updated.version(),
                        Map.of("tenantEpoch", Long.toString(Math.incrementExact(tenant.authEpoch())), "previousPolicyVersion", Long.toString(policy.version()))))
                .then(Mono.defer(() -> workspaces.save(identity, digest, meta, operation, accepted, TENANT_SCHEMA, updated, updated.version())));
    }

    public Mono<CommandReceipt<WorkspacePolicy>> updateWorkspacePolicy(Authentication authentication, UpdateWorkspacePolicy command) {
        var meta = command.meta();
        var scope = command.scope();
        String digest = DefaultCommandExecutor.digest(DefaultWorkspacePolicyService.digestFields(command));
        return authorized(authentication, principal -> requireWorkspace(principal, scope).flatMap(current -> {
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "workspace:policy:update", meta.operationKey());
            return receipts.findCurrent(identity).map(stored -> replay(stored, digest, meta, WORKSPACE_SCHEMA, WorkspacePolicy.class,
                            value -> scope.equals(value.scope()) && value.version() == stored.receipt().resultVersion()))
                    .switchIfEmpty(Mono.defer(() -> saveWorkspacePolicy(identity, digest, current, command)));
        }));
    }

    private Mono<CommandReceipt<WorkspacePolicy>> saveWorkspacePolicy(CommandIdentity identity, String digest, WorkspaceSnapshot current,
                                                                     UpdateWorkspacePolicy command) {
        var meta = command.meta();
        var workspace = current.workspace();
        var policy = current.policy();
        var ceiling = current.tenant().policy();
        var scope = workspace.scope();
        requireVersions(current, command.expectedWorkspaceVersion(), command.expectedPolicyVersion(), command.expectedTenantPolicyVersion(), meta.traceId());
        DefaultWorkspacePolicyService.validateNewDestinations(command.rules(), policy.rules());
        if (!DefaultWorkspacePolicyService.within(command.rules(), ceiling.rules())) return Mono.error(new PlatformException(POLICY_DENIED, meta.traceId()));
        var updated = new WorkspacePolicy(scope, command.rules(), policy.policySchemaVersion(), policy.rolePresetVersion(), Math.incrementExact(policy.version()));
        String operation = ids.nextId();
        var accepted = PlatformTimes.businessNow(clock);
        var change = database.sql("""
                        UPDATE arte_platform_workspace_policy SET rules = :rules, version = :version
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND version = :expected
                        """).bind("rules", json.write(updated.rules())).bind("version", updated.version())
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("expected", policy.version());
        return writeOne(change, meta).then(workspaces.bump(workspace, meta))
                .then(effects.append(identity.actorSubjectId(), identity.scope(), "workspace:policy:updated", operation, updated.version(),
                        Map.of("workspaceEpoch", Long.toString(Math.incrementExact(workspace.authEpoch())), "previousPolicyVersion", Long.toString(policy.version()))))
                .then(Mono.defer(() -> workspaces.save(identity, digest, meta, operation, accepted, WORKSPACE_SCHEMA, updated, updated.version())));
    }

    private <T> Mono<T> authorized(Authentication authentication, Function<Principal, Mono<T>> work) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> work.apply(current.actor().principal())));
    }

    private Mono<TenantSnapshot> requireTenant(Principal principal, String id) {
        return access.lockTenant(id).flatMap(tenant -> access.lockTenantMember(id, principal.subjectId()).singleOptional()
                .flatMap(member -> access.tenantSnapshot(principal, id, tenant, member))).doOnNext(snapshot ->
                requirePermission(DefaultRolePermissions.tenant(TENANT_POLICY_WRITE, snapshot)));
    }

    private Mono<WorkspaceSnapshot> requireWorkspace(Principal principal, Scope scope) {
        return access.currentSnapshot(principal, scope).doOnNext(snapshot ->
                requirePermission(DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot)));
    }

    private static void requirePermission(AccessReasonEnum reason) {
        if (reason == AccessReasonEnum.ALLOWED) return;
        PlatformErrorCodeEnum code = switch (reason) {
            case LIFECYCLE_DENIED -> SPACE_READ_ONLY;
            case POLICY_DENIED -> POLICY_DENIED;
            default -> ACCESS_DENIED;
        };
        throw new PlatformException(code, "policy-governance");
    }

    private static void requireVersions(WorkspaceSnapshot snapshot, long workspace, long policy, Long ceiling, String trace) {
        if (snapshot.workspace().version() != workspace || snapshot.policy().version() != policy
                || ceiling != null && ceiling != snapshot.tenant().policy().version())
            throw new PlatformException(VERSION_CONFLICT, trace);
    }

    private static <T> CommandReceipt<T> replay(StoredCommandReceipt stored, String digest, CommandMeta meta, String schema,
                                                 Class<T> type, Predicate<T> matches) {
        if (!digest.equals(stored.requestDigest())) throw new PlatformException(IDEMPOTENCY_CONFLICT, meta.traceId());
        var receipt = stored.receipt();
        if (!schema.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || !type.isInstance(receipt.value()))
            throw new PlatformException(AUTHORITY_UNAVAILABLE, meta.traceId());
        T value = type.cast(receipt.value());
        if (!matches.test(value)) throw new PlatformException(AUTHORITY_UNAVAILABLE, meta.traceId());
        return new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, value, receipt.resultVersion(),
                receipt.acceptedAt(), receipt.completedAt());
    }
}
