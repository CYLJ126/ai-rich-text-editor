package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.TenantPolicy;
import com.arte.core.pojo.workspace.WorkspacePolicy;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import static com.arte.app.platform.workspace.R2dbcWorkspaceWriteService.writeOne;

/**
 * 在当前治理事务内按原版本更新租户与工作空间策略。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:28 ✾
 */
final class R2dbcWorkspacePolicyStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcWorkspacePolicyStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    Mono<Void> updateTenant(TenantPolicy updated, long expectedVersion, CommandMeta meta) {
        DatabaseClient.GenericExecuteSpec change = database.sql("""
                        UPDATE arte_platform_tenant_policy
                        SET rules = :rules, members_may_create_workspace = :creation, version = :version
                        WHERE tenant_id = :tenant AND version = :expected
                        """).bind("rules", json.write(updated.rules())).bind("creation", updated.membersMayCreateWorkspace())
                .bind("version", updated.version()).bind("tenant", updated.tenantId()).bind("expected", expectedVersion);
        return writeOne(change, meta);
    }

    Mono<Void> updateWorkspace(WorkspacePolicy updated, long expectedVersion, CommandMeta meta) {
        Scope scope = updated.scope();
        DatabaseClient.GenericExecuteSpec change = database.sql("""
                        UPDATE arte_platform_workspace_policy SET rules = :rules, version = :version
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND version = :expected
                        """).bind("rules", json.write(updated.rules())).bind("version", updated.version())
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("expected", expectedVersion);
        return writeOne(change, meta);
    }
}
