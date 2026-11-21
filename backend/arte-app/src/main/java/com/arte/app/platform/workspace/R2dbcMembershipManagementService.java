package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.identity.R2dbcRbacIdentityService.PairedActor;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.DefaultCommandReceiptQueryService;
import com.arte.core.application.workspace.DefaultMembershipGovernanceService;
import com.arte.core.application.workspace.DefaultMembershipGovernanceService.InvitationCounts;
import com.arte.core.application.workspace.WorkspaceAccessSupport.TenantSnapshot;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.InvitationStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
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
import com.arte.core.pojo.workspace.WorkspaceViews.MembershipCapabilities;
import com.arte.core.pojo.workspace.WorkspaceViews.TenantMemberView;
import com.arte.core.pojo.workspace.WorkspaceViews.TenantView;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.arte.app.platform.workspace.R2dbcWorkspaceWriteService.writeOne;
import static com.arte.core.constant.platform.PlatformActions.TENANT_MEMBER_MANAGE;
import static com.arte.core.constant.platform.PlatformActions.TENANT_OWNER_TRANSFER;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_MEMBER_MANAGE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_INVITE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_OWNER_TRANSFER;

/**
 * 在 R2DBC 事务内核验成员治理权限，查询成员列表或提交成员、授权代次与幂等回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 17:25 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcMembershipManagementService implements SmartInitializingSingleton {
    private static final String TENANT_ROLE = "tenant:member:role";
    private static final String WORKSPACE_ROLE = "workspace:member:role";
    private static final String TENANT_REMOVE = "tenant:member:remove";
    private static final String WORKSPACE_REMOVE = "workspace:member:remove";
    private static final String TENANT_TRANSFER = "tenant:member:transfer";
    private static final String WORKSPACE_TRANSFER = "workspace:member:transfer";
    private static final List<String> RECEIPT_TYPES = List.of(TENANT_ROLE, WORKSPACE_ROLE, TENANT_REMOVE, WORKSPACE_REMOVE,
            TENANT_TRANSFER, WORKSPACE_TRANSFER);
    private static final String VOID = DefaultMembershipGovernanceService.VOID;
    private static final String TENANT_VIEW = "tenant:view:v1";
    private static final String WORKSPACE_VIEW = "workspace:view:v1";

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

    @Override
    public void afterSingletonsInstantiated() {
        database.sql("""
                SELECT id, tenant_id, workspace_id, target_subject_id, issued_by, role, state, expires_at, accepted_member_id, version
                FROM arte_platform_membership_invitation WHERE 1=0
                """).then().block(java.time.Duration.ofSeconds(30));
    }


    public Mono<PageResult<MemberRow>> listTenantMembers(Authentication authentication, String tenant, PageQuery page) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> tenantManager(current.actor().principal(), tenant)
                .then(members(new CommandScope(tenant, null), page))));
    }

    public Mono<PageResult<MemberRow>> listWorkspaceMembers(Authentication authentication, Scope scope, PageQuery page) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> workspaceManager(current.actor().principal(), scope)
                .then(members(new CommandScope(scope.tenantId(), scope.workspaceId()), page))));
    }

    public Mono<MembershipCapabilities> capabilities(Authentication authentication, String tenant, Scope scope) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            if (scope == null) return tenantSnapshot(principal, tenant).map(snapshot -> {
                boolean organization = snapshot.tenant().type() == TenantTypeEnum.ORGANIZATION;
                var role = snapshot.member().role();
                boolean owner = organization && role == TenantRoleEnum.OWNER;
                boolean manage = owner || organization && role == TenantRoleEnum.ADMIN;
                return new MembershipCapabilities(true, manage, manage, owner, owner, false,
                        manage ? snapshot.member().id() : null, manage ? snapshot.member().version() : null);
            });
            return access.currentSnapshot(principal, scope).flatMap(snapshot -> {
                var role = snapshot.member().role();
                boolean writable = snapshot.workspace().state() == WorkspaceStateEnum.ACTIVE;
                boolean owner = role == WorkspaceRoleEnum.OWNER;
                boolean manage = owner || role == WorkspaceRoleEnum.ADMIN;
                return (writable && owner ? defaultWorkspace(snapshot).map(value -> !value) : Mono.just(false)).map(transfer ->
                        new MembershipCapabilities(true, manage, writable && manage, writable && owner, transfer, !owner,
                                snapshot.member().id(), snapshot.member().version(), !writable));
            });
        }));
    }

    public Mono<InvitationCounts> pendingInvitationCounts(Authentication authentication) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> database.sql("""
                        SELECT COUNT(CASE WHEN workspace_id IS NULL THEN 1 END) AS tenant_count,
                               COUNT(CASE WHEN workspace_id IS NOT NULL THEN 1 END) AS workspace_count
                        FROM arte_platform_membership_invitation
                        WHERE target_subject_id = :subject AND state = :pending AND expires_at > :now
                        """).bind("subject", current.actor().principal().subjectId()).bind("pending", InvitationStateEnum.PENDING.getValue())
                .bind("now", PlatformUtcTimes.encode(PlatformTimes.businessNow(clock))).map((row, metadata) ->
                        new InvitationCounts(row.get("tenant_count", Long.class), row.get("workspace_count", Long.class))).one()));
    }

    public Mono<InvitationTarget> invitationTarget(Authentication authentication, String tenant, Scope scope, String accountName) {
        String name = accountName.strip();
        var actor = identities.requireCurrentActor(authentication);
        var allowed = transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            return scope == null ? tenantManager(principal, tenant).then() : access.currentSnapshot(principal, scope)
                    .flatMap(snapshot -> requireAllowed(DefaultRolePermissions.workspace(WORKSPACE_INVITE, snapshot)));
        }));
        // 邀请权限复核后再锁目标账号，避免跨用户查询反向锁定主体。
        return allowed.then(transactions.required(() -> identities.findInvitationPrincipal(name)
                .map(principal -> new InvitationTarget(principal.subjectId(), name))
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "invitation-target")))));
    }

    public Mono<PageResult<InvitationRow>> listInvitations(Authentication authentication, CommandScope range, PageQuery page,
                                                           InvitationStateEnum state) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            boolean workspace = range.workspaceId() != null;
            var authority = workspace ? workspaceManager(principal, new Scope(range.tenantId(), range.workspaceId())).then()
                    : tenantManager(principal, range.tenantId()).then();
            return authority.then(Mono.defer(() -> invitationPage(range, null, workspace, page, state)));
        }));
    }

    public Mono<PageResult<InvitationRow>> listMyInvitations(Authentication authentication, boolean workspace, PageQuery page,
                                                             InvitationStateEnum state) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current ->
                invitationPage(null, current.actor().principal().subjectId(), workspace, page, state)));
    }

    private Mono<PageResult<InvitationRow>> invitationPage(CommandScope range, String subject, boolean workspace, PageQuery page,
                                                           InvitationStateEnum state) {
        Instant now = PlatformTimes.businessNow(clock);
        boolean inbox = subject != null;
        var bindings = new HashMap<String, Object>();
        var where = new StringBuilder(workspace ? " WHERE i.workspace_id IS NOT NULL" : " WHERE i.workspace_id IS NULL");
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
            if (state == InvitationStateEnum.PENDING || state == InvitationStateEnum.EXPIRED) bindings.put("now", PlatformUtcTimes.encode(now));
            if (state == InvitationStateEnum.EXPIRED) bindings.put("pending", InvitationStateEnum.PENDING.getValue());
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
                        .flatMap(rows -> Flux.fromIterable(rows).concatMap(value -> invitationNames(value, inbox), 1).collectList())
                        .map(visible -> new PageResult<>(page.current(), page.size(), total, visible)));
    }

    private static InvitationProjection invitationProjection(io.r2dbc.spi.Row row, Instant now) {
        String tenant = row.get("tenant_id", String.class);
        String workspace = row.get("workspace_id", String.class);
        String tenantName = row.get("tenant_name", String.class);
        var expiry = PlatformUtcTimes.decode(row.get("expires_at", LocalDateTime.class));
        int state = row.get("state", Integer.class);
        if (state == InvitationStateEnum.PENDING.getValue() && !expiry.isAfter(now)) state = InvitationStateEnum.EXPIRED.getValue();
        String boundary = workspace == null ? "仅加入此组织，不自动加入任何工作空间或获得资源读取权限。"
                : "仅加入此工作空间，不开放其他空间；私有文章、会话和凭据仍按各自权限保护。负责人交接不改变空间归属。";
        var view = new InvitationRow(row.get("id", String.class), workspace == null ? tenant : null,
                workspace == null ? null : new Scope(tenant, workspace), row.get("target_subject_id", String.class), null,
                workspace == null ? tenantName : row.get("workspace_name", String.class),
                workspace == null ? null : row.get("role", Integer.class), state, expiry, row.get("version", Long.class),
                tenantName, row.get("tenant_type", Integer.class), null, null, boundary);
        return new InvitationProjection(view, row.get("personal_subject_id", String.class), row.get("issued_by", String.class));
    }

    private Mono<InvitationRow> invitationNames(InvitationProjection projection, boolean inbox) {
        var view = projection.view();
        return invitationName(inbox ? null : view.targetSubjectId()).flatMap(target -> invitationName(projection.host())
                .flatMap(host -> invitationName(projection.issuer()).map(issuer -> new InvitationRow(view.invitationId(), view.tenantId(),
                        view.scope(), view.targetSubjectId(), target.orElse(null), view.targetName(), view.role(), view.state(), view.expiresAt(),
                        view.version(), view.tenantName(), view.tenantType(), host.orElse(null), issuer.orElse(null), view.sharingBoundary()))));
    }

    private Mono<Optional<String>> invitationName(String subject) {
        return subject == null ? Mono.just(Optional.empty()) : identities.displayName(subject).singleOptional();
    }

    /**
     * 邀请列表展示的范围、状态和发起人信息。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 09:25 ✾
     */
    public record InvitationRow(String invitationId, String tenantId, Scope scope, String targetSubjectId,
                                String targetDisplayName, String targetName, Integer role, int state,
                                Instant expiresAt, long version, String tenantName, Integer tenantType,
                                String hostDisplayName, String inviterDisplayName, String sharingBoundary) {
    }

    /**
     * 已读取的邀请展示字段和待解析的主体名称。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 09:25 ✾
     */
    private record InvitationProjection(InvitationRow view, String host, String issuer) {
    }

    /**
     * 已有启用账户的邀请目标显示信息。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 09:22 ✾
     */
    public record InvitationTarget(String subjectId, String displayName) {
    }

    private Mono<PageResult<MemberRow>> members(CommandScope scope, PageQuery page) {
        long offset = Math.multiplyExact(page.current() - 1, page.size());
        String range = scope.workspaceId() == null ? " FROM arte_platform_tenant_member WHERE tenant_id = :tenant"
                : " FROM arte_platform_workspace_member WHERE tenant_id = :tenant AND workspace_id = :workspace";
        return memberQuery("SELECT COUNT(*)" + range, scope).mapValue(Long.class).one().flatMap(total ->
                memberQuery("SELECT id, subject_id, role, state, version" + range + " ORDER BY id LIMIT :size OFFSET :offset", scope)
                        .bind("size", page.size()).bind("offset", offset).map((row, metadata) -> new MemberRow(row.get("id", String.class),
                                row.get("subject_id", String.class), null, row.get("role", Integer.class),
                                row.get("state", Integer.class), row.get("version", Long.class))).all().collectList()
                        .flatMap(rows -> Flux.fromIterable(rows).concatMap(row -> identities.displayName(row.subjectId()).singleOptional()
                                .map(name -> new MemberRow(row.memberId(), row.subjectId(), name.orElse(null), row.role(), row.state(), row.version())), 1)
                                .collectList().map(visible -> new PageResult<>(page.current(), page.size(), total, visible))));
    }

    private DatabaseClient.GenericExecuteSpec memberQuery(String sql, CommandScope scope) {
        var query = database.sql(sql).bind("tenant", scope.tenantId());
        return scope.workspaceId() == null ? query : query.bind("workspace", scope.workspaceId());
    }

    /**
     * 成员列表对外显示的角色、状态和当前可见的账户名称。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 09:17 ✾
     */
    public record MemberRow(String memberId, String subjectId, String displayName, int role, int state, long version) {
    }

    public Mono<CommandReceipt<?>> receipt(Authentication auth, String operationId) {
        PlatformChecks.id(operationId, "operationId");
        var actor = identities.requireCurrentActor(auth, subject -> receipts.findByOperationId(operationId, RECEIPT_TYPES)
                .filter(located -> located.identity().actorSubjectId().equals(subject))
                .map(located -> switch (located.receipt().value()) {
                    case TenantMemberView view -> view.subjectId();
                    case MemberView view -> view.subjectId();
                    case null, default -> subject;
                }).defaultIfEmpty(subject));
        return transactions.required(() -> actor.flatMap(current -> receipts.findByOperationId(operationId, RECEIPT_TYPES)
                .flatMap(located -> verifyReceipt(current, located))));
    }

    private Mono<CommandReceipt<?>> verifyReceipt(PairedActor current, StoredCommandReceipt located) {
        var principal = current.current().actor().principal();
        var identity = located.identity();
        if (!identity.actorSubjectId().equals(principal.subjectId())) return Mono.error(missing());
        var range = identity.scope();
        var receipt = located.receipt();
        String type = identity.commandType();
        String schema = switch (type) {
            case TENANT_ROLE -> DefaultMembershipGovernanceService.TENANT_MEMBER;
            case WORKSPACE_ROLE -> DefaultMembershipGovernanceService.SPACE_MEMBER;
            case TENANT_TRANSFER -> TENANT_VIEW;
            case WORKSPACE_TRANSFER -> WORKSPACE_VIEW;
            default -> VOID;
        };
        if (range.tenantId() == null || (range.workspaceId() == null) != type.startsWith("tenant:")
                || !schema.equals(located.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED) return Mono.error(unavailable());

        String tenant = range.tenantId();
        var scope = range.workspaceId() == null ? null : new Scope(tenant, range.workspaceId());
        Mono<?> manager = scope == null ? tenantManager(principal, tenant) : workspaceManager(principal, scope);
        return manager.then(receipts.lockUnchanged(located)).flatMap(stored -> {
            long version = receipt.resultVersion();
            Mono<Boolean> matches = switch (receipt.value()) {
                case TenantMemberView view when TENANT_ROLE.equals(type) && current.relatedSubject().equals(view.subjectId()) ->
                        access.lockTenantMember(tenant, view.subjectId()).map(member -> version == view.version() && tenantView(member).equals(view));
                case MemberView view when WORKSPACE_ROLE.equals(type) && current.relatedSubject().equals(view.subjectId()) ->
                        access.lockWorkspaceMember(scope, view.subjectId()).map(member -> version == view.version() && workspaceView(member).equals(view));
                case TenantView view when TENANT_TRANSFER.equals(type) -> Mono.just(tenant.equals(view.id()) && version == view.version());
                case WorkspaceView view when WORKSPACE_TRANSFER.equals(type) -> Mono.just(scope.equals(view.scope()) && version == view.version());
                case null -> Mono.just(VOID.equals(schema));
                default -> Mono.error(unavailable());
            };
            return matches.filter(Boolean::booleanValue).switchIfEmpty(Mono.error(R2dbcMembershipManagementService::denied))
                    .map(ignored -> DefaultCommandReceiptQueryService.replay(stored.receipt()));
        });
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
                        if (protectedTarget(issuer, member) || member.role() == TenantRoleEnum.GUEST || command.role() == TenantRoleEnum.GUEST
                                || command.role() == TenantRoleEnum.ADMIN && issuer.role() != TenantRoleEnum.OWNER) {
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
            return workspaceManager(principal, scope).flatMap(manager -> {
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
                            if (protectedTarget(issuer, member) || command.role() == WorkspaceRoleEnum.ADMIN && issuer.role() != WorkspaceRoleEnum.OWNER) {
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

    public Mono<CommandReceipt<Void>> removeTenant(Authentication auth, TenantCommands.RemoveTenantMember command) {
        String tenant = command.tenantId();
        var scope = new CommandScope(tenant, null);
        var actor = identities.requireCurrentActor(auth, subject -> target(scope, command.memberId()).defaultIfEmpty(subject));
        var meta = command.meta();
        String digest = DefaultCommandExecutor.digest(List.of(command.memberId(), Long.toString(command.expectedMemberVersion()),
                Long.toString(command.expectedTenantVersion())));
        return transactions.required(() -> actor.flatMap(pair -> {
            var principal = pair.current().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, TENANT_REMOVE, meta.operationKey());
            return tenantManager(principal, tenant).flatMap(manager -> tenantTarget(tenant, pair.relatedSubject(), command.memberId())
                    .flatMap(member -> receipts.findCurrent(identity).singleOptional().flatMap(saved -> {
                        if (saved.isPresent()) return replayRemoval(saved.get(), digest, meta);
                        if (member.state() != MembershipStateEnum.ACTIVE) return Mono.error(missing());
                        if (member.version() != command.expectedMemberVersion() || manager.tenant().version() != command.expectedTenantVersion()) {
                            return Mono.error(conflict());
                        }
                        if (protectedTarget(manager.member(), member)) return Mono.error(denied());
                        long version = Math.incrementExact(manager.tenant().version());
                        Instant accepted = PlatformTimes.businessNow(clock);
                        String operation = ids.nextId();
                        return writes.revokeTenantAccess(tenant, member.subjectId()).then(writes.revokeInvitations(scope, member.subjectId()))
                                .then(replace(member, member.role(), MembershipStateEnum.REVOKED, meta))
                                .then(writes.bump(manager.tenant(), meta))
                                .then(this.<Void>finish(identity, digest, meta, operation, accepted, member.id(), VOID, null, version));
                    })));
        }));
    }

    public Mono<CommandReceipt<Void>> removeWorkspace(Authentication auth, WorkspaceCommands.RemoveMember command) {
        var scope = command.scope();
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        var actor = identities.requireCurrentActor(auth, subject -> target(range, command.memberId()).defaultIfEmpty(subject));
        var meta = command.meta();
        String digest = DefaultCommandExecutor.digest(List.of(command.memberId(), Long.toString(command.expectedMemberVersion()),
                Long.toString(command.expectedWorkspaceVersion())));
        return transactions.required(() -> actor.flatMap(pair -> {
            var principal = pair.current().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, WORKSPACE_REMOVE, meta.operationKey());
            return workspaceManager(principal, scope).flatMap(manager -> workspaceTarget(scope, pair.relatedSubject(), command.memberId())
                    .flatMap(member -> receipts.findCurrent(identity).singleOptional().flatMap(saved -> {
                        if (saved.isPresent()) return replayRemoval(saved.get(), digest, meta);
                        if (member.state() != MembershipStateEnum.ACTIVE) return Mono.error(missing());
                        if (member.version() != command.expectedMemberVersion() || manager.workspace().version() != command.expectedWorkspaceVersion()) {
                            return Mono.error(conflict());
                        }
                        if (protectedTarget(manager.member(), member)) return Mono.error(denied());
                        long version = Math.incrementExact(member.version());
                        Instant accepted = PlatformTimes.businessNow(clock);
                        String operation = ids.nextId();
                        return replace(member, member.role(), MembershipStateEnum.REVOKED, meta)
                                .then(writes.revokeInvitations(range, member.subjectId()))
                                .then(writes.bump(manager.workspace(), meta))
                                .then(this.<Void>finish(identity, digest, meta, operation, accepted, member.id(), VOID, null, version));
                    })));
        }));
    }

    public Mono<CommandReceipt<TenantView>> transferTenant(Authentication auth, TenantCommands.TransferTenantOwner command) {
        String tenant = command.tenantId();
        var scope = new CommandScope(tenant, null);
        var actor = identities.requireCurrentActor(auth, subject -> target(scope, command.targetMemberId()).defaultIfEmpty(subject));
        var meta = command.meta();
        String digest = transferDigest(command.targetMemberId(), command.expectedOwnerMemberVersion(), command.expectedTargetMemberVersion(),
                command.expectedTenantVersion());
        return transactions.required(() -> actor.flatMap(pair -> {
            var principal = pair.current().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, TENANT_TRANSFER, meta.operationKey());
            return tenantManager(principal, tenant).flatMap(manager -> tenantTarget(tenant, pair.relatedSubject(), command.targetMemberId())
                    .flatMap(member -> receipts.findCurrent(identity).singleOptional().flatMap(saved -> {
                        if (saved.isPresent()) {
                            var stored = saved.get();
                            var value = receiptValue(stored, digest, TENANT_VIEW, TenantView.class, meta);
                            return tenant.equals(value.id()) && value.version() == stored.receipt().resultVersion()
                                    ? replay(stored, value) : Mono.error(denied());
                        }
                        if (DefaultRolePermissions.tenant(TENANT_OWNER_TRANSFER, manager) != AccessReasonEnum.ALLOWED) return Mono.error(denied());
                        if (member.state() != MembershipStateEnum.ACTIVE) return Mono.error(missing());
                        var owner = manager.member();
                        if (owner.version() != command.expectedOwnerMemberVersion() || member.version() != command.expectedTargetMemberVersion()
                                || manager.tenant().version() != command.expectedTenantVersion()) return Mono.error(conflict());
                        if (member.role() != TenantRoleEnum.ADMIN && member.role() != TenantRoleEnum.MEMBER) return Mono.error(denied());
                        requireActive(pair);
                        var current = manager.tenant();
                        long version = Math.incrementExact(current.version());
                        var result = new TenantView(tenant, current.name(), current.type(), current.state(), TenantRoleEnum.ADMIN, version);
                        Instant accepted = PlatformTimes.businessNow(clock);
                        String operation = ids.nextId();
                        return replace(owner, TenantRoleEnum.ADMIN, MembershipStateEnum.ACTIVE, meta)
                                .then(replace(member, TenantRoleEnum.OWNER, MembershipStateEnum.ACTIVE, meta))
                                .then(writes.bump(current, meta)).then(finish(identity, digest, meta, operation, accepted, member.id(), TENANT_VIEW, result, version));
                    })));
        }));
    }

    public Mono<CommandReceipt<WorkspaceView>> transferWorkspace(Authentication auth, WorkspaceCommands.TransferOwner command) {
        var scope = command.scope();
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        var actor = identities.requireCurrentActor(auth, subject -> target(range, command.targetMemberId()).defaultIfEmpty(subject));
        var meta = command.meta();
        String digest = transferDigest(command.targetMemberId(), command.expectedOwnerMemberVersion(), command.expectedTargetMemberVersion(),
                command.expectedWorkspaceVersion());
        return transactions.required(() -> actor.flatMap(pair -> {
            var principal = pair.current().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, WORKSPACE_TRANSFER, meta.operationKey());
            return workspaceManager(principal, scope).flatMap(manager -> workspaceTarget(scope, pair.relatedSubject(), command.targetMemberId())
                    .flatMap(member -> receipts.findCurrent(identity).singleOptional().flatMap(saved -> {
                        if (saved.isPresent()) {
                            var stored = saved.get();
                            var value = receiptValue(stored, digest, WORKSPACE_VIEW, WorkspaceView.class, meta);
                            return scope.equals(value.scope()) && value.version() == stored.receipt().resultVersion()
                                    ? replay(stored, value) : Mono.error(denied());
                        }
                        return requireWorkspaceTransfer(manager).then(Mono.defer(() -> applyWorkspaceTransfer(command, identity, digest, manager, member, pair)));
                    })));
        }));
    }

    private Mono<CommandReceipt<WorkspaceView>> applyWorkspaceTransfer(WorkspaceCommands.TransferOwner command, CommandIdentity identity, String digest,
                                                                       WorkspaceSnapshot manager, WorkspaceMembership member, PairedActor pair) {
        if (member.state() != MembershipStateEnum.ACTIVE) return Mono.error(missing());
        var current = manager.workspace();
        var owner = manager.member();
        if (owner.version() != command.expectedOwnerMemberVersion() || member.version() != command.expectedTargetMemberVersion()
                || current.version() != command.expectedWorkspaceVersion()) return Mono.error(conflict());
        if (member.role() != WorkspaceRoleEnum.ADMIN && member.role() != WorkspaceRoleEnum.MEMBER) return Mono.error(denied());
        requireActive(pair);
        var meta = command.meta();
        long version = Math.incrementExact(current.version());
        var result = new WorkspaceView(current.scope(), current.name(), current.description(), current.state(), WorkspaceRoleEnum.ADMIN, version);
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return access.lockTenantMember(current.scope().tenantId(), member.subjectId())
                .filter(parent -> parent.state() == MembershipStateEnum.ACTIVE).switchIfEmpty(Mono.error(R2dbcMembershipManagementService::denied))
                .then(replace(owner, WorkspaceRoleEnum.ADMIN, MembershipStateEnum.ACTIVE, meta))
                .then(replace(member, WorkspaceRoleEnum.OWNER, MembershipStateEnum.ACTIVE, meta))
                .then(writes.bump(current, meta)).then(finish(identity, digest, meta, operation, accepted, member.id(), WORKSPACE_VIEW, result, version));
    }

    private Mono<Void> requireWorkspaceTransfer(WorkspaceSnapshot manager) {
        Mono<Void> protectDefault = defaultWorkspace(manager).flatMap(isDefault -> isDefault
                ? Mono.error(new PlatformException(PlatformErrorCodeEnum.POLICY_DENIED, "membership")) : Mono.empty());
        return protectDefault.then(Mono.defer(() -> requireAllowed(DefaultRolePermissions.workspace(WORKSPACE_OWNER_TRANSFER, manager))));
    }

    private static Mono<Void> requireAllowed(AccessReasonEnum permission) {
        return switch (permission) {
            case ALLOWED -> Mono.empty();
            case LIFECYCLE_DENIED -> Mono.error(new PlatformException(PlatformErrorCodeEnum.SPACE_READ_ONLY, "membership"));
            default -> Mono.error(denied());
        };
    }

    private Mono<Boolean> defaultWorkspace(WorkspaceSnapshot snapshot) {
        var tenant = snapshot.tenant().tenant();
        if (tenant.type() != TenantTypeEnum.PERSONAL) return Mono.just(false);
        // 初始化后不会改变默认空间，读取时无需反向锁定持有者的偏好行。
        return database.sql("""
                        SELECT default_tenant_id, default_workspace_id FROM arte_platform_workspace_preference WHERE subject_id = :subject
                        """).bind("subject", tenant.personalSubjectId())
                .map((row, metadata) -> new Scope(row.get("default_tenant_id", String.class), row.get("default_workspace_id", String.class))).one()
                .filter(scope -> tenant.id().equals(scope.tenantId())).switchIfEmpty(Mono.error(R2dbcMembershipManagementService::unavailable))
                .map(snapshot.workspace().scope()::equals);
    }

    private Mono<CommandReceipt<TenantMemberView>> applyTenantRole(CommandIdentity identity, String digest, TenantCommands.ChangeTenantMemberRole command,
                                                                  Tenant tenant, TenantMembership member) {
        var meta = command.meta();
        long version = Math.incrementExact(member.version());
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var value = new TenantMemberView(member.id(), member.subjectId(), command.role(), member.state(), version);
        return replace(member, command.role(), MembershipStateEnum.ACTIVE, meta).then(writes.bump(tenant, meta)).then(finish(identity, digest, meta, operation, accepted, member.id(),
                DefaultMembershipGovernanceService.TENANT_MEMBER, value, version));
    }

    private Mono<CommandReceipt<MemberView>> applyWorkspaceRole(CommandIdentity identity, String digest, WorkspaceCommands.ChangeMemberRole command,
                                                                Workspace workspace, WorkspaceMembership member) {
        var meta = command.meta();
        long version = Math.incrementExact(member.version());
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var value = new MemberView(member.id(), member.subjectId(), command.role(), member.state(), version);
        return replace(member, command.role(), MembershipStateEnum.ACTIVE, meta).then(writes.bump(workspace, meta)).then(finish(identity, digest, meta, operation, accepted, member.id(),
                DefaultMembershipGovernanceService.SPACE_MEMBER, value, version));
    }

    private Mono<Void> replace(TenantMembership member, TenantRoleEnum role, MembershipStateEnum state, CommandMeta meta) {
        return writeOne(database.sql("""
                UPDATE arte_platform_tenant_member SET role = :role, state = :state, version = :version
                WHERE tenant_id = :tenant AND subject_id = :subject AND id = :id AND version = :expected AND state = 0
                """).bind("role", role.getValue()).bind("state", state.getValue()).bind("version", Math.incrementExact(member.version()))
                .bind("tenant", member.tenantId()).bind("subject", member.subjectId()).bind("id", member.id()).bind("expected", member.version()), meta);
    }

    private Mono<Void> replace(WorkspaceMembership member, WorkspaceRoleEnum role, MembershipStateEnum state, CommandMeta meta) {
        var scope = member.scope();
        return writeOne(database.sql("""
                UPDATE arte_platform_workspace_member SET role = :role, state = :state, version = :version
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject AND id = :id AND version = :expected AND state = 0
                """).bind("role", role.getValue()).bind("state", state.getValue()).bind("version", Math.incrementExact(member.version()))
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("subject", member.subjectId())
                .bind("id", member.id()).bind("expected", member.version()), meta);
    }

    private Mono<TenantSnapshot> tenantManager(Principal principal, String tenant) {
        return tenantSnapshot(principal, tenant)
                .flatMap(snapshot -> snapshot.tenant().type() == TenantTypeEnum.ORGANIZATION
                        && DefaultRolePermissions.tenant(TENANT_MEMBER_MANAGE, snapshot) == AccessReasonEnum.ALLOWED
                        ? Mono.just(snapshot) : Mono.error(denied()));
    }

    private Mono<TenantSnapshot> tenantSnapshot(Principal principal, String tenant) {
        return access.lockTenant(tenant).flatMap(current -> access.lockTenantMember(tenant, principal.subjectId()).singleOptional()
                .flatMap(member -> access.tenantSnapshot(principal, tenant, current, member)));
    }

    private Mono<WorkspaceSnapshot> workspaceManager(Principal principal, Scope scope) {
        return access.currentSnapshot(principal, scope).flatMap(snapshot ->
                DefaultRolePermissions.workspace(WORKSPACE_MEMBER_MANAGE, snapshot) == AccessReasonEnum.ALLOWED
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
        checkReceipt(stored, digest, schema, meta);
        var receipt = stored.receipt();
        if (receipt.value() == null) return Mono.error(unavailable());
        if (!member.equals(receipt.value()) || version != receipt.resultVersion()) return Mono.error(denied());
        return replay(stored, member);
    }

    private static Mono<CommandReceipt<Void>> replayRemoval(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        checkReceipt(stored, digest, VOID, meta);
        return stored.receipt().value() == null ? replay(stored, null) : Mono.error(unavailable());
    }

    private static <T> T receiptValue(StoredCommandReceipt stored, String digest, String schema, Class<T> type, CommandMeta meta) {
        checkReceipt(stored, digest, schema, meta);
        if (!type.isInstance(stored.receipt().value())) throw unavailable();
        return type.cast(stored.receipt().value());
    }

    private static void checkReceipt(StoredCommandReceipt stored, String digest, String schema, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) throw new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId());
        var receipt = stored.receipt();
        if (!schema.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED) {
            throw new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId());
        }
    }

    private static <T> Mono<CommandReceipt<T>> replay(StoredCommandReceipt stored, T value) {
        var receipt = stored.receipt();
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                value, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private static void requireActive(PairedActor pair) {
        if (pair.related().filter(principal -> principal.status() == PrincipalStatusEnum.ACTIVE).isEmpty()) throw missing();
    }

    private static String roleDigest(String id, long version, long parent, Enum<?> role) {
        return DefaultCommandExecutor.digest(List.of(id, Long.toString(version), Long.toString(parent), role.name()));
    }

    private static String transferDigest(String id, long owner, long target, long parent) {
        return DefaultCommandExecutor.digest(List.of(id, Long.toString(owner), Long.toString(target), Long.toString(parent)));
    }

    private static boolean protectedTarget(TenantMembership actor, TenantMembership target) {
        return actor.id().equals(target.id()) || target.role() == TenantRoleEnum.OWNER
                || target.role() == TenantRoleEnum.ADMIN && actor.role() != TenantRoleEnum.OWNER;
    }

    private static boolean protectedTarget(WorkspaceMembership actor, WorkspaceMembership target) {
        return actor.id().equals(target.id()) || target.role() == WorkspaceRoleEnum.OWNER
                || target.role() == WorkspaceRoleEnum.ADMIN && actor.role() != WorkspaceRoleEnum.OWNER;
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

    private static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "membership");
    }
}
