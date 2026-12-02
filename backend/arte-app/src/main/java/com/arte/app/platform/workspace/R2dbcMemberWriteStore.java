package com.arte.app.platform.workspace;

import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.TenantMembership;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceMembership;
import com.arte.core.utils.ContentDigests;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

/**
 * 按范围、主体、版本和代次写入成员关系。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:23 ✾
 */
final class R2dbcMemberWriteStore {
    private final DatabaseClient database;

    R2dbcMemberWriteStore(DatabaseClient database) {
        this.database = database;
    }

    /** 插入接受邀请后建立的租户成员关系。 */
    Mono<Long> insertTenant(TenantMembership next) {
        return database.sql("""
                        INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                        VALUES (:id, :tenant, :subject, :role, 0, 0, 0)
                        """).bind("id", next.id()).bind("tenant", next.tenantId()).bind("subject", next.subjectId())
                .bind("role", next.role().getValue()).fetch().rowsUpdated();
    }

    /** 按原版本更新已存在的租户成员与其新代次。 */
    Mono<Long> rejoinTenant(TenantMembership next, long expectedVersion) {
        return database.sql("""
                        UPDATE arte_platform_tenant_member SET role = :role, state = 0, generation = :generation, version = :version
                        WHERE tenant_id = :tenant AND subject_id = :subject AND id = :id AND version = :expected AND generation <= :generation
                        """).bind("tenant", next.tenantId()).bind("subject", next.subjectId()).bind("id", next.id())
                .bind("role", next.role().getValue()).bind("generation", next.generation()).bind("version", next.version())
                .bind("expected", expectedVersion).fetch().rowsUpdated();
    }

    /** 插入接受邀请后建立的空间成员，与目录派生字段一并保存。 */
    Mono<Long> insertWorkspace(Workspace workspace, WorkspaceMembership next) {
        Scope scope = workspace.scope();
        String subject = next.subjectId();
        return database.sql("""
                        INSERT INTO arte_platform_workspace_member
                            (id, tenant_id, workspace_id, subject_id, subject_digest, workspace_created_at, role, state, generation, version)
                        VALUES (:id, :tenant, :workspace, :subject, :digest, :created, :role, 0, 0, 0)
                        """).bind("id", next.id()).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("subject", subject)
                .bind("digest", ContentDigests.sha256(subject)).bind("created", PlatformUtcTimes.encode(workspace.createdAt()))
                .bind("role", next.role().getValue()).fetch().rowsUpdated();
    }

    /** 按原版本恢复已有空间成员关系并推进代次。 */
    Mono<Long> rejoinWorkspace(WorkspaceMembership next, long expectedVersion) {
        Scope scope = next.scope();
        return database.sql("""
                        UPDATE arte_platform_workspace_member SET role = :role, state = 0, generation = :generation, version = :version
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject AND id = :id
                          AND version = :expected AND generation <= :generation
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("subject", next.subjectId()).bind("id", next.id())
                .bind("role", next.role().getValue()).bind("generation", next.generation()).bind("version", next.version())
                .bind("expected", expectedVersion).fetch().rowsUpdated();
    }

    /** 在已锁定的启用租户成员版本上应用角色或状态变化。 */
    Mono<Long> replaceTenant(TenantMembership member, TenantRoleEnum role, MembershipStateEnum state) {
        return database.sql("""
                        UPDATE arte_platform_tenant_member SET role = :role, state = :state, version = :version
                        WHERE tenant_id = :tenant AND subject_id = :subject AND id = :id AND version = :expected AND state = 0
                        """).bind("role", role.getValue()).bind("state", state.getValue()).bind("version", Math.incrementExact(member.version()))
                .bind("tenant", member.tenantId()).bind("subject", member.subjectId()).bind("id", member.id()).bind("expected", member.version())
                .fetch().rowsUpdated();
    }

    /** 在已锁定的启用空间成员版本上应用角色或状态变化。 */
    Mono<Long> replaceWorkspace(WorkspaceMembership member, WorkspaceRoleEnum role, MembershipStateEnum state) {
        Scope scope = member.scope();
        return database.sql("""
                        UPDATE arte_platform_workspace_member SET role = :role, state = :state, version = :version
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject AND id = :id AND version = :expected AND state = 0
                        """).bind("role", role.getValue()).bind("state", state.getValue()).bind("version", Math.incrementExact(member.version()))
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("subject", member.subjectId())
                .bind("id", member.id()).bind("expected", member.version()).fetch().rowsUpdated();
    }
}
