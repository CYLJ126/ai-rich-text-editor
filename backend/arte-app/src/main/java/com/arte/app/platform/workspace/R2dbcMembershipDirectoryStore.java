package com.arte.app.platform.workspace;

import com.arte.app.platform.workspace.R2dbcMembershipManagementService.InvitationRow;
import com.arte.app.platform.workspace.R2dbcMembershipManagementService.MemberRow;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.workspace.DefaultMembershipGovernanceService.InvitationCounts;
import com.arte.core.enums.workspace.InvitationStateEnum;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * 在调用方事务中读取成员和邀请的分页投影及待处理计数。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:09 ✾
 */
final class R2dbcMembershipDirectoryStore {
    private final DatabaseClient database;

    R2dbcMembershipDirectoryStore(DatabaseClient database) {
        this.database = database;
    }

    /** 在启动时确认当前邀请表包含运行所需的列。 */
    Mono<Void> checkInvitationColumns() {
        return database.sql("""
                SELECT id, tenant_id, workspace_id, target_subject_id, issued_by, role, state, expires_at, accepted_member_id, version
                FROM arte_platform_membership_invitation WHERE 1=0
                """).then();
    }

    /** 统计当前主体尚未过期的租户和空间邀请。 */
    Mono<InvitationCounts> pendingCounts(String subject, Instant now) {
        return database.sql("""
                        SELECT COUNT(CASE WHEN workspace_id IS NULL THEN 1 END) AS tenant_count,
                               COUNT(CASE WHEN workspace_id IS NOT NULL THEN 1 END) AS workspace_count
                        FROM arte_platform_membership_invitation
                        WHERE target_subject_id = :subject AND state = :pending AND expires_at > :now
                        """).bind("subject", subject).bind("pending", InvitationStateEnum.PENDING.getValue())
                .bind("now", PlatformUtcTimes.encode(now)).map((row, metadata) ->
                        new InvitationCounts(row.get("tenant_count", Long.class), row.get("workspace_count", Long.class))).one();
    }

    /** 以同一个业务时刻查询邀请总数、记录和有效状态。 */
    Mono<PageResult<InvitationProjection>> invitations(CommandScope range, String subject, boolean workspace, PageQuery page,
                                                        InvitationStateEnum state, Instant now) {
        boolean inbox = subject != null;
        Map<String, Object> bindings = new HashMap<>();
        StringBuilder where = new StringBuilder(workspace ? " WHERE i.workspace_id IS NOT NULL" : " WHERE i.workspace_id IS NULL");
        if (inbox) {
            where.append(" AND i.target_subject_id = :subject");
            bindings.put("subject", subject);
        } else {
            where.append(" AND i.tenant_id = :tenant");
            bindings.put("tenant", range.tenantId());
            if (workspace) {
                where.append(" AND i.workspace_id = :workspace");
                bindings.put("workspace", range.workspaceId());
            }
        }
        if (state != null) {
            switch (state) {
                case PENDING -> where.append(" AND i.state = :state AND i.expires_at > :now");
                case EXPIRED -> where.append(" AND (i.state = :state OR (i.state = :pending AND i.expires_at <= :now))");
                default -> where.append(" AND i.state = :state");
            }
            bindings.put("state", state.getValue());
            if (state == InvitationStateEnum.PENDING || state == InvitationStateEnum.EXPIRED) {
                bindings.put("now", PlatformUtcTimes.encode(now));
            }
            if (state == InvitationStateEnum.EXPIRED) {
                bindings.put("pending", InvitationStateEnum.PENDING.getValue());
            }
        }
        long offset = Math.multiplyExact(page.current() - 1, page.size());
        return database.sql("SELECT COUNT(*) FROM arte_platform_membership_invitation i" + where).bindValues(bindings).mapValue(Long.class).one()
                .flatMap(total -> database.sql("""
                                SELECT i.id, i.tenant_id, i.workspace_id, i.target_subject_id, i.issued_by, i.role, i.state, i.expires_at,
                                       i.version, t.name AS tenant_name, t.type AS tenant_type, t.personal_subject_id, w.name AS workspace_name
                                FROM arte_platform_membership_invitation i
                                LEFT JOIN arte_platform_tenant t ON t.id = i.tenant_id
                                LEFT JOIN arte_platform_workspace w ON w.tenant_id = i.tenant_id AND w.id = i.workspace_id
                                """ + where + " ORDER BY i.state, i.expires_at DESC, i.id LIMIT :size OFFSET :offset")
                        .bindValues(bindings).bind("size", page.size()).bind("offset", offset)
                        .map((row, metadata) -> invitationProjection(row, now)).all().collectList()
                        .map(rows -> new PageResult<>(page.current(), page.size(), total, rows)));
    }

    private static InvitationProjection invitationProjection(Row row, Instant now) {
        String tenant = row.get("tenant_id", String.class);
        String workspace = row.get("workspace_id", String.class);
        String tenantName = row.get("tenant_name", String.class);
        Instant expiry = PlatformUtcTimes.decode(row.get("expires_at", LocalDateTime.class));
        int state = row.get("state", Integer.class);
        if (state == InvitationStateEnum.PENDING.getValue() && !expiry.isAfter(now)) {
            state = InvitationStateEnum.EXPIRED.getValue();
        }
        String boundary = workspace == null ? "仅加入此组织，不自动加入任何工作空间或获得资源读取权限。"
                : "仅加入此工作空间，不开放其他空间；私有文章、会话和凭据仍按各自权限保护。负责人交接不改变空间归属。";
        InvitationRow view = new InvitationRow(row.get("id", String.class), workspace == null ? tenant : null,
                workspace == null ? null : new Scope(tenant, workspace), row.get("target_subject_id", String.class), null,
                workspace == null ? tenantName : row.get("workspace_name", String.class),
                workspace == null ? null : row.get("role", Integer.class), state, expiry, row.get("version", Long.class),
                tenantName, row.get("tenant_type", Integer.class), null, null, boundary);
        return new InvitationProjection(view, row.get("personal_subject_id", String.class), row.get("issued_by", String.class));
    }

    /** 按租户与可选工作空间范围读取成员总数和当前页。 */
    Mono<PageResult<MemberRow>> members(CommandScope scope, PageQuery page) {
        long offset = Math.multiplyExact(page.current() - 1, page.size());
        String range = scope.workspaceId() == null ? " FROM arte_platform_tenant_member WHERE tenant_id = :tenant"
                : " FROM arte_platform_workspace_member WHERE tenant_id = :tenant AND workspace_id = :workspace";
        return memberQuery("SELECT COUNT(*)" + range, scope).mapValue(Long.class).one().flatMap(total ->
                memberQuery("SELECT id, subject_id, role, state, version" + range + " ORDER BY id LIMIT :size OFFSET :offset", scope)
                        .bind("size", page.size()).bind("offset", offset).map((row, metadata) -> new MemberRow(row.get("id", String.class),
                                row.get("subject_id", String.class), null, row.get("role", Integer.class),
                                row.get("state", Integer.class), row.get("version", Long.class))).all().collectList()
                        .map(rows -> new PageResult<>(page.current(), page.size(), total, rows)));
    }

    private DatabaseClient.GenericExecuteSpec memberQuery(String sql, CommandScope scope) {
        DatabaseClient.GenericExecuteSpec query = database.sql(sql).bind("tenant", scope.tenantId());
        return scope.workspaceId() == null ? query : query.bind("workspace", scope.workspaceId());
    }

    /**
     * 已读取的邀请展示字段和待解析的主体名称。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 09:25 ✾
     */
    record InvitationProjection(InvitationRow view, String host, String issuer) {
    }
}
