package com.arte.app.platform.workspace;

import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.TenantCandidatePage;
import com.arte.core.pojo.workspace.WorkspaceCandidateKey;
import com.arte.core.pojo.workspace.WorkspaceCandidatePage;
import com.arte.core.utils.ContentDigests;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;

/**
 * 按当前主体读取租户和工作空间的有界成员候选，供目录服务复核当前可见性。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 10:57 ✾
 */
final class R2dbcWorkspaceDirectoryCandidateStore {
    private final DatabaseClient database;

    R2dbcWorkspaceDirectoryCandidateStore(DatabaseClient database) {
        this.database = database;
    }

    /** 按租户 ID 的数据库顺序扫描当前主体的成员候选。 */
    Mono<TenantCandidatePage> tenantCandidates(Principal principal, String after, int limit) {
        String where = after == null ? "" : " AND tenant_id > :after";
        DatabaseClient.GenericExecuteSpec query = database.sql("SELECT tenant_id FROM arte_platform_tenant_member WHERE subject_id = :subject"
                        + where + " ORDER BY tenant_id LIMIT :limit")
                .bind("subject", principal.subjectId()).bind("limit", limit + 1);
        if (after != null) {
            query = query.bind("after", after);
        }
        return query.mapValue(String.class).all().collectList()
                .map(rows -> new TenantCandidatePage(rows.subList(0, Math.min(limit, rows.size())), rows.size() <= limit));
    }

    /** 按创建时间和复合范围继续扫描当前主体的成员候选。 */
    Mono<WorkspaceCandidatePage> workspaceCandidates(Principal principal, String tenant, WorkspaceCandidateKey after, int limit) {
        String tenantFilter = tenant == null ? "" : " AND tenant_id = :tenant";
        String keyFilter = after == null ? "" : """
                 AND (workspace_created_at < :date OR (workspace_created_at = :date AND
                     (tenant_id > :afterTenant OR (tenant_id = :afterTenant AND workspace_id > :afterWorkspace))))
                """;
        DatabaseClient.GenericExecuteSpec query = database.sql("""
                        SELECT tenant_id, workspace_id, workspace_created_at FROM arte_platform_workspace_member
                        WHERE subject_digest = :digest AND subject_id = :subject
                        """ + tenantFilter + keyFilter + " ORDER BY workspace_created_at DESC, tenant_id, workspace_id LIMIT :limit")
                .bind("subject", principal.subjectId()).bind("digest", ContentDigests.sha256(principal.subjectId())).bind("limit", limit + 1);
        if (tenant != null) {
            query = query.bind("tenant", tenant);
        }
        if (after != null) {
            query = query.bind("date", PlatformUtcTimes.encode(after.createdAt()))
                    .bind("afterTenant", after.scope().tenantId()).bind("afterWorkspace", after.scope().workspaceId());
        }
        return query.map((row, metadata) -> new WorkspaceCandidateKey(
                        PlatformUtcTimes.decode(row.get("workspace_created_at", LocalDateTime.class)),
                        new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class))))
                .all().collectList()
                .map(rows -> new WorkspaceCandidatePage(rows.subList(0, Math.min(limit, rows.size())), rows.size() <= limit));
    }
}
