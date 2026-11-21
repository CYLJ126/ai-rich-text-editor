package com.arte.app.platform.workspace;

import com.arte.ainew.common.execution.ExecutionContext;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport;
import com.arte.core.application.workspace.DefaultWorkspacePolicies;
import com.arte.core.application.workspace.DefaultMembershipGovernanceService;
import com.arte.core.application.workspace.DefaultCommandReceiptQueryService;
import com.arte.core.application.workspace.WorkspaceAccessSupport.TenantSnapshot;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.application.workspace.WorkspaceViewMapper;
import com.arte.core.enums.MyEnum;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.enums.workspace.InvitationStateEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.VerifiedScope;
import com.arte.core.pojo.workspace.WorkspaceMembership;
import com.arte.core.pojo.workspace.WorkspacePolicy;
import com.arte.core.pojo.workspace.Tenant;
import com.arte.core.pojo.workspace.TenantMembership;
import com.arte.core.pojo.workspace.TenantCommands.DeclineTenantInvitation;
import com.arte.core.pojo.workspace.TenantCommands.InviteTenantMember;
import com.arte.core.pojo.workspace.TenantCommands.RevokeTenantInvitation;
import com.arte.core.pojo.workspace.WorkspaceCommands.CreateWorkspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.ChangeWorkspaceState;
import com.arte.core.pojo.workspace.WorkspaceCommands.DeclineInvitation;
import com.arte.core.pojo.workspace.WorkspaceCommands.InviteMember;
import com.arte.core.pojo.workspace.WorkspaceCommands.LeaveWorkspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.RenameWorkspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.RevokeInvitation;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceView;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceIdentity;
import com.arte.core.pojo.workspace.WorkspaceViews.InvitationView;
import com.arte.core.pojo.workspace.WorkspaceViews.TenantInvitationView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.workspace.WorkspaceProvisioningParticipant;
import com.arte.core.utils.ContentDigests;
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;

import static com.arte.core.constant.platform.PlatformActions.TENANT_MEMBER_MANAGE;
import static com.arte.core.constant.platform.PlatformActions.TENANT_READ;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_INVITE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_MEMBER_MANAGE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_UPDATE;

/**
 * 工作区写入和成员命令，提交前复核权限并保存审计、Outbox 和幂等回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:51 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcWorkspaceWriteService {
    private static final String CREATE = "workspace:create";
    private static final String RENAME = "workspace:rename";
    private static final String LEAVE = "workspace:member:leave";
    private static final String DECLINE_TENANT = "tenant:invitation:decline";
    private static final String DECLINE_WORKSPACE = "workspace:invitation:decline";
    private static final String REVOKE_TENANT = "tenant:invitation:revoke";
    private static final String REVOKE_WORKSPACE = "workspace:invitation:revoke";
    private static final String ISSUE_TENANT = "tenant:invitation:issue";
    private static final String ISSUE_WORKSPACE = "workspace:invitation:issue";
    private static final List<String> RECEIPT_TYPES = List.of(CREATE, RENAME, LEAVE, DECLINE_TENANT, DECLINE_WORKSPACE,
            REVOKE_TENANT, REVOKE_WORKSPACE, ISSUE_TENANT, ISSUE_WORKSPACE);
    private static final String SCHEMA = "workspace:view:v1";
    private static final String INVITATION_SELECT = """
            SELECT id, tenant_id, workspace_id, target_subject_id, issued_by, role, state, expires_at, version
            FROM arte_platform_membership_invitation WHERE id = :id
            """;

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceMutationEffects effects;
    private final PlatformJson json;
    private final DefaultWorkspacePolicies defaults;
    private final List<WorkspaceProvisioningParticipant> provisioning;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    public R2dbcWorkspaceWriteService(DatabaseClient database, PublicTransactionRunner transactions,
                                     R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                     PublicOutboxStore outbox, PlatformJson json, PlatformIdGenerator ids,
                                     @Qualifier("platformWorkspaceClock") Clock clock, DefaultWorkspacePolicies defaults,
                                     List<WorkspaceProvisioningParticipant> provisioning) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.receipts = receipts;
        this.effects = new R2dbcWorkspaceMutationEffects(database, transactions, outbox, ids, clock);
        this.json = json;
        this.defaults = defaults;
        this.provisioning = List.copyOf(provisioning);
        this.ids = ids;
        this.clock = clock;
    }

    public Mono<WorkspaceView> get(Authentication authentication, Scope scope) {
        return readSnapshot(authentication, scope).map(WorkspaceViewMapper::workspace);
    }

    public Mono<VerifiedScope> verifyScope(Authentication authentication, Scope scope) {
        return readSnapshot(authentication, scope).map(WorkspaceSnapshot::verified);
    }

    public Mono<CommandReceipt<?>> receipt(Authentication authentication, String operationId) {
        PlatformChecks.id(operationId, "operationId");
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> receipts.findByOperationId(operationId, RECEIPT_TYPES).flatMap(located -> {
            var principal = current.actor().principal();
            var identity = located.identity();
            if (!identity.actorSubjectId().equals(principal.subjectId())) return Mono.error(receiptError(PlatformErrorCodeEnum.NOT_FOUND));
            if (CREATE.equals(identity.commandType()) || RENAME.equals(identity.commandType())) {
                var scope = DefaultCommandReceiptQueryService.validateAndTargets(located).iterator().next();
                return currentSnapshot(principal, scope).onErrorMap(PlatformException.class, DefaultCommandReceiptQueryService::workspaceVisibilityError)
                        .then(receipts.lockUnchanged(located))
                        .<CommandReceipt<?>>map(stored -> DefaultCommandReceiptQueryService.replay(stored.receipt()));
            }
            return memberReceipt(principal, located);
        }))).onErrorMap(failure -> !(failure instanceof PlatformException), failure -> {
            var unavailable = receiptError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            unavailable.initCause(failure);
            return unavailable;
        });
    }

    private Mono<CommandReceipt<?>> memberReceipt(Principal principal, StoredCommandReceipt located) {
        var range = located.identity().scope();
        String type = located.identity().commandType();
        boolean tenantOnly = range.workspaceId() == null;
        boolean leave = LEAVE.equals(type);
        String schema = leave ? DefaultMembershipGovernanceService.VOID : tenantOnly
                ? DefaultMembershipGovernanceService.TENANT_INVITATION : DefaultMembershipGovernanceService.SPACE_INVITATION;
        if (range.tenantId() == null || tenantOnly != type.startsWith("tenant:") || !schema.equals(located.resultSchema())
                || located.receipt().status() != CommandStatusEnum.APPLIED) {
            return Mono.error(receiptError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        boolean decline = DECLINE_TENANT.equals(type) || DECLINE_WORKSPACE.equals(type);
        if (tenantOnly) {
            return access.lockTenant(range.tenantId()).flatMap(tenant ->
                    access.lockTenantMember(range.tenantId(), principal.subjectId()).singleOptional().flatMap(member ->
                            receipts.lockUnchanged(located)
                                    .flatMap(stored -> (decline ? Mono.empty() : tenantManagerVersion(principal, tenant, member))
                                            .then(Mono.defer(() -> verifyInvitationReceipt(principal, stored, decline))))));
        }
        var scope = new Scope(range.tenantId(), range.workspaceId());
        return access.lock(principal, scope).flatMap(locked -> receipts.lockUnchanged(located).flatMap(stored -> {
            if (leave) return verifyLeaveReceipt(principal, scope, locked, stored);
            var permitted = decline ? Mono.empty() : workspaceManagerVersion(principal, scope, locked,
                    ISSUE_WORKSPACE.equals(type) ? WORKSPACE_INVITE : WORKSPACE_MEMBER_MANAGE);
            return permitted.then(Mono.defer(() -> verifyInvitationReceipt(principal, stored, decline)));
        }));
    }

    private Mono<CommandReceipt<?>> verifyLeaveReceipt(Principal principal, Scope scope,
                                                       R2dbcWorkspaceAccessStore.LockedWorkspace locked, StoredCommandReceipt stored) {
        var receipt = stored.receipt();
        if (receipt.value() != null) return Mono.error(receiptError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        return access.tenantSnapshot(principal, scope.tenantId(), locked.tenant(), locked.tenantMember()).map(snapshot -> {
            if (DefaultRolePermissions.tenant(TENANT_READ, snapshot) != AccessReasonEnum.ALLOWED) throw membershipDenied();
            var member = locked.member().orElseThrow(() -> receiptError(PlatformErrorCodeEnum.NOT_FOUND));
            if (member.state() != MembershipStateEnum.REVOKED || member.version() != receipt.resultVersion()) throw membershipDenied();
            return DefaultCommandReceiptQueryService.replay(receipt);
        });
    }

    private Mono<CommandReceipt<?>> verifyInvitationReceipt(Principal principal, StoredCommandReceipt stored, boolean decline) {
        var range = stored.identity().scope();
        var receipt = stored.receipt();
        Object saved = receipt.value();
        String id;
        if (range.workspaceId() == null && saved instanceof TenantInvitationView value && range.tenantId().equals(value.tenantId())) {
            id = value.invitationId();
        } else if (saved instanceof InvitationView value && range.equals(new CommandScope(value.scope().tenantId(), value.scope().workspaceId()))) {
            id = value.invitationId();
        } else {
            return Mono.error(receiptError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return lockedInvitation(id, range).switchIfEmpty(Mono.error(R2dbcWorkspaceWriteService::membershipDenied)).map(row -> {
            var state = MyEnum.fromValue(InvitationStateEnum.class, row.state());
            if (state == InvitationStateEnum.PENDING && !row.expiresAt().isAfter(clock.instant())) state = InvitationStateEnum.EXPIRED;
            var current = range.workspaceId() == null ? row.tenantView(state) : row.workspaceView(state);
            if (row.version() != receipt.resultVersion() || !current.equals(saved)
                    || (decline && (state != InvitationStateEnum.DECLINED || !principal.subjectId().equals(row.subject())))) {
                throw membershipDenied();
            }
            return DefaultCommandReceiptQueryService.replay(receipt);
        });
    }

    private static PlatformException receiptError(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "command-receipt");
    }

    private Mono<WorkspaceSnapshot> readSnapshot(Authentication authentication, Scope scope) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> access.currentSnapshot(current.actor().principal(), scope)));
    }

    public Mono<CommandReceipt<WorkspaceView>> create(Authentication authentication, CreateWorkspace command) {
        var actor = identities.requireCurrentActor(authentication);
        String tenantId = command.tenantId();
        var tenantScope = new CommandScope(tenantId, null);
        String digest = DefaultCommandExecutor.digest(List.of(command.name(), command.description()));
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), tenantScope, CREATE, command.meta().operationKey());
            return access.lockTenant(tenantId).flatMap(tenant -> access.lockTenantMember(tenantId, principal.subjectId())
                    .singleOptional().flatMap(member -> receipts.findCurrent(identity)
                            .flatMap(saved -> replay(saved, command.meta(), digest, tenantScope, scope -> currentSnapshot(principal, scope)))
                            .switchIfEmpty(Mono.defer(() -> access.tenantSnapshot(principal, tenantId, tenant, member)
                                    .flatMap(snapshot -> create(command, current.actor(), identity, digest, snapshot))))));
        }));
    }

    private Mono<CommandReceipt<WorkspaceView>> create(CreateWorkspace command, TrustedActor actor, CommandIdentity identity,
                                                       String digest, TenantSnapshot snapshot) {
        if (!DefaultRolePermissions.mayCreateWorkspace(snapshot)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "authorization-check"));
        }
        var tenant = snapshot.tenant();
        String subject = actor.principal().subjectId();
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var scope = new Scope(tenant.id(), ids.nextId());
        Instant createdAt = PlatformTimes.businessNow(clock);
        var workspace = new Workspace(scope, command.name(), command.description(), WorkspaceStateEnum.ACTIVE, subject, 0, 0, createdAt, createdAt);
        var policy = defaults.workspace(scope, snapshot.policy());
        long tenantVersion = Math.incrementExact(tenant.version());
        long tenantEpoch = Math.incrementExact(tenant.authEpoch());
        var tenantUpdate = database.sql("""
                        UPDATE arte_platform_tenant SET version = :version, auth_epoch = :epoch, updated_at = :time
                        WHERE id = :tenant AND version = :expected
                        """).bind("tenant", tenant.id()).bind("version", tenantVersion).bind("epoch", tenantEpoch)
                .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(createdAt, tenant.updatedAt())))
                .bind("expected", tenant.version());
        var meta = command.meta();
        return insertWorkspace(workspace, policy, meta).then(writeOne(tenantUpdate, meta))
                .then(provision(actor, scope, operation))
                .then(effects.append(subject, new CommandScope(scope.tenantId(), scope.workspaceId()), "workspace:created", operation, 0,
                        Map.of("tenantEpoch", Long.toString(tenantEpoch), "workspaceEpoch", "0")))
                .then(currentSnapshot(actor.principal(), scope))
                .flatMap(changed -> save(identity, digest, meta, operation, accepted, SCHEMA, WorkspaceViewMapper.workspace(changed), 0));
    }

    Mono<Void> insertWorkspace(Workspace workspace, WorkspacePolicy policy, CommandMeta meta) {
        var scope = workspace.scope();
        String subject = workspace.createdBy();
        var now = PlatformUtcTimes.encode(workspace.createdAt());

        var workspaceInsert = database.sql("""
                        INSERT INTO arte_platform_workspace
                            (tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, :workspace, :name, :description, :state, :subject, 0, 0, :now, :now)
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("name", workspace.name())
                .bind("description", workspace.description()).bind("state", workspace.state().getValue())
                .bind("subject", subject).bind("now", now);
        var memberInsert = database.sql("""
                        INSERT INTO arte_platform_workspace_member
                            (id, tenant_id, workspace_id, subject_id, subject_digest, workspace_created_at, role, state, generation, version)
                        VALUES (:member, :tenant, :workspace, :subject, :digest, :now, :role, :state, 0, 0)
                        """).bind("member", ids.nextId()).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .bind("subject", subject).bind("digest", ContentDigests.sha256(subject)).bind("now", now)
                .bind("role", WorkspaceRoleEnum.OWNER.getValue()).bind("state", MembershipStateEnum.ACTIVE.getValue());
        var policyInsert = database.sql("""
                        INSERT INTO arte_platform_workspace_policy (tenant_id, workspace_id, rules, policy_schema_version, role_preset_version, version)
                        VALUES (:tenant, :workspace, :rules, :schema, :preset, 0)
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("rules", json.write(policy.rules()))
                .bind("schema", policy.policySchemaVersion()).bind("preset", policy.rolePresetVersion());
        return writeOne(workspaceInsert, meta).then(writeOne(memberInsert, meta)).then(writeOne(policyInsert, meta));
    }

    Mono<Void> provision(TrustedActor actor, Scope scope, String operation) {
        return Flux.fromIterable(provisioning).concatMap(participant -> participant.provisionReactive(actor, scope, operation)).then();
    }

    public Mono<CommandReceipt<Void>> leave(Authentication authentication, LeaveWorkspace command) {
        var actor = identities.requireCurrentActor(authentication);
        var scope = command.scope();
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        var meta = command.meta();
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(command.expectedMemberVersion()),
                Long.toString(command.expectedWorkspaceVersion())));
        return transactions.required(() -> actor.flatMap(current -> {
            Principal principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, LEAVE, meta.operationKey());
            return access.lock(principal, scope).flatMap(locked -> receipts.findCurrent(identity)
                    .flatMap(saved -> replayLeave(saved, command, digest, principal, locked))
                    .switchIfEmpty(Mono.defer(() -> membershipSnapshot(principal, scope, locked)
                            .flatMap(snapshot -> leave(command, identity, digest, snapshot)))));
        }));
    }

    public Mono<CommandReceipt<TenantInvitationView>> declineTenantInvitation(Authentication authentication, DeclineTenantInvitation command) {
        return decline(authentication, command.meta(), command.invitationId(), command.expectedInvitationVersion(),
                DECLINE_TENANT, DefaultMembershipGovernanceService.TENANT_INVITATION, InvitationRow::tenantView);
    }

    public Mono<CommandReceipt<InvitationView>> declineInvitation(Authentication authentication, DeclineInvitation command) {
        return decline(authentication, command.meta(), command.invitationId(), command.expectedInvitationVersion(),
                DECLINE_WORKSPACE, DefaultMembershipGovernanceService.SPACE_INVITATION, InvitationRow::workspaceView);
    }

    private <T> Mono<CommandReceipt<T>> decline(Authentication authentication, CommandMeta meta, String id, long expected,
                                                String type, String schema, BiFunction<InvitationRow, InvitationStateEnum, T> view) {
        var actor = identities.requireCurrentActor(authentication);
        String digest = DefaultCommandExecutor.digest(List.of(id, Long.toString(expected)));
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            boolean tenantOnly = type.equals(DECLINE_TENANT);
            return invitation(id, principal.subjectId(), tenantOnly, false).flatMap(located -> {
                var scope = located.scope();
                Mono<Void> gate = tenantOnly ? access.lockTenant(scope.tenantId())
                        .then(access.lockTenantMember(scope.tenantId(), principal.subjectId())).then()
                        : access.lock(principal, new Scope(scope.tenantId(), scope.workspaceId())).then();
                var identity = new CommandIdentity(principal.subjectId(), scope, type, meta.operationKey());
                return gate.then(receipts.findCurrent(identity).singleOptional())
                        .flatMap(saved -> {
                            var row = invitation(id, principal.subjectId(), tenantOnly, true).filter(currentRow -> scope.equals(currentRow.scope()))
                                    .switchIfEmpty(Mono.error(R2dbcWorkspaceWriteService::missingInvitation));
                            return saved.isPresent() ? replayInvitation(saved.get(), digest, schema, row, InvitationStateEnum.DECLINED, view, meta)
                                    : row.flatMap(value -> applyInvitation(identity, meta, digest, schema, value, expected, InvitationStateEnum.DECLINED, view));
                        });
            });
        }));
    }

    public Mono<CommandReceipt<TenantInvitationView>> revokeTenantInvitation(Authentication authentication, RevokeTenantInvitation command) {
        var actor = identities.requireCurrentActor(authentication);
        String tenantId = command.tenantId();
        var scope = new CommandScope(tenantId, null);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, REVOKE_TENANT, command.meta().operationKey());
            return access.lockTenant(tenantId).flatMap(tenant -> access.lockTenantMember(tenantId, principal.subjectId()).singleOptional()
                    .flatMap(member -> {
                        var version = tenantManagerVersion(principal, tenant, member);
                        return revoke(identity, command.meta(), command.invitationId(), command.expectedInvitationVersion(),
                                command.expectedTenantVersion(), version, DefaultMembershipGovernanceService.TENANT_INVITATION, InvitationRow::tenantView);
                    }));
        }));
    }

    public Mono<CommandReceipt<InvitationView>> revokeInvitation(Authentication authentication, RevokeInvitation command) {
        var actor = identities.requireCurrentActor(authentication);
        var scope = command.scope();
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, REVOKE_WORKSPACE, command.meta().operationKey());
            return access.lock(principal, scope).flatMap(locked -> {
                var version = workspaceManagerVersion(principal, scope, locked, WORKSPACE_MEMBER_MANAGE);
                return revoke(identity, command.meta(), command.invitationId(), command.expectedInvitationVersion(),
                        command.expectedWorkspaceVersion(), version, DefaultMembershipGovernanceService.SPACE_INVITATION, InvitationRow::workspaceView);
            });
        }));
    }

    private <T> Mono<CommandReceipt<T>> revoke(CommandIdentity identity, CommandMeta meta, String id, long expected,
                                               long expectedParent, Mono<Long> parentVersion, String schema,
                                               BiFunction<InvitationRow, InvitationStateEnum, T> view) {
        String digest = DefaultCommandExecutor.digest(List.of(id, Long.toString(expected), Long.toString(expectedParent)));
        var row = lockedInvitation(id, identity.scope());
        return receipts.findCurrent(identity).singleOptional().flatMap(saved -> {
            if (saved.isPresent()) {
                return replayInvitation(saved.get(), digest, schema, parentVersion.then(row).switchIfEmpty(Mono.error(R2dbcWorkspaceWriteService::membershipDenied)),
                        InvitationStateEnum.REVOKED, view, meta);
            }
            return parentVersion.flatMap(version -> version != expectedParent
                    ? Mono.error(invitationConflict())
                    : row.switchIfEmpty(Mono.error(R2dbcWorkspaceWriteService::missingInvitation))
                    .flatMap(value -> applyInvitation(identity, meta, digest, schema, value, expected, InvitationStateEnum.REVOKED, view)));
        });
    }

    public Mono<CommandReceipt<TenantInvitationView>> inviteTenantMember(Authentication authentication, InviteTenantMember command) {
        String target = command.targetSubjectId();
        var actor = identities.requireCurrentActor(authentication, target);
        String tenantId = command.tenantId();
        var draft = new InvitationDraft(command.meta(), new CommandScope(tenantId, null), command.expectedTenantVersion(),
                target, WorkspaceRoleEnum.MEMBER, command.expiresAt());
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.current().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), draft.scope(), ISSUE_TENANT, draft.meta().operationKey());
            return access.lockTenant(tenantId).flatMap(tenant -> access.lockTenantMember(tenantId, principal.subjectId()).singleOptional()
                    .flatMap(actorMember -> issue(identity, draft, tenantManagerVersion(principal, tenant, actorMember), current.related(),
                            access.lockTenantMember(tenantId, target)
                                    .filter(member -> member.state() == MembershipStateEnum.ACTIVE && member.role() != TenantRoleEnum.GUEST).hasElement(),
                            DefaultMembershipGovernanceService.TENANT_INVITATION, InvitationRow::tenantView)));
        }));
    }

    public Mono<CommandReceipt<InvitationView>> inviteMember(Authentication authentication, InviteMember command) {
        String target = command.targetSubjectId();
        var actor = identities.requireCurrentActor(authentication, target);
        var scope = command.scope();
        var draft = new InvitationDraft(command.meta(), new CommandScope(scope.tenantId(), scope.workspaceId()), command.expectedWorkspaceVersion(),
                target, command.role(), command.expiresAt());
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.current().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), draft.scope(), ISSUE_WORKSPACE, draft.meta().operationKey());
            return access.lock(principal, scope).flatMap(locked -> issue(identity, draft, workspaceManagerVersion(principal, scope, locked, WORKSPACE_INVITE),
                    current.related(), access.lockWorkspaceMember(scope, target).filter(member -> member.state() == MembershipStateEnum.ACTIVE).hasElement(),
                    DefaultMembershipGovernanceService.SPACE_INVITATION, InvitationRow::workspaceView));
        }));
    }

    private Mono<Long> tenantManagerVersion(Principal principal, Tenant tenant, Optional<TenantMembership> member) {
        return access.tenantSnapshot(principal, tenant.id(), tenant, member).flatMap(snapshot ->
                tenant.type() == TenantTypeEnum.ORGANIZATION && DefaultRolePermissions.tenant(TENANT_MEMBER_MANAGE, snapshot) == AccessReasonEnum.ALLOWED
                        ? Mono.just(tenant.version()) : Mono.error(membershipDenied()));
    }

    private Mono<Long> workspaceManagerVersion(Principal principal, Scope scope, R2dbcWorkspaceAccessStore.LockedWorkspace locked, Action action) {
        return membershipSnapshot(principal, scope, locked).flatMap(snapshot -> switch (DefaultRolePermissions.workspace(action, snapshot)) {
            case ALLOWED -> Mono.just(snapshot.workspace().version());
            case LIFECYCLE_DENIED -> Mono.error(new PlatformException(PlatformErrorCodeEnum.SPACE_READ_ONLY, "membership"));
            default -> Mono.error(membershipDenied());
        });
    }

    private <T> Mono<CommandReceipt<T>> issue(CommandIdentity identity, InvitationDraft draft, Mono<Long> parentVersion,
                                              Optional<Principal> related, Mono<Boolean> alreadyMember, String schema,
                                              BiFunction<InvitationRow, InvitationStateEnum, T> view) {
        String digest = draft.digest();
        return receipts.findCurrent(identity).singleOptional().flatMap(saved -> {
            if (saved.isPresent()) {
                var stored = saved.get();
                var locked = parentVersion.then(Mono.defer(() -> {
                    Object previous = stored.receipt().value();
                    String id = switch (previous) {
                        case TenantInvitationView value -> value.invitationId();
                        case InvitationView value -> value.invitationId();
                        case null, default -> throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, draft.meta());
                    };
                    return lockedInvitation(id, draft.scope()).filter(row -> row.expiresAt().isAfter(clock.instant()));
                })).switchIfEmpty(Mono.error(R2dbcWorkspaceWriteService::membershipDenied));
                return replayInvitation(stored, digest, schema, locked, InvitationStateEnum.PENDING, view, draft.meta());
            }
            return parentVersion.flatMap(version -> {
                if (version != draft.parentVersion()) return Mono.error(invitationConflict());
                if (related.filter(principal -> principal.status() == PrincipalStatusEnum.ACTIVE).isEmpty()) return Mono.error(missingInvitation());
                if (identity.actorSubjectId().equals(draft.target())) return Mono.error(membershipDenied());
                return alreadyMember.flatMap(member -> member ? Mono.error(new PlatformException(PlatformErrorCodeEnum.ALREADY_MEMBER, "membership"))
                        : pendingInvitation(draft.scope(), draft.target()).flatMap(pending -> pending
                        ? Mono.error(new PlatformException(PlatformErrorCodeEnum.INVITATION_PENDING, "membership"))
                        : insertInvitation(identity, draft, digest, schema, view)));
            });
        });
    }

    private Mono<Boolean> pendingInvitation(CommandScope scope, String target) {
        var query = database.sql("""
                        SELECT id FROM arte_platform_membership_invitation
                        WHERE tenant_id = :tenant AND workspace_id <=> :workspace AND target_subject_id = :subject
                          AND state = :pending AND expires_at > :now ORDER BY id LIMIT 1 FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("subject", target).bind("pending", InvitationStateEnum.PENDING.getValue())
                .bind("now", PlatformUtcTimes.encode(clock.instant()));
        return bindInvitationWorkspace(query, scope).mapValue(String.class).one().hasElement();
    }

    private <T> Mono<CommandReceipt<T>> insertInvitation(CommandIdentity identity, InvitationDraft draft, String digest, String schema,
                                                         BiFunction<InvitationRow, InvitationStateEnum, T> view) {
        Instant now = PlatformTimes.businessNow(clock);
        Instant expires = draft.expires() == null ? now.plus(7, ChronoUnit.DAYS) : draft.expires().truncatedTo(ChronoUnit.MICROS);
        if (!expires.isAfter(now) || expires.isAfter(now.plus(30, ChronoUnit.DAYS))) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, "invitation-expiry"));
        }
        String operation = ids.nextId();
        var row = new InvitationRow(ids.nextId(), draft.scope(), draft.target(), identity.actorSubjectId(),
                draft.role().getValue(), InvitationStateEnum.PENDING.getValue(), expires, 0);
        var insert = database.sql("""
                        INSERT INTO arte_platform_membership_invitation
                            (id, tenant_id, workspace_id, target_subject_id, issued_by, role, state, expires_at, accepted_member_id, version)
                        VALUES (:id, :tenant, :workspace, :target, :issuer, :role, :state, :expires, NULL, 0)
                        """).bind("id", row.id()).bind("tenant", row.scope().tenantId()).bind("target", row.subject())
                .bind("issuer", identity.actorSubjectId()).bind("role", row.role()).bind("state", row.state()).bind("expires", PlatformUtcTimes.encode(expires));
        return writeOne(bindInvitationWorkspace(insert, row.scope()), draft.meta())
                .then(effects.append(identity.actorSubjectId(), row.scope(), identity.commandType(), operation, 0, Map.of("recordId", row.id())))
                .then(Mono.defer(() -> save(identity, digest, draft.meta(), operation, now, schema, view.apply(row, InvitationStateEnum.PENDING), 0)));
    }

    Mono<InvitationRow> lockedInvitation(String id, CommandScope scope) {
        var query = database.sql(INVITATION_SELECT + " AND tenant_id = :tenant AND workspace_id <=> :workspace FOR UPDATE")
                .bind("id", id).bind("tenant", scope.tenantId());
        return readInvitation(bindInvitationWorkspace(query, scope));
    }

    private static DatabaseClient.GenericExecuteSpec bindInvitationWorkspace(DatabaseClient.GenericExecuteSpec query, CommandScope scope) {
        return scope.workspaceId() == null ? query.bindNull("workspace", String.class) : query.bind("workspace", scope.workspaceId());
    }

    private <T> Mono<CommandReceipt<T>> replayInvitation(StoredCommandReceipt stored, String digest, String schema,
                                                         Mono<InvitationRow> locked, InvitationStateEnum state,
                                                         BiFunction<InvitationRow, InvitationStateEnum, T> view, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(error(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta));
        var receipt = stored.receipt();
        if (!schema.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || receipt.value() == null) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta));
        }
        return locked.flatMap(row -> {
            T current = view.apply(row, state);
            if (row.state() != state.getValue() || row.version() != receipt.resultVersion() || !current.equals(receipt.value())) {
                return Mono.error(membershipDenied());
            }
            return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                    current, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
        });
    }

    private <T> Mono<CommandReceipt<T>> applyInvitation(CommandIdentity identity, CommandMeta meta, String digest, String schema,
                                                        InvitationRow row, long expected, InvitationStateEnum state,
                                                        BiFunction<InvitationRow, InvitationStateEnum, T> view) {
        if (row.state() != InvitationStateEnum.PENDING.getValue() || row.version() != expected || !row.expiresAt().isAfter(clock.instant())) {
            return Mono.error(invitationConflict());
        }
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        long version = Math.incrementExact(row.version());
        var changed = new InvitationRow(row.id(), row.scope(), row.subject(), row.issuer(), row.role(), state.getValue(), row.expiresAt(), version);
        return updateInvitation(row, state, null, meta)
                .then(effects.append(identity.actorSubjectId(), row.scope(), identity.commandType(), operation, version, Map.of("recordId", row.id())))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, schema, view.apply(changed, state), version)));
    }

    Mono<Void> updateInvitation(InvitationRow row, InvitationStateEnum state, String acceptedMember, CommandMeta meta) {
        var update = database.sql("""
                        UPDATE arte_platform_membership_invitation SET state = :state, accepted_member_id = :member, version = :version
                        WHERE id = :id AND target_subject_id = :subject AND state = :pending AND version = :expected
                        """).bind("id", row.id()).bind("subject", row.subject()).bind("state", state.getValue())
                .bind("pending", row.state()).bind("version", Math.incrementExact(row.version())).bind("expected", row.version());
        return writeOne(acceptedMember == null ? update.bindNull("member", String.class) : update.bind("member", acceptedMember), meta);
    }

    Mono<InvitationRow> invitation(String id, String subject, boolean tenantOnly, boolean lock) {
        return readInvitation(database.sql(INVITATION_SELECT + " AND target_subject_id = :subject"
                        + (tenantOnly ? " AND workspace_id IS NULL" : " AND workspace_id IS NOT NULL") + (lock ? " FOR UPDATE" : ""))
                .bind("id", id).bind("subject", subject))
                .switchIfEmpty(Mono.error(R2dbcWorkspaceWriteService::missingInvitation));
    }

    private Mono<InvitationRow> readInvitation(DatabaseClient.GenericExecuteSpec query) {
        return query.map((row, metadata) -> new InvitationRow(row.get("id", String.class),
                new CommandScope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                row.get("target_subject_id", String.class), row.get("issued_by", String.class), row.get("role", Integer.class), row.get("state", Integer.class),
                PlatformUtcTimes.decode(row.get("expires_at", LocalDateTime.class)), row.get("version", Long.class))).one();
    }

    Mono<Void> revokeTenantAccess(String tenant, String subject) {
        var owned = database.sql("""
                SELECT workspace_id FROM arte_platform_workspace_member
                WHERE tenant_id = :tenant AND subject_id = :subject AND state = 0 AND role = 0
                ORDER BY workspace_id LIMIT 1 FOR UPDATE
                """).bind("tenant", tenant).bind("subject", subject).mapValue(String.class).one();
        return owned.hasElement().flatMap(exists -> exists ? Mono.error(membershipDenied()) : database.sql("""
                UPDATE arte_platform_workspace_member SET state = 1, version = version + 1
                WHERE tenant_id = :tenant AND subject_id = :subject AND state = 0 AND role <> 0
                """).bind("tenant", tenant).bind("subject", subject).then());
    }

    Mono<Void> revokeInvitations(CommandScope scope, String subject) {
        var update = database.sql("""
                        UPDATE arte_platform_membership_invitation SET state = :revoked, version = version + 1
                        WHERE tenant_id = :tenant AND target_subject_id = :subject AND state = :pending
                        """ + (scope.workspaceId() == null ? "" : " AND workspace_id = :workspace"))
                .bind("revoked", InvitationStateEnum.REVOKED.getValue()).bind("pending", InvitationStateEnum.PENDING.getValue())
                .bind("tenant", scope.tenantId()).bind("subject", subject);
        return (scope.workspaceId() == null ? update : update.bind("workspace", scope.workspaceId())).then();
    }

    Mono<Void> bump(Tenant tenant, CommandMeta meta) {
        return writeOne(database.sql("""
                UPDATE arte_platform_tenant SET version = :version, auth_epoch = :epoch, updated_at = :time
                WHERE id = :tenant AND version = :expected
                """).bind("tenant", tenant.id()).bind("version", Math.incrementExact(tenant.version())).bind("epoch", Math.incrementExact(tenant.authEpoch()))
                .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, tenant.updatedAt()))).bind("expected", tenant.version()), meta);
    }

    Mono<Void> bump(Workspace workspace, CommandMeta meta) {
        var scope = workspace.scope();
        return writeOne(database.sql("""
                UPDATE arte_platform_workspace SET version = :version, auth_epoch = :epoch, updated_at = :time
                WHERE tenant_id = :tenant AND id = :workspace AND version = :expected
                """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("version", Math.incrementExact(workspace.version()))
                .bind("epoch", Math.incrementExact(workspace.authEpoch())).bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, workspace.updatedAt())))
                .bind("expected", workspace.version()), meta);
    }

    private static PlatformException missingInvitation() {
        return new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "membership");
    }

    private static PlatformException membershipDenied() {
        return new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "membership");
    }

    private static PlatformException invitationConflict() {
        return new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, "membership");
    }

    /**
     * 成员邀请的范围、当前状态和版本。
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 16:37 ✾
     */
    record InvitationRow(String id, CommandScope scope, String subject, String issuer, int role, int state, Instant expiresAt, long version) {
        private TenantInvitationView tenantView(InvitationStateEnum viewState) {
            return new TenantInvitationView(id, scope.tenantId(), subject, viewState, expiresAt, version);
        }

        private InvitationView workspaceView(InvitationStateEnum viewState) {
            return new InvitationView(id, new Scope(scope.tenantId(), scope.workspaceId()), subject, WorkspaceRoleEnum.fromValue(role), viewState, expiresAt, version);
        }
    }

    /**
     * 发出邀请时需要复核的父级版本、目标和有效期。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:01 ✾
     */
    private record InvitationDraft(CommandMeta meta, CommandScope scope, long parentVersion, String target, WorkspaceRoleEnum role, Instant expires) {
        private String digest() {
            String version = Long.toString(parentVersion);
            String expiry = Objects.toString(expires, "");
            return DefaultCommandExecutor.digest(scope.workspaceId() == null
                    ? List.of(version, target, expiry) : List.of(version, target, role.name(), expiry));
        }
    }

    private Mono<CommandReceipt<Void>> replayLeave(StoredCommandReceipt saved, LeaveWorkspace command, String digest,
                                                  Principal principal, R2dbcWorkspaceAccessStore.LockedWorkspace locked) {
        if (!saved.requestDigest().equals(digest)) {
            return Mono.error(error(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, command.meta()));
        }
        var receipt = saved.receipt();
        long version = Math.incrementExact(command.expectedMemberVersion());
        if (!DefaultMembershipGovernanceService.VOID.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || receipt.value() != null || receipt.resultVersion() != version) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, command.meta()));
        }
        return access.tenantSnapshot(principal, command.scope().tenantId(), locked.tenant(), locked.tenantMember())
                .then(Mono.defer(() -> {
                    var member = locked.member().orElseThrow(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "membership"));
                    if (member.state() != MembershipStateEnum.REVOKED || member.version() != version) {
                        return Mono.error(new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "membership"));
                    }
                    return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                            null, version, receipt.acceptedAt(), receipt.completedAt()));
                }));
    }

    private Mono<CommandReceipt<Void>> leave(LeaveWorkspace command, CommandIdentity identity, String digest, WorkspaceSnapshot snapshot) {
        var workspace = snapshot.workspace();
        var member = snapshot.member();
        if (workspace.version() != command.expectedWorkspaceVersion() || member.version() != command.expectedMemberVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, "membership"));
        }
        if (member.role() == WorkspaceRoleEnum.OWNER) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "membership"));
        }
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var scope = command.scope();
        long version = Math.incrementExact(member.version());
        var revoke = database.sql("""
                        UPDATE arte_platform_workspace_member SET state = :revoked, version = :version
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :id AND version = :expected
                        """).bind("revoked", MembershipStateEnum.REVOKED.getValue()).bind("version", version)
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("id", member.id())
                .bind("expected", member.version());
        var bump = database.sql("""
                        UPDATE arte_platform_workspace SET version = :version, auth_epoch = :epoch, updated_at = :time
                        WHERE tenant_id = :tenant AND id = :workspace AND version = :expected
                        """).bind("version", Math.incrementExact(workspace.version())).bind("epoch", Math.incrementExact(workspace.authEpoch()))
                .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, workspace.updatedAt())))
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("expected", workspace.version());
        return writeOne(revoke, command.meta()).then(revokeInvitations(identity.scope(), member.subjectId())).then(writeOne(bump, command.meta()))
                .then(effects.append(member.subjectId(), identity.scope(), LEAVE, operation, version, Map.of("recordId", member.id())))
                .then(Mono.defer(() -> save(identity, digest, command.meta(), operation, accepted,
                        DefaultMembershipGovernanceService.VOID, null, version)));
    }

    public Mono<CommandReceipt<WorkspaceView>> rename(Authentication authentication, RenameWorkspace command) {
        return transactions.required(() -> identities.requireCurrentActor(authentication)
                .flatMap(current -> rename(current.actor().principal(), command)));
    }

    public Mono<CommandReceipt<WorkspaceView>> renameFromExecution(ExecutionContext context, RenameWorkspace command) {
        var authority = context.authorization();
        if (!command.scope().equals(new Scope(authority.tenantId(), authority.workspaceId()))) {
            return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED, command.meta()));
        }
        return transactions.requireWritable().then(identities.requireCurrentExecutionPrincipal(authority.principal()))
                .flatMap(principal -> rename(principal, command));
    }

    private Mono<CommandReceipt<WorkspaceView>> rename(Principal principal, RenameWorkspace command) {
        var scope = command.scope();
        var commandScope = new CommandScope(scope.tenantId(), scope.workspaceId());
        String digest = DefaultCommandExecutor.digest(List.of(
                Long.toString(command.expectedVersion()), command.name(), command.description()));
        var identity = new CommandIdentity(principal.subjectId(), commandScope, RENAME, command.meta().operationKey());
        return access.lock(principal, scope).flatMap(locked -> {
            Mono<WorkspaceSnapshot> snapshot = membershipSnapshot(principal, scope, locked);
            return receipts.findCurrent(identity)
                    .flatMap(saved -> replay(saved, command.meta(), digest, commandScope, ignored -> snapshot))
                    .switchIfEmpty(Mono.defer(() -> snapshot.flatMap(value -> apply(command, identity, digest, value))));
        });
    }

    public Mono<CommandReceipt<WorkspaceView>> archive(Authentication authentication, ChangeWorkspaceState command) {
        return changeState(authentication, command, WorkspaceStateEnum.ACTIVE, WorkspaceStateEnum.ARCHIVED, "workspace:archive");
    }

    public Mono<CommandReceipt<WorkspaceView>> unarchive(Authentication authentication, ChangeWorkspaceState command) {
        return changeState(authentication, command, WorkspaceStateEnum.ARCHIVED, WorkspaceStateEnum.ACTIVE, "workspace:restore");
    }

    private Mono<CommandReceipt<WorkspaceView>> changeState(Authentication authentication, ChangeWorkspaceState command,
                                                           WorkspaceStateEnum from, WorkspaceStateEnum to, String type) {
        Scope scope = command.scope();
        CommandMeta meta = command.meta();
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(command.expectedWorkspaceVersion()), command.reason()));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()), type, meta.operationKey());
            return access.lock(principal, scope).flatMap(locked -> {
                var governance = Mono.defer(() -> lifecycleContext(principal, scope, locked))
                        .filter(LifecycleContext::governor)
                        .switchIfEmpty(Mono.error(() -> lifecycleError(PlatformErrorCodeEnum.ACCESS_DENIED)));
                return receipts.findCurrent(identity)
                        .flatMap(stored -> replay(stored, meta, digest, identity.scope(), ignored -> governance))
                        .switchIfEmpty(Mono.defer(() -> governance.flatMap(context -> {
                            if (context.defaultSpace()) return Mono.error(lifecycleError(PlatformErrorCodeEnum.POLICY_DENIED));
                            var workspace = context.workspace();
                            if (workspace.version() != command.expectedWorkspaceVersion() || workspace.state() != from)
                                return Mono.error(lifecycleError(PlatformErrorCodeEnum.VERSION_CONFLICT));
                            String operation = ids.nextId();
                            Instant accepted = PlatformTimes.businessNow(clock);
                            var view = context.view();
                            var changed = new WorkspaceView(scope, view.name(), view.description(), to, view.currentRole(),
                                    Math.incrementExact(workspace.version()), view.identity());
                            long epoch = Math.incrementExact(workspace.authEpoch());
                            return transitionWorkspace(workspace, to, changed.version(), epoch, meta)
                                    .then(effects.append(identity.actorSubjectId(), identity.scope(), type, operation, epoch, Map.of("state", to.name())))
                                    .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, SCHEMA, changed, changed.version())));
                        })));
            });
        }));
    }

    Mono<LifecycleContext> lifecycleContext(Principal principal, Scope scope, R2dbcWorkspaceAccessStore.LockedWorkspace locked) {
        return access.tenantSnapshot(principal, scope.tenantId(), locked.tenant(), locked.tenantMember()).flatMap(tenant -> {
            var workspace = locked.workspace();
            var membership = locked.member().filter(member -> member.state() == MembershipStateEnum.ACTIVE);
            boolean governor = tenant.member().role() == TenantRoleEnum.OWNER
                    || membership.filter(member -> member.role() == WorkspaceRoleEnum.OWNER).isPresent();
            if (!governor && (membership.isEmpty() || workspace.state() == WorkspaceStateEnum.CLOSING || workspace.state() == WorkspaceStateEnum.DELETED))
                return Mono.error(lifecycleError(PlatformErrorCodeEnum.NOT_FOUND));
            String personal = tenant.tenant().personalSubjectId();
            // 默认范围在个人空间初始化时固定，避免在父范围之后锁定可变偏好。
            Mono<Boolean> defaultSpace = personal == null ? Mono.just(false) : database.sql("""
                            SELECT default_tenant_id, default_workspace_id FROM arte_platform_workspace_preference WHERE subject_id = :subject
                            """).bind("subject", personal)
                    .map((row, metadata) -> scope.equals(new Scope(row.get("default_tenant_id", String.class), row.get("default_workspace_id", String.class))))
                    .one().switchIfEmpty(Mono.error(() -> lifecycleError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
            var identity = new WorkspaceIdentity(tenant.tenant().name(), tenant.tenant().type(),
                    principal.subjectId().equals(personal), principal.subjectId().equals(workspace.createdBy()));
            var view = new WorkspaceView(scope, workspace.name(), workspace.description(), workspace.state(),
                    membership.map(WorkspaceMembership::role).orElse(WorkspaceRoleEnum.OWNER), workspace.version(), identity);
            return defaultSpace.map(isDefault -> new LifecycleContext(workspace, view, governor, isDefault));
        });
    }

    Mono<Void> transitionWorkspace(Workspace workspace, WorkspaceStateEnum state, long version, long epoch, CommandMeta meta) {
        return writeOne(database.sql("""
                        UPDATE arte_platform_workspace SET state = :state, version = :version, auth_epoch = :epoch, updated_at = :time
                        WHERE tenant_id = :tenant AND id = :space AND version = :expected
                        """).bind("state", state.getValue()).bind("version", version).bind("epoch", epoch)
                .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, workspace.updatedAt())))
                .bind("tenant", workspace.scope().tenantId()).bind("space", workspace.scope().workspaceId()).bind("expected", workspace.version()), meta);
    }

    private static PlatformException lifecycleError(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "workspace-lifecycle");
    }

    /**
     * 当前事务中锁定的生命周期操作资格与原工作区视图。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 19:56 ✾
     */
    record LifecycleContext(Workspace workspace, WorkspaceView view, boolean governor, boolean defaultSpace) {
    }

    private Mono<CommandReceipt<WorkspaceView>> replay(StoredCommandReceipt stored, CommandMeta meta, String digest,
                                                       CommandScope expected, Function<Scope, ? extends Mono<?>> readCurrent) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(error(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta));
        }
        var receipt = stored.receipt();
        if (!SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof WorkspaceView view) || !view.scope().tenantId().equals(expected.tenantId())
                || (expected.workspaceId() != null && !view.scope().workspaceId().equals(expected.workspaceId()))
                || receipt.resultVersion() != view.version()) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta));
        }
        return readCurrent.apply(view.scope()).thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                view, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<WorkspaceSnapshot> currentSnapshot(Principal principal, Scope scope) {
        return access.lock(principal, scope).flatMap(locked -> membershipSnapshot(principal, scope, locked));
    }

    private Mono<WorkspaceSnapshot> membershipSnapshot(Principal principal, Scope scope, R2dbcWorkspaceAccessStore.LockedWorkspace locked) {
        return access.snapshot(principal, scope, locked)
                .onErrorMap(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.SPACE_CLOSING
                        ? new PlatformException(PlatformErrorCodeEnum.SPACE_READ_ONLY, "authorization-check") : failure);
    }

    private Mono<CommandReceipt<WorkspaceView>> apply(RenameWorkspace command, CommandIdentity identity, String digest,
                                                       WorkspaceSnapshot snapshot) {
        var permission = DefaultRolePermissions.workspace(WORKSPACE_UPDATE, snapshot);
        if (permission != AccessReasonEnum.ALLOWED) {
            var code = permission == AccessReasonEnum.LIFECYCLE_DENIED
                    ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED;
            return Mono.error(new PlatformException(code, "authorization-check"));
        }
        var previous = snapshot.workspace();
        if (previous.version() != command.expectedVersion()) {
            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT, command.meta()));
        }
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var updated = new Workspace(previous.scope(), command.name(), command.description(), previous.state(), previous.createdBy(),
                Math.incrementExact(previous.version()), previous.authEpoch(), previous.createdAt(),
                PlatformTimes.notBefore(clock, previous.updatedAt()));
        return database.sql("""
                        UPDATE arte_platform_workspace SET name = :name, description = :description, version = :version, updated_at = :time
                        WHERE tenant_id = :tenant AND id = :workspace AND version = :expected
                        """).bind("name", updated.name()).bind("description", updated.description()).bind("version", updated.version())
                .bind("time", PlatformUtcTimes.encode(updated.updatedAt())).bind("tenant", updated.scope().tenantId())
                .bind("workspace", updated.scope().workspaceId()).bind("expected", previous.version()).fetch().rowsUpdated()
                .filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT, command.meta())))
                .then(effects.append(identity.actorSubjectId(), identity.scope(), "workspace:renamed", operation, updated.version(),
                        Map.of("workspaceEpoch", Long.toString(updated.authEpoch()))))
                .then(Mono.defer(() -> {
                    var changed = WorkspaceAccessSupport.validateWorkspaceSnapshot(snapshot.tenant(), updated.scope(), updated,
                            snapshot.member(), snapshot::policy, false, clock);
                    return save(identity, digest, command.meta(), operation, accepted, SCHEMA,
                            WorkspaceViewMapper.workspace(changed), updated.version());
                }));
    }

    <T> Mono<CommandReceipt<T>> save(CommandIdentity identity, String digest, CommandMeta meta,
                                             String operation, Instant accepted, String schema, T value, long version) {
        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                value, version, accepted, PlatformTimes.notBefore(clock, accepted));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, schema, receipt, 0))
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT, meta)))
                .thenReturn(receipt);
    }

    static Mono<Void> writeOne(DatabaseClient.GenericExecuteSpec write, CommandMeta meta) {
        return write.fetch().rowsUpdated().filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT, meta)))
                .onErrorMap(DuplicateKeyException.class, failure -> error(PlatformErrorCodeEnum.VERSION_CONFLICT, meta)).then();
    }

    private static PlatformException error(PlatformErrorCodeEnum code, CommandMeta meta) {
        return new PlatformException(code, meta.traceId());
    }
}
