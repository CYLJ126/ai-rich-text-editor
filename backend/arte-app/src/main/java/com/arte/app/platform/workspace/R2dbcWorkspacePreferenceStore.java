package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.WorkspaceViews.PreferenceView;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.util.Set;

/**
 * 在调用方的事务中锁定、初始化和按版本更新当前主体的工作空间偏好。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:03 ✾
 */
final class R2dbcWorkspacePreferenceStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcWorkspacePreferenceStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    /** 锁定主体当前的偏好行。 */
    Mono<PreferenceView> lock(String subject) {
        return database.sql("""
                        SELECT default_tenant_id, default_workspace_id, startup_tenant_id, startup_workspace_id,
                               last_tenant_id, last_workspace_id, favorites, version
                        FROM arte_platform_workspace_preference WHERE subject_id = :subject FOR UPDATE
                        """).bind("subject", subject).map((row, metadata) -> new PreferenceView(
                        new Scope(row.get("default_tenant_id", String.class), row.get("default_workspace_id", String.class)),
                        optionalScope(row.get("startup_tenant_id", String.class), row.get("startup_workspace_id", String.class)),
                        optionalScope(row.get("last_tenant_id", String.class), row.get("last_workspace_id", String.class)),
                        json.readWorkspaceFavorites(row.get("favorites", String.class)), row.get("version", Long.class))).one();
    }

    /** 按读取到的版本写入可选范围和收藏。 */
    Mono<Long> update(String subject, long expectedVersion, PreferenceView value) {
        DatabaseClient.GenericExecuteSpec update = database.sql("""
                        UPDATE arte_platform_workspace_preference
                        SET startup_tenant_id = :startTenant, startup_workspace_id = :startWorkspace,
                            last_tenant_id = :lastTenant, last_workspace_id = :lastWorkspace, favorites = :favorites, version = :version
                        WHERE subject_id = :subject AND version = :expected
                        """).bind("subject", subject).bind("expected", expectedVersion)
                .bind("favorites", json.writeWorkspaceFavorites(value.favorites())).bind("version", value.version());
        update = bindScope(update, "startTenant", "startWorkspace", value.startupScope());
        update = bindScope(update, "lastTenant", "lastWorkspace", value.lastScope());
        return update.fetch().rowsUpdated();
    }

    /** 初始化主体的默认空间和空收藏。 */
    Mono<Long> insertDefault(String subject, Scope scope) {
        return database.sql("""
                        INSERT INTO arte_platform_workspace_preference (subject_id, default_tenant_id, default_workspace_id, favorites, version)
                        VALUES (:subject, :tenant, :workspace, :favorites, 0)
                        """).bind("subject", subject).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .bind("favorites", json.writeWorkspaceFavorites(Set.of())).fetch().rowsUpdated();
    }

    private static DatabaseClient.GenericExecuteSpec bindScope(DatabaseClient.GenericExecuteSpec statement, String tenant, String workspace, Scope scope) {
        return scope == null ? statement.bindNull(tenant, String.class).bindNull(workspace, String.class)
                : statement.bind(tenant, scope.tenantId()).bind(workspace, scope.workspaceId());
    }

    private static Scope optionalScope(String tenant, String workspace) {
        return tenant == null && workspace == null ? null : new Scope(tenant, workspace);
    }
}
