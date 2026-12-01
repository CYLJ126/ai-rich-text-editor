package com.arte.app.platform.workspace;

import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.enums.workspace.InvitationStateEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceMembership;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec;
import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * 保存退出工作空间时的成员撤销、邀请撤销与授权版本更新。调用方须在同一可写事务中持有治理锁。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/01 21:42 ✾
 */
final class R2dbcWorkspaceLeaveStore {

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;

    R2dbcWorkspaceLeaveStore(DatabaseClient database, PublicTransactionRunner transactions) {
        this.database = database;
        this.transactions = transactions;
    }

    Mono<Long> revokeMember(WorkspaceMembership member, long version) {
        Scope scope = member.scope();
        return transactions.requireWritable().then(database.sql("""
                        UPDATE arte_platform_workspace_member SET state = :revoked, version = :version
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :id AND version = :expected
                        """).bind("revoked", MembershipStateEnum.REVOKED.getValue()).bind("version", version)
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("id", member.id())
                .bind("expected", member.version()).fetch().rowsUpdated());
    }

    Mono<Void> revokeInvitations(CommandScope scope, String subject) {
        String workspaceFilter = scope.workspaceId() == null ? "" : " AND workspace_id = :workspace";
        GenericExecuteSpec update = database.sql("""
                        UPDATE arte_platform_membership_invitation SET state = :revoked, version = version + 1
                        WHERE tenant_id = :tenant AND target_subject_id = :subject AND state = :pending
                        """ + workspaceFilter)
                .bind("revoked", InvitationStateEnum.REVOKED.getValue()).bind("pending", InvitationStateEnum.PENDING.getValue())
                .bind("tenant", scope.tenantId()).bind("subject", subject);
        if (scope.workspaceId() != null) {
            update = update.bind("workspace", scope.workspaceId());
        }
        return transactions.requireWritable().then(update.then());
    }

    Mono<Long> advanceWorkspaceAuthorization(Workspace workspace, Instant updatedAt) {
        Scope scope = workspace.scope();
        return transactions.requireWritable().then(database.sql("""
                        UPDATE arte_platform_workspace SET version = :version, auth_epoch = :epoch, updated_at = :time
                        WHERE tenant_id = :tenant AND id = :workspace AND version = :expected
                        """).bind("version", Math.incrementExact(workspace.version())).bind("epoch", Math.incrementExact(workspace.authEpoch()))
                .bind("time", PlatformUtcTimes.encode(updatedAt)).bind("tenant", scope.tenantId())
                .bind("workspace", scope.workspaceId()).bind("expected", workspace.version()).fetch().rowsUpdated());
    }
}
