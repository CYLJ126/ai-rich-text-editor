package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspacePolicy;
import com.arte.core.utils.ContentDigests;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static com.arte.app.platform.workspace.R2dbcWorkspaceWriteService.writeOne;

/**
 * 在调用方事务中写入空间、初始负责人、策略及空间名称。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:15 ✾
 */
final class R2dbcWorkspaceCoreWriteStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcWorkspaceCoreWriteStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    /** 插入空间及其初始版本和授权代次。 */
    Mono<Long> insertWorkspace(Workspace workspace) {
        Scope scope = workspace.scope();
        return database.sql("""
                        INSERT INTO arte_platform_workspace
                            (tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, :workspace, :name, :description, :state, :subject, 0, 0, :now, :now)
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("name", workspace.name())
                .bind("description", workspace.description()).bind("state", workspace.state().getValue())
                .bind("subject", workspace.createdBy()).bind("now", PlatformUtcTimes.encode(workspace.createdAt()))
                .fetch().rowsUpdated();
    }

    /** 插入空间的初始负责人和供目录查询使用的派生键。 */
    Mono<Long> insertOwner(Workspace workspace, String memberId) {
        Scope scope = workspace.scope();
        String subject = workspace.createdBy();
        return database.sql("""
                        INSERT INTO arte_platform_workspace_member
                            (id, tenant_id, workspace_id, subject_id, subject_digest, workspace_created_at, role, state, generation, version)
                        VALUES (:member, :tenant, :workspace, :subject, :digest, :now, :role, :state, 0, 0)
                        """).bind("member", memberId).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .bind("subject", subject).bind("digest", ContentDigests.sha256(subject))
                .bind("now", PlatformUtcTimes.encode(workspace.createdAt()))
                .bind("role", WorkspaceRoleEnum.OWNER.getValue()).bind("state", MembershipStateEnum.ACTIVE.getValue())
                .fetch().rowsUpdated();
    }

    /** 插入空间创建时的策略。 */
    Mono<Long> insertPolicy(Scope scope, WorkspacePolicy policy) {
        return database.sql("""
                        INSERT INTO arte_platform_workspace_policy (tenant_id, workspace_id, rules, policy_schema_version, role_preset_version, version)
                        VALUES (:tenant, :workspace, :rules, :schema, :preset, 0)
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("rules", json.write(policy.rules()))
                .bind("schema", policy.policySchemaVersion()).bind("preset", policy.rolePresetVersion()).fetch().rowsUpdated();
    }

    /** 在原版本上修改名称与描述。 */
    Mono<Long> rename(Workspace updated, long expectedVersion) {
        return database.sql("""
                        UPDATE arte_platform_workspace SET name = :name, description = :description, version = :version, updated_at = :time
                        WHERE tenant_id = :tenant AND id = :workspace AND version = :expected
                        """).bind("name", updated.name()).bind("description", updated.description()).bind("version", updated.version())
                .bind("time", PlatformUtcTimes.encode(updated.updatedAt())).bind("tenant", updated.scope().tenantId())
                .bind("workspace", updated.scope().workspaceId()).bind("expected", expectedVersion).fetch().rowsUpdated();
    }

    /** 更新生命周期状态并同时推进版本、授权代次与业务时间。 */
    Mono<Void> transition(Workspace workspace, WorkspaceStateEnum state, long version, long authorizationEpoch,
                          Instant updatedAt, CommandMeta meta) {
        Scope scope = workspace.scope();
        return writeOne(database.sql("""
                        UPDATE arte_platform_workspace SET state = :state, version = :version, auth_epoch = :epoch, updated_at = :time
                        WHERE tenant_id = :tenant AND id = :space AND version = :expected
                        """).bind("state", state.getValue()).bind("version", version).bind("epoch", authorizationEpoch)
                .bind("time", PlatformUtcTimes.encode(updatedAt)).bind("tenant", scope.tenantId())
                .bind("space", scope.workspaceId()).bind("expected", workspace.version()), meta);
    }
}
