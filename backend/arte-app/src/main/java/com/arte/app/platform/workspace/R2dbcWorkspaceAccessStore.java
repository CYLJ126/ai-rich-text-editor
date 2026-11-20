package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport;
import com.arte.core.application.workspace.WorkspaceAccessSupport.TenantSnapshot;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.pojo.workspace.Tenant;
import com.arte.core.pojo.workspace.TenantMembership;
import com.arte.core.pojo.workspace.TenantPolicy;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceMembership;
import com.arte.core.pojo.workspace.WorkspacePolicy;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * 在调用方写事务内按既有治理顺序锁定工作区授权事实。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:51 ✾
 */
public final class R2dbcWorkspaceAccessStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final PlatformJson json;
    private final Clock clock;

    public R2dbcWorkspaceAccessStore(DatabaseClient database, PublicTransactionRunner transactions, PlatformJson json, Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.json = json;
        this.clock = clock;
    }

    /** 在调用方写事务中核验当前成员资格、工作区生命周期与策略。调用方先锁定可信主体。 */
    public Mono<WorkspaceSnapshot> currentSnapshot(Principal principal, Scope scope) {
        return lock(principal, scope).flatMap(locked -> snapshot(principal, scope, locked))
                .onErrorMap(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.SPACE_CLOSING
                        ? new PlatformException(PlatformErrorCodeEnum.SPACE_READ_ONLY, "authorization-check") : failure);
    }

    public Mono<WorkspaceSnapshot> currentReconciliationSnapshot(Principal principal, Scope scope) {
        return lock(principal, scope).flatMap(locked -> snapshot(principal, scope, locked, true));
    }

    /**
     * 取得模型管理范围的治理锁。共享模型的实际权限仍由执行空间核验。
     */
    public Mono<Void> lockGovernanceScope(Principal principal, Scope scope) {
        return lock(principal, scope).then();
    }

    Mono<LockedWorkspace> lock(Principal principal, Scope scope) {
        String subject = principal.subjectId();
        return transactions.requireWritable()
                .then(lockTenant(scope.tenantId()))
                .flatMap(tenant -> lockWorkspace(scope).flatMap(workspace ->
                        lockTenantMember(scope.tenantId(), subject).singleOptional().flatMap(tenantMember ->
                                lockWorkspaceMember(scope, subject).singleOptional().map(member ->
                                        new LockedWorkspace(tenant, workspace, tenantMember, member)))));
    }

    Mono<WorkspaceSnapshot> snapshot(Principal principal, Scope scope, LockedWorkspace facts) {
        return snapshot(principal, scope, facts, false);
    }

    private Mono<WorkspaceSnapshot> snapshot(Principal principal, Scope scope, LockedWorkspace facts, boolean allowClosing) {
        return tenantSnapshot(principal, scope.tenantId(), facts.tenant(), facts.tenantMember()).flatMap(tenant -> {
            var member = facts.member().orElseThrow(R2dbcWorkspaceAccessStore::missing);
            return workspacePolicy(scope).singleOptional()
                    .map(policy -> WorkspaceAccessSupport.validateWorkspaceSnapshot(tenant, scope, facts.workspace(), member,
                            () -> policy.orElseThrow(R2dbcWorkspaceAccessStore::unavailable).get(), allowClosing, clock));
        }).onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcWorkspaceAccessStore::unavailable);
    }

    Mono<TenantSnapshot> tenantSnapshot(Principal principal, String tenantId, Tenant tenant, Optional<TenantMembership> member) {
        return tenantSnapshot(principal, tenantId, tenant, member, false);
    }

    Mono<TenantSnapshot> tenantSnapshot(Principal principal, String tenantId, Tenant tenant, Optional<TenantMembership> member, boolean formalOnly) {
        return Mono.defer(() -> {
            var currentMember = member.orElseThrow(R2dbcWorkspaceAccessStore::missing);
            return tenantPolicy(tenantId).singleOptional()
                    .map(policy -> WorkspaceAccessSupport.validateTenantSnapshot(principal, tenantId, tenant, currentMember,
                            () -> policy.orElseThrow(R2dbcWorkspaceAccessStore::unavailable).get(), formalOnly));
        }).onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcWorkspaceAccessStore::unavailable);
    }

    Mono<Tenant> lockTenant(String tenantId) {
        return database.sql("""
                        SELECT id, name, type, personal_subject_id, state, created_by, version, auth_epoch, created_at, updated_at
                        FROM arte_platform_tenant WHERE id = :tenant FOR UPDATE
                        """).bind("tenant", tenantId)
                .map((row, metadata) -> new Tenant(row.get("id", String.class), row.get("name", String.class),
                        value(TenantTypeEnum.values(), TenantTypeEnum::getValue, row.get("type", Integer.class)),
                        row.get("personal_subject_id", String.class),
                        value(TenantStateEnum.values(), TenantStateEnum::getValue, row.get("state", Integer.class)),
                        row.get("created_by", String.class), row.get("version", Long.class), row.get("auth_epoch", Long.class),
                        PlatformUtcTimes.decode(row.get("created_at", LocalDateTime.class)),
                        PlatformUtcTimes.decode(row.get("updated_at", LocalDateTime.class)))).one()
                .switchIfEmpty(Mono.error(R2dbcWorkspaceAccessStore::missing));
    }

    Mono<Workspace> lockWorkspace(Scope scope) {
        return scoped("""
                        SELECT tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at
                        FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace FOR UPDATE
                        """, scope)
                .map((row, metadata) -> new Workspace(new Scope(row.get("tenant_id", String.class), row.get("id", String.class)),
                        row.get("name", String.class), row.get("description", String.class),
                        value(WorkspaceStateEnum.values(), WorkspaceStateEnum::getValue, row.get("state", Integer.class)),
                        row.get("created_by", String.class), row.get("version", Long.class), row.get("auth_epoch", Long.class),
                        PlatformUtcTimes.decode(row.get("created_at", LocalDateTime.class)),
                        PlatformUtcTimes.decode(row.get("updated_at", LocalDateTime.class)))).one()
                .switchIfEmpty(Mono.error(R2dbcWorkspaceAccessStore::missing));
    }

    Mono<TenantMembership> lockTenantMember(String tenantId, String subject) {
        return database.sql("""
                        SELECT id, tenant_id, subject_id, role, state, generation, version
                        FROM arte_platform_tenant_member WHERE tenant_id = :tenant AND subject_id = :subject FOR UPDATE
                        """).bind("tenant", tenantId).bind("subject", subject)
                .map((row, metadata) -> new TenantMembership(row.get("id", String.class), row.get("tenant_id", String.class),
                        row.get("subject_id", String.class),
                        value(TenantRoleEnum.values(), TenantRoleEnum::getValue, row.get("role", Integer.class)),
                        membershipState(row), row.get("generation", Long.class), row.get("version", Long.class))).one();
    }

    Mono<WorkspaceMembership> lockWorkspaceMember(Scope scope, String subject) {
        return scoped("""
                        SELECT id, tenant_id, workspace_id, subject_id, role, state, generation, version
                        FROM arte_platform_workspace_member
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject FOR UPDATE
                        """, scope).bind("subject", subject)
                .map((row, metadata) -> new WorkspaceMembership(row.get("id", String.class), scope(row),
                        row.get("subject_id", String.class), WorkspaceRoleEnum.fromValue(row.get("role", Integer.class)),
                        membershipState(row), row.get("generation", Long.class), row.get("version", Long.class))).one();
    }

    private Mono<Supplier<TenantPolicy>> tenantPolicy(String tenantId) {
        return database.sql("""
                        SELECT tenant_id, rules, members_may_create_workspace, policy_schema_version,
                               role_preset_version, version, personal_template_version
                        FROM arte_platform_tenant_policy WHERE tenant_id = :tenant FOR UPDATE
                        """).bind("tenant", tenantId)
                .<Supplier<TenantPolicy>>map((row, metadata) -> {
                    String id = row.get("tenant_id", String.class);
                    String rules = row.get("rules", String.class);
                    boolean membersMayCreate = row.get("members_may_create_workspace", Boolean.class);
                    int schemaVersion = row.get("policy_schema_version", Integer.class);
                    int presetVersion = row.get("role_preset_version", Integer.class);
                    long version = row.get("version", Long.class);
                    Long templateVersion = row.get("personal_template_version", Long.class);
                    return () -> new TenantPolicy(id, json.read(rules, PolicyRules.class), membersMayCreate,
                            schemaVersion, presetVersion, version, templateVersion);
                }).one();
    }

    private Mono<Supplier<WorkspacePolicy>> workspacePolicy(Scope scope) {
        return scoped("""
                        SELECT tenant_id, workspace_id, rules, policy_schema_version, role_preset_version, version
                        FROM arte_platform_workspace_policy WHERE tenant_id = :tenant AND workspace_id = :workspace FOR UPDATE
                        """, scope)
                .<Supplier<WorkspacePolicy>>map((row, metadata) -> {
                    Scope storedScope = scope(row);
                    String rules = row.get("rules", String.class);
                    int schemaVersion = row.get("policy_schema_version", Integer.class);
                    int presetVersion = row.get("role_preset_version", Integer.class);
                    long version = row.get("version", Long.class);
                    return () -> new WorkspacePolicy(storedScope, json.read(rules, PolicyRules.class), schemaVersion, presetVersion, version);
                }).one();
    }

    private DatabaseClient.GenericExecuteSpec scoped(String sql, Scope scope) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    private static Scope scope(Row row) {
        return new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class));
    }

    private static MembershipStateEnum membershipState(Row row) {
        return value(MembershipStateEnum.values(), MembershipStateEnum::getValue, row.get("state", Integer.class));
    }

    private static <E> E value(E[] candidates, ToIntFunction<E> code, int stored) {
        for (E candidate : candidates) {
            if (code.applyAsInt(candidate) == stored) return candidate;
        }
        throw unavailable();
    }

    private static PlatformException missing() {
        return new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "governance-lock");
    }

    private static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "authorization-check");
    }

    private static PlatformException unavailable(Throwable failure) {
        var denied = unavailable();
        denied.initCause(failure);
        return denied;
    }

    /**
     * 已取得父范围、空间及成员行锁的事实，成员缺失用空值表达。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 15:51 ✾
     */
    record LockedWorkspace(Tenant tenant, Workspace workspace, Optional<TenantMembership> tenantMember,
                           Optional<WorkspaceMembership> member) {
    }
}
