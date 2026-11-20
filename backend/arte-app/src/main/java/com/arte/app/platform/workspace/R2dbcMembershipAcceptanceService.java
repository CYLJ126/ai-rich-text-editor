package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.identity.R2dbcRbacIdentityService.PairedActor;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceWriteService.InvitationRow;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.DefaultCommandReceiptQueryService;
import com.arte.core.application.workspace.DefaultMembershipGovernanceService;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.enums.workspace.InvitationStateEnum;
import com.arte.core.enums.workspace.JoinOutcomeEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.workspace.Tenant;
import com.arte.core.pojo.workspace.TenantCommands.AcceptTenantInvitation;
import com.arte.core.pojo.workspace.TenantMembership;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.AcceptInvitation;
import com.arte.core.pojo.workspace.WorkspaceMembership;
import com.arte.core.pojo.workspace.WorkspaceViews.JoinResult;
import com.arte.core.pojo.workspace.WorkspaceViews.MemberView;
import com.arte.core.pojo.workspace.WorkspaceViews.TenantJoinResult;
import com.arte.core.pojo.workspace.WorkspaceViews.TenantMemberView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import com.arte.core.utils.platform.PlatformChecks;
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
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_INVITE;

/**
 * 在 R2DBC 事务中接受租户或工作区邀请，复核邀请者资格并原子保存成员和回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 17:13 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcMembershipAcceptanceService {
    private static final String TENANT_ACCEPT = "tenant:invitation:accept";
    private static final String WORKSPACE_ACCEPT = "workspace:invitation:accept";
    private static final String TENANT_JOIN = DefaultMembershipGovernanceService.TENANT_JOIN;
    private static final String WORKSPACE_JOIN = DefaultMembershipGovernanceService.SPACE_JOIN;

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceWriteService writes;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcWorkspaceMutationEffects effects;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    public R2dbcMembershipAcceptanceService(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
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

    public Mono<CommandReceipt<?>> receipt(Authentication auth, String operationId) {
        PlatformChecks.id(operationId, "operationId");
        var actor = identities.requireCurrentActor(auth);
        return transactions.required(() -> actor.flatMap(current -> receipts.findByOperationId(operationId, List.of(TENANT_ACCEPT, WORKSPACE_ACCEPT))
                .flatMap(located -> {
                    var principal = current.actor().principal();
                    var identity = located.identity();
                    if (!identity.actorSubjectId().equals(principal.subjectId())) return Mono.error(missing());
                    var range = identity.scope();
                    var receipt = located.receipt();
                    boolean tenantOnly = TENANT_ACCEPT.equals(identity.commandType());
                    if (range.tenantId() == null || tenantOnly != (range.workspaceId() == null)
                            || !(tenantOnly ? TENANT_JOIN : WORKSPACE_JOIN).equals(located.resultSchema())
                            || receipt.status() != CommandStatusEnum.APPLIED) {
                        return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "command-receipt"));
                    }
                    if (tenantOnly && receipt.value() instanceof TenantJoinResult result) {
                        String tenantId = range.tenantId();
                        return access.lockTenant(tenantId).flatMap(tenant -> access.lockTenantMember(tenantId, principal.subjectId())
                                .singleOptional().flatMap(member -> receipts.lockUnchanged(located)
                                        .then(access.tenantSnapshot(principal, tenantId, tenant, member))))
                                .map(snapshot -> verifyReceipt(located, tenantId.equals(result.tenantId())
                                        && tenantView(snapshot.member()).equals(result.member()), snapshot.member().version()));
                    }
                    if (receipt.value() instanceof JoinResult result) {
                        var scope = new Scope(range.tenantId(), range.workspaceId());
                        return access.lock(principal, scope).flatMap(locked -> receipts.lockUnchanged(located)
                                        .then(access.snapshot(principal, scope, locked)))
                                .map(snapshot -> verifyReceipt(located, scope.equals(result.scope())
                                        && workspaceView(snapshot.member()).equals(result.member()), snapshot.member().version()));
                    }
                    return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "command-receipt"));
                })));
    }

    private static CommandReceipt<?> verifyReceipt(StoredCommandReceipt stored, boolean matches, long version) {
        var receipt = stored.receipt();
        if (!matches || receipt.resultVersion() != version) throw denied();
        return DefaultCommandReceiptQueryService.replay(receipt);
    }

    public Mono<CommandReceipt<TenantJoinResult>> acceptTenant(Authentication authentication, AcceptTenantInvitation command) {
        var actor = identities.requireCurrentActor(authentication, subject -> writes.invitation(command.invitationId(), subject, true, false)
                .map(InvitationRow::issuer));
        return transactions.required(() -> actor.flatMap(pair -> {
            var principal = pair.current().actor().principal();
            return locate(command.invitationId(), principal, pair, true).flatMap(located -> {
                String tenantId = located.scope().tenantId();
                var identity = new CommandIdentity(principal.subjectId(), located.scope(), TENANT_ACCEPT, command.meta().operationKey());
                String digest = digest(located, command.expectedInvitationVersion());
                return access.lockTenant(tenantId).flatMap(tenant -> access.lockTenantMember(tenantId, principal.subjectId())
                        .singleOptional().flatMap(member -> receipts.findCurrent(identity).singleOptional().flatMap(saved -> {
                            if (saved.isPresent()) {
                                var stored = saved.get();
                                var value = replayValue(stored, command.meta(), digest, TENANT_JOIN, TenantJoinResult.class);
                                return access.tenantSnapshot(principal, tenantId, tenant, member).flatMap(current ->
                                        replay(stored, value, tenantId.equals(value.tenantId()) && tenantView(current.member()).equals(value.member()),
                                                current.member().version()));
                            }
                            var meta = command.meta();
                            return pending(located, command.expectedInvitationVersion()).flatMap(row -> {
                                var issuer = activeIssuer(pair);
                                return access.lockTenantMember(tenantId, issuer.subjectId()).singleOptional()
                                        .flatMap(issuerMember -> access.tenantSnapshot(issuer, tenantId, tenant, issuerMember))
                                        .flatMap(authorized -> {
                                            if (tenant.type() != TenantTypeEnum.ORGANIZATION
                                                    || DefaultRolePermissions.tenant(TENANT_MEMBER_MANAGE, authorized) != AccessReasonEnum.ALLOWED) return Mono.error(denied());
                                            var old = member.orElse(null);
                                            boolean already = active(old) && old.role() != TenantRoleEnum.GUEST;
                                            Instant accepted = PlatformTimes.businessNow(clock);
                                            String operation = ids.nextId();
                                            var joined = already ? Mono.just(old) : joinTenant(tenantId, principal.subjectId(), TenantRoleEnum.MEMBER, old, meta);
                                            return joined.flatMap(result -> writes.updateInvitation(row, InvitationStateEnum.ACCEPTED, result.id(), meta)
                                                    .then(already ? Mono.empty() : writes.bump(tenant, meta))
                                                    .then(finish(identity, digest, meta, operation, accepted, row.id(), TENANT_JOIN,
                                                            new TenantJoinResult(outcome(already), tenantId, tenantView(result)), result.version())));
                                        });
                            });
                        })));
            });
        }));
    }

    public Mono<CommandReceipt<JoinResult>> acceptWorkspace(Authentication authentication, AcceptInvitation command) {
        var actor = identities.requireCurrentActor(authentication, subject -> writes.invitation(command.invitationId(), subject, false, false)
                .map(InvitationRow::issuer));
        return transactions.required(() -> actor.flatMap(pair -> {
            var principal = pair.current().actor().principal();
            return locate(command.invitationId(), principal, pair, false).flatMap(located -> {
                var scope = new Scope(located.scope().tenantId(), located.scope().workspaceId());
                var identity = new CommandIdentity(principal.subjectId(), located.scope(), WORKSPACE_ACCEPT, command.meta().operationKey());
                String digest = digest(located, command.expectedInvitationVersion());
                return access.lock(principal, scope).flatMap(locked -> receipts.findCurrent(identity).singleOptional().flatMap(saved -> {
                    if (saved.isPresent()) {
                        var stored = saved.get();
                        var value = replayValue(stored, command.meta(), digest, WORKSPACE_JOIN, JoinResult.class);
                        return access.snapshot(principal, scope, locked).onErrorMap(PlatformException.class, R2dbcMembershipAcceptanceService::lifecycle)
                                .flatMap(current -> replay(stored, value, scope.equals(value.scope()) && workspaceView(current.member()).equals(value.member()),
                                        current.member().version()));
                    }
                    var meta = command.meta();
                    return pending(located, command.expectedInvitationVersion()).flatMap(row ->
                            access.currentSnapshot(activeIssuer(pair), scope).flatMap(issuer -> {
                                var permission = DefaultRolePermissions.workspace(WORKSPACE_INVITE, issuer);
                                if (permission == AccessReasonEnum.LIFECYCLE_DENIED) return Mono.error(readOnly());
                                if (permission != AccessReasonEnum.ALLOWED) return Mono.error(denied());
                                Instant accepted = PlatformTimes.businessNow(clock);
                                String operation = ids.nextId();
                                var oldTenant = locked.tenantMember().orElse(null);
                                var joinParent = active(oldTenant) ? Mono.<Void>empty()
                                        : joinTenant(scope.tenantId(), principal.subjectId(), TenantRoleEnum.GUEST, oldTenant, meta)
                                                .then(writes.bump(locked.tenant(), meta));
                                return joinParent.then(access.lockWorkspaceMember(scope, principal.subjectId()).singleOptional())
                                        .flatMap(member -> {
                                            var old = member.orElse(null);
                                            boolean already = old != null && old.state() == MembershipStateEnum.ACTIVE;
                                            var joined = already ? Mono.just(old) : joinWorkspace(locked.workspace(), principal.subjectId(),
                                                    WorkspaceRoleEnum.fromValue(row.role()), old, meta);
                                            return joined.flatMap(result -> writes.updateInvitation(row, InvitationStateEnum.ACCEPTED, result.id(), meta)
                                                    .then(already ? Mono.empty() : writes.bump(locked.workspace(), meta))
                                                    .then(finish(identity, digest, meta, operation, accepted, row.id(), WORKSPACE_JOIN,
                                                            new JoinResult(outcome(already), scope, workspaceView(result)), result.version())));
                                        });
                            }));
                }));
            });
        }));
    }

    private Mono<InvitationRow> locate(String id, Principal principal, PairedActor pair, boolean tenantOnly) {
        return writes.invitation(id, principal.subjectId(), tenantOnly, false).filter(row -> row.issuer().equals(pair.relatedSubject()))
                .switchIfEmpty(Mono.error(R2dbcMembershipAcceptanceService::missing));
    }

    private Mono<InvitationRow> pending(InvitationRow located, long expected) {
        return writes.lockedInvitation(located.id(), located.scope())
                .filter(row -> located.subject().equals(row.subject()) && located.issuer().equals(row.issuer()))
                .switchIfEmpty(Mono.error(R2dbcMembershipAcceptanceService::missing))
                .flatMap(row -> row.state() == InvitationStateEnum.PENDING.getValue() && row.version() == expected && row.expiresAt().isAfter(clock.instant())
                        ? Mono.just(row) : Mono.error(new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, "membership")));
    }

    private Principal activeIssuer(PairedActor pair) {
        return pair.related().filter(principal -> principal.status() == PrincipalStatusEnum.ACTIVE).orElseThrow(R2dbcMembershipAcceptanceService::missing);
    }

    private Mono<TenantMembership> joinTenant(String tenant, String subject, TenantRoleEnum role, TenantMembership old, CommandMeta meta) {
        var next = new TenantMembership(old == null ? ids.nextId() : old.id(), tenant, subject, role, MembershipStateEnum.ACTIVE,
                old == null ? 0 : active(old) ? old.generation() : Math.incrementExact(old.generation()),
                old == null ? 0 : Math.incrementExact(old.version()));
        if (old == null) {
            var insert = database.sql("""
                    INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                    VALUES (:id, :tenant, :subject, :role, 0, 0, 0)
                    """).bind("id", next.id()).bind("tenant", tenant).bind("subject", subject).bind("role", role.getValue());
            return writeOne(insert, meta).thenReturn(next);
        }
        var update = database.sql("""
                UPDATE arte_platform_tenant_member SET role = :role, state = 0, generation = :generation, version = :version
                WHERE tenant_id = :tenant AND subject_id = :subject AND id = :id AND version = :expected AND generation <= :generation
                """).bind("tenant", tenant).bind("subject", subject).bind("id", next.id()).bind("role", role.getValue())
                .bind("generation", next.generation()).bind("version", next.version()).bind("expected", old.version());
        var cleared = active(old) ? Mono.<Void>empty() : writes.revokeTenantAccess(tenant, subject);
        return cleared.then(writeOne(update, meta)).thenReturn(next);
    }

    private Mono<WorkspaceMembership> joinWorkspace(Workspace workspace, String subject, WorkspaceRoleEnum role, WorkspaceMembership old,
                                                    CommandMeta meta) {
        var scope = workspace.scope();
        var next = new WorkspaceMembership(old == null ? ids.nextId() : old.id(), scope, subject, role, MembershipStateEnum.ACTIVE,
                old == null ? 0 : Math.incrementExact(old.generation()), old == null ? 0 : Math.incrementExact(old.version()));
        if (old == null) {
            var insert = database.sql("""
                    INSERT INTO arte_platform_workspace_member
                        (id, tenant_id, workspace_id, subject_id, subject_digest, workspace_created_at, role, state, generation, version)
                    VALUES (:id, :tenant, :workspace, :subject, :digest, :created, :role, 0, 0, 0)
                    """).bind("id", next.id()).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("subject", subject)
                    .bind("digest", ContentDigests.sha256(subject)).bind("created", PlatformUtcTimes.encode(workspace.createdAt())).bind("role", role.getValue());
            return writeOne(insert, meta).thenReturn(next);
        }
        var update = database.sql("""
                UPDATE arte_platform_workspace_member SET role = :role, state = 0, generation = :generation, version = :version
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject AND id = :id
                  AND version = :expected AND generation <= :generation
                """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("subject", subject).bind("id", next.id())
                .bind("role", role.getValue()).bind("generation", next.generation()).bind("version", next.version()).bind("expected", old.version());
        return writeOne(update, meta).thenReturn(next);
    }

    private <T> Mono<CommandReceipt<T>> finish(CommandIdentity identity, String digest, CommandMeta meta, String operation, Instant accepted,
                                                String invitationId, String schema, T result, long version) {
        return effects.append(identity.actorSubjectId(), identity.scope(), identity.commandType(), operation, version, Map.of("recordId", invitationId))
                .then(Mono.defer(() -> writes.save(identity, digest, meta, operation, accepted, schema, result, version)));
    }

    private static <T> T replayValue(StoredCommandReceipt stored, CommandMeta meta, String digest, String schema, Class<T> type) {
        if (!stored.requestDigest().equals(digest)) throw new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId());
        var receipt = stored.receipt();
        if (!schema.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || !type.isInstance(receipt.value())) {
            throw new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId());
        }
        return type.cast(receipt.value());
    }

    private static <T> Mono<CommandReceipt<T>> replay(StoredCommandReceipt stored, T value, boolean matches, long version) {
        var receipt = stored.receipt();
        if (!matches || receipt.resultVersion() != version) return Mono.error(denied());
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                value, version, receipt.acceptedAt(), receipt.completedAt()));
    }

    private static String digest(InvitationRow row, long expected) {
        return DefaultCommandExecutor.digest(List.of(row.id(), Long.toString(expected)));
    }

    private static JoinOutcomeEnum outcome(boolean already) {
        return already ? JoinOutcomeEnum.ALREADY_MEMBER : JoinOutcomeEnum.JOINED;
    }

    private static boolean active(TenantMembership member) {
        return member != null && member.state() == MembershipStateEnum.ACTIVE;
    }

    private static TenantMemberView tenantView(TenantMembership member) {
        return new TenantMemberView(member.id(), member.subjectId(), member.role(), member.state(), member.version());
    }

    private static MemberView workspaceView(WorkspaceMembership member) {
        return new MemberView(member.id(), member.subjectId(), member.role(), member.state(), member.version());
    }

    private static PlatformException lifecycle(PlatformException failure) {
        return failure.getCode() == PlatformErrorCodeEnum.SPACE_CLOSING ? readOnly() : failure;
    }

    private static PlatformException missing() {
        return new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "membership");
    }

    private static PlatformException denied() {
        return new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "membership");
    }

    private static PlatformException readOnly() {
        return new PlatformException(PlatformErrorCodeEnum.SPACE_READ_ONLY, "membership");
    }
}
