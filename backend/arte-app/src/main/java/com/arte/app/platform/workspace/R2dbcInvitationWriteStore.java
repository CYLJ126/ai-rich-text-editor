package com.arte.app.platform.workspace;

import com.arte.app.platform.workspace.R2dbcWorkspaceWriteService.InvitationRow;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.enums.workspace.InvitationStateEnum;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Scope;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.LocalDateTime;

/**
 * 在调用方事务中读取、锁定和写入租户或工作空间邀请。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:23 ✾
 */
final class R2dbcInvitationWriteStore {
    private static final String INVITATION_SELECT = """
            SELECT id, tenant_id, workspace_id, target_subject_id, issued_by, role, state, expires_at, version
            FROM arte_platform_membership_invitation WHERE id = :id
            """;

    private final DatabaseClient database;

    R2dbcInvitationWriteStore(DatabaseClient database) {
        this.database = database;
    }

    /** 锁定同一范围和目标主体的有效待处理邀请。 */
    Mono<Boolean> pending(CommandScope scope, String target, Instant now) {
        DatabaseClient.GenericExecuteSpec query = database.sql("""
                        SELECT id FROM arte_platform_membership_invitation
                        WHERE tenant_id = :tenant AND workspace_id <=> :workspace AND target_subject_id = :subject
                          AND state = :pending AND expires_at > :now ORDER BY id LIMIT 1 FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("subject", target).bind("pending", InvitationStateEnum.PENDING.getValue())
                .bind("now", PlatformUtcTimes.encode(now));
        return bindInvitationWorkspace(query, scope).mapValue(String.class).one().hasElement();
    }

    /** 保存已经完成授权和时间校验的新邀请。 */
    Mono<Long> insert(InvitationRow row) {
        DatabaseClient.GenericExecuteSpec insert = database.sql("""
                        INSERT INTO arte_platform_membership_invitation
                            (id, tenant_id, workspace_id, target_subject_id, issued_by, role, state, expires_at, accepted_member_id, version)
                        VALUES (:id, :tenant, :workspace, :target, :issuer, :role, :state, :expires, NULL, 0)
                        """).bind("id", row.id()).bind("tenant", row.scope().tenantId()).bind("target", row.subject())
                .bind("issuer", row.issuer()).bind("role", row.role()).bind("state", row.state()).bind("expires", PlatformUtcTimes.encode(row.expiresAt()));
        return bindInvitationWorkspace(insert, row.scope()).fetch().rowsUpdated();
    }

    /** 按复合范围锁定单条邀请。 */
    Mono<InvitationRow> lockedInvitation(String id, CommandScope scope) {
        DatabaseClient.GenericExecuteSpec query = database.sql(INVITATION_SELECT + " AND tenant_id = :tenant AND workspace_id <=> :workspace FOR UPDATE")
                .bind("id", id).bind("tenant", scope.tenantId());
        return readInvitation(bindInvitationWorkspace(query, scope));
    }

    private static DatabaseClient.GenericExecuteSpec bindInvitationWorkspace(DatabaseClient.GenericExecuteSpec query, CommandScope scope) {
        return scope.workspaceId() == null ? query.bindNull("workspace", String.class) : query.bind("workspace", scope.workspaceId());
    }

    Mono<Long> updateInvitation(InvitationRow row, InvitationStateEnum state, String acceptedMember) {
        DatabaseClient.GenericExecuteSpec update = database.sql("""
                        UPDATE arte_platform_membership_invitation SET state = :state, accepted_member_id = :member, version = :version
                        WHERE id = :id AND target_subject_id = :subject AND state = :pending AND version = :expected
                        """).bind("id", row.id()).bind("subject", row.subject()).bind("state", state.getValue())
                .bind("pending", row.state()).bind("version", Math.incrementExact(row.version())).bind("expected", row.version());
        return (acceptedMember == null ? update.bindNull("member", String.class) : update.bind("member", acceptedMember))
                .fetch().rowsUpdated();
    }

    /** 在提交关闭的事务中撤回空间的全部待处理邀请。 */
    Mono<Void> revokePendingForWorkspace(Scope scope) {
        return database.sql("""
                        UPDATE arte_platform_membership_invitation SET state = 2, version = version + 1
                        WHERE tenant_id = :tenant AND workspace_id = :space AND state = 0
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).then();
    }

    Mono<InvitationRow> invitation(String id, String subject, boolean tenantOnly, boolean lock) {
        return readInvitation(database.sql(INVITATION_SELECT + " AND target_subject_id = :subject"
                        + (tenantOnly ? " AND workspace_id IS NULL" : " AND workspace_id IS NOT NULL") + (lock ? " FOR UPDATE" : ""))
                .bind("id", id).bind("subject", subject));
    }

    private Mono<InvitationRow> readInvitation(DatabaseClient.GenericExecuteSpec query) {
        return query.map((row, metadata) -> new InvitationRow(row.get("id", String.class),
                new CommandScope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                row.get("target_subject_id", String.class), row.get("issued_by", String.class), row.get("role", Integer.class), row.get("state", Integer.class),
                PlatformUtcTimes.decode(row.get("expires_at", LocalDateTime.class)), row.get("version", Long.class))).one();
    }
}
