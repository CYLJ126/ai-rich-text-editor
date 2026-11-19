package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.identity.R2dbcRbacIdentityService.PairedActor;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.DefaultMembershipGovernanceService;
import com.arte.core.application.workspace.WorkspaceAccessSupport.TenantSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.workspace.Tenant;
import com.arte.core.pojo.workspace.TenantCommands;
import com.arte.core.pojo.workspace.TenantMembership;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceCommands;
import com.arte.core.pojo.workspace.WorkspaceMembership;
import com.arte.core.pojo.workspace.WorkspaceViews.MemberView;
import com.arte.core.pojo.workspace.WorkspaceViews.TenantMemberView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.arte.app.platform.workspace.R2dbcWorkspaceWriteService.writeOne;
import static com.arte.core.constant.platform.PlatformActions.TENANT_MEMBER_MANAGE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_MEMBER_MANAGE;

/**
 * 在同一 R2DBC 事务中复核租户和工作区成员治理权限，提交成员、授权代次和幂等回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 17:25 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcMembershipManagementService {
    private static final String TENANT_ROLE = "tenant:member:role";
    private static final String WORKSPACE_ROLE = "workspace:member:role";

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceWriteService writes;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcWorkspaceMutationEffects effects;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    public R2dbcMembershipManagementService(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                            R2dbcCommandReceiptStore receipts, R2dbcWorkspaceWriteService writes, PublicOutboxStore outbox,
                                            PlatformJson json, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.writes = writes;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.effects = new R2dbcWorkspaceMutationEffects(database, transactions, outbox, ids, clock);
        this.ids = ids;
        this.clock = clock;
    }

    public Mono<CommandReceipt<TenantMemberView>> changeTenantRole(Authentication auth, TenantCommands.ChangeTenantMemberRole command) {
        String tenant = command.tenantId();
        var scope = new CommandScope(tenant, null);
        var actor = identities.requireCurrentActor(auth, subject -> target(scope, command.memberId()).defaultIfEmpty(subject));
        var meta = command.meta();
        String digest = roleDigest(command.memberId(), command.expectedMemberVersion(), command.expectedTenantVersion(), command.role());
        return transactions.required(() -> actor.flatMap(pair -> {
            var principal = pair.current().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, TENANT_ROLE, meta.operationKey());
            return tenantManager(principal, tenant).flatMap(manager -> tenantTarget(tenant, pair.relatedSubject(), command.memberId())
                    .flatMap(member -> receipts.findCurrent(identity).singleOptional().flatMap(saved -> {
                        if (saved.isPresent()) {
                            return replayRole(saved.get(), digest, DefaultMembershipGovernanceService.TENANT_MEMBER,
                                    tenantView(member), member.version(), meta);
                        }
                        if (member.state() != MembershipStateEnum.ACTIVE) return Mono.error(missing());
                        if (member.version() != command.expectedMemberVersion() || manager.tenant().version() != command.expectedTenantVersion()) {
                            return Mono.error(conflict());
                        }
                        var issuer = manager.member();
                        if (issuer.id().equals(member.id()) || member.role() == TenantRoleEnum.OWNER || member.role() == TenantRoleEnum.GUEST
                                || command.role() == TenantRoleEnum.GUEST
                                || (member.role() == TenantRoleEnum.ADMIN || command.role() == TenantRoleEnum.ADMIN) && issuer.role() != TenantRoleEnum.OWNER) {
                            return Mono.error(denied());
                        }
                        requireActive(pair);
                        return applyTenantRole(identity, digest, command, manager.tenant(), member);
                    })));
        }));
    }

    public Mono<CommandReceipt<MemberView>> changeWorkspaceRole(Authentication auth, WorkspaceCommands.ChangeMemberRole command) {
        var scope = command.scope();
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        var actor = identities.requireCurrentActor(auth, subject -> target(range, command.memberId()).defaultIfEmpty(subject));
        var meta = command.meta();
        String digest = roleDigest(command.memberId(), command.expectedMemberVersion(), command.expectedWorkspaceVersion(), command.role());
        return transactions.required(() -> actor.flatMap(pair -> {
            var principal = pair.current().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, WORKSPACE_ROLE, meta.operationKey());
            return access.currentSnapshot(principal, scope).flatMap(manager -> {
                if (DefaultRolePermissions.workspace(WORKSPACE_MEMBER_MANAGE, manager) != AccessReasonEnum.ALLOWED) return Mono.error(denied());
                return workspaceTarget(scope, pair.relatedSubject(), command.memberId()).flatMap(member ->
                        receipts.findCurrent(identity).singleOptional().flatMap(saved -> {
                            if (saved.isPresent()) {
                                return replayRole(saved.get(), digest, DefaultMembershipGovernanceService.SPACE_MEMBER,
                                        workspaceView(member), member.version(), meta);
                            }
                            if (manager.workspace().state() != WorkspaceStateEnum.ACTIVE) return Mono.error(denied());
                            if (member.state() != MembershipStateEnum.ACTIVE) return Mono.error(missing());
                            if (member.version() != command.expectedMemberVersion() || manager.workspace().version() != command.expectedWorkspaceVersion()) {
                                return Mono.error(conflict());
                            }
                            var issuer = manager.member();
                            if (issuer.id().equals(member.id()) || member.role() == WorkspaceRoleEnum.OWNER
                                    || (member.role() == WorkspaceRoleEnum.ADMIN || command.role() == WorkspaceRoleEnum.ADMIN) && issuer.role() != WorkspaceRoleEnum.OWNER) {
                                return Mono.error(denied());
                            }
                            requireActive(pair);
                            return access.lockTenantMember(scope.tenantId(), member.subjectId()).filter(parent -> parent.state() == MembershipStateEnum.ACTIVE)
                                    .switchIfEmpty(Mono.error(R2dbcMembershipManagementService::denied))
                                    .flatMap(parent -> applyWorkspaceRole(identity, digest, command, manager.workspace(), member));
                        }));
            });
        }));
    }

    private Mono<CommandReceipt<TenantMemberView>> applyTenantRole(CommandIdentity identity, String digest, TenantCommands.ChangeTenantMemberRole command,
                                                                  Tenant tenant, TenantMembership member) {
        var meta = command.meta();
        long version = Math.incrementExact(member.version());
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var update = database.sql("""
                UPDATE arte_platform_tenant_member SET role = :role, version = :version
                WHERE tenant_id = :tenant AND subject_id = :subject AND id = :id AND version = :expected AND state = 0
                """).bind("role", command.role().getValue()).bind("version", version).bind("tenant", tenant.id())
                .bind("subject", member.subjectId()).bind("id", member.id()).bind("expected", member.version());
        var value = new TenantMemberView(member.id(), member.subjectId(), command.role(), member.state(), version);
        return writeOne(update, meta).then(writes.bump(tenant, meta)).then(finish(identity, digest, meta, operation, accepted, member.id(),
                DefaultMembershipGovernanceService.TENANT_MEMBER, value, version));
    }

    private Mono<CommandReceipt<MemberView>> applyWorkspaceRole(CommandIdentity identity, String digest, WorkspaceCommands.ChangeMemberRole command,
                                                                Workspace workspace, WorkspaceMembership member) {
        var scope = workspace.scope();
        var meta = command.meta();
        long version = Math.incrementExact(member.version());
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var update = database.sql("""
                UPDATE arte_platform_workspace_member SET role = :role, version = :version
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject AND id = :id AND version = :expected AND state = 0
                """).bind("role", command.role().getValue()).bind("version", version).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .bind("subject", member.subjectId()).bind("id", member.id()).bind("expected", member.version());
        var value = new MemberView(member.id(), member.subjectId(), command.role(), member.state(), version);
        return writeOne(update, meta).then(writes.bump(workspace, meta)).then(finish(identity, digest, meta, operation, accepted, member.id(),
                DefaultMembershipGovernanceService.SPACE_MEMBER, value, version));
    }

    private Mono<TenantSnapshot> tenantManager(Principal principal, String tenant) {
        return access.lockTenant(tenant).flatMap(current -> access.lockTenantMember(tenant, principal.subjectId()).singleOptional()
                .flatMap(member -> access.tenantSnapshot(principal, tenant, current, member)))
                .flatMap(snapshot -> snapshot.tenant().type() == TenantTypeEnum.ORGANIZATION
                        && DefaultRolePermissions.tenant(TENANT_MEMBER_MANAGE, snapshot) == AccessReasonEnum.ALLOWED
                        ? Mono.just(snapshot) : Mono.error(denied()));
    }

    private Mono<String> target(CommandScope scope, String id) {
        if (scope.workspaceId() == null) {
            return database.sql("SELECT subject_id FROM arte_platform_tenant_member WHERE tenant_id = :tenant AND id = :id")
                    .bind("tenant", scope.tenantId()).bind("id", id).mapValue(String.class).one();
        }
        return database.sql("""
                SELECT subject_id FROM arte_platform_workspace_member WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :id
                """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("id", id).mapValue(String.class).one();
    }

    private Mono<TenantMembership> tenantTarget(String tenant, String subject, String id) {
        return access.lockTenantMember(tenant, subject).filter(value -> value.id().equals(id))
                .switchIfEmpty(Mono.error(R2dbcMembershipManagementService::missing));
    }

    private Mono<WorkspaceMembership> workspaceTarget(Scope scope, String subject, String id) {
        return access.lockWorkspaceMember(scope, subject).filter(value -> value.id().equals(id))
                .switchIfEmpty(Mono.error(R2dbcMembershipManagementService::missing));
    }

    private <T> Mono<CommandReceipt<T>> finish(CommandIdentity identity, String digest, CommandMeta meta, String operation, Instant accepted,
                                                String memberId, String schema, T result, long version) {
        return effects.append(identity.actorSubjectId(), identity.scope(), identity.commandType(), operation, version, Map.of("recordId", memberId))
                .then(Mono.defer(() -> writes.save(identity, digest, meta, operation, accepted, schema, result, version)));
    }

    private static <T> Mono<CommandReceipt<T>> replayRole(StoredCommandReceipt stored, String digest, String schema, T member, long version, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!schema.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || receipt.value() == null) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        if (!member.equals(receipt.value()) || version != receipt.resultVersion()) return Mono.error(denied());
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                member, version, receipt.acceptedAt(), receipt.completedAt()));
    }

    private static void requireActive(PairedActor pair) {
        if (pair.related().filter(principal -> principal.status() == PrincipalStatusEnum.ACTIVE).isEmpty()) throw missing();
    }

    private static String roleDigest(String id, long version, long parent, Enum<?> role) {
        return DefaultCommandExecutor.digest(List.of(id, Long.toString(version), Long.toString(parent), role.name()));
    }

    private static TenantMemberView tenantView(TenantMembership member) {
        return new TenantMemberView(member.id(), member.subjectId(), member.role(), member.state(), member.version());
    }

    private static MemberView workspaceView(WorkspaceMembership member) {
        return new MemberView(member.id(), member.subjectId(), member.role(), member.state(), member.version());
    }

    private static PlatformException missing() {
        return new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "membership");
    }

    private static PlatformException denied() {
        return new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "membership");
    }

    private static PlatformException conflict() {
        return new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, "membership");
    }
}
