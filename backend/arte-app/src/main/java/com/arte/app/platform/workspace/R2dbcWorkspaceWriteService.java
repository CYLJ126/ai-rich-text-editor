package com.arte.app.platform.workspace;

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
import com.arte.core.application.workspace.WorkspaceAccessSupport.TenantSnapshot;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.application.workspace.WorkspaceViewMapper;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.InvitationStateEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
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
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.CreateWorkspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.LeaveWorkspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.RenameWorkspace;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.workspace.WorkspaceProvisioningParticipant;
import com.arte.core.utils.ContentDigests;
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
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_UPDATE;

/**
 * 工作区创建、改名和退出事务，提交前复核权限并保存审计、Outbox 和幂等回执。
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
    private static final String SCHEMA = "workspace:view:v1";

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
        var now = PlatformUtcTimes.encode(createdAt);
        var policy = defaults.workspace(scope, snapshot.policy());
        long tenantVersion = Math.incrementExact(tenant.version());
        long tenantEpoch = Math.incrementExact(tenant.authEpoch());

        var workspaceInsert = database.sql("""
                        INSERT INTO arte_platform_workspace
                            (tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, :workspace, :name, :description, :state, :subject, 0, 0, :now, :now)
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("name", command.name())
                .bind("description", command.description()).bind("state", WorkspaceStateEnum.ACTIVE.getValue())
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
        var tenantUpdate = database.sql("""
                        UPDATE arte_platform_tenant SET version = :version, auth_epoch = :epoch, updated_at = :time
                        WHERE id = :tenant AND version = :expected
                        """).bind("tenant", tenant.id()).bind("version", tenantVersion).bind("epoch", tenantEpoch)
                .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(createdAt, tenant.updatedAt())))
                .bind("expected", tenant.version());
        var meta = command.meta();
        return writeOne(workspaceInsert, meta).then(writeOne(memberInsert, meta)).then(writeOne(policyInsert, meta))
                .then(writeOne(tenantUpdate, meta))
                .thenMany(Flux.fromIterable(provisioning).concatMap(participant -> participant.provisionReactive(actor, scope, operation)))
                .then(effects.append(subject, new CommandScope(scope.tenantId(), scope.workspaceId()), "workspace:created", operation, 0,
                        Map.of("tenantEpoch", Long.toString(tenantEpoch), "workspaceEpoch", "0")))
                .then(currentSnapshot(actor.principal(), scope))
                .flatMap(changed -> save(identity, digest, meta, operation, accepted, SCHEMA, WorkspaceViewMapper.workspace(changed), 0));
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
        var invitations = database.sql("""
                        UPDATE arte_platform_membership_invitation SET state = :revoked, version = version + 1
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND target_subject_id = :subject AND state = :pending
                        """).bind("revoked", InvitationStateEnum.REVOKED.getValue()).bind("pending", InvitationStateEnum.PENDING.getValue())
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("subject", member.subjectId());
        var bump = database.sql("""
                        UPDATE arte_platform_workspace SET version = :version, auth_epoch = :epoch, updated_at = :time
                        WHERE tenant_id = :tenant AND id = :workspace AND version = :expected
                        """).bind("version", Math.incrementExact(workspace.version())).bind("epoch", Math.incrementExact(workspace.authEpoch()))
                .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, workspace.updatedAt())))
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("expected", workspace.version());
        return writeOne(revoke, command.meta()).then(invitations.then()).then(writeOne(bump, command.meta()))
                .then(effects.append(member.subjectId(), identity.scope(), LEAVE, operation, version, Map.of("recordId", member.id())))
                .then(Mono.defer(() -> save(identity, digest, command.meta(), operation, accepted,
                        DefaultMembershipGovernanceService.VOID, null, version)));
    }

    public Mono<CommandReceipt<WorkspaceView>> rename(Authentication authentication, RenameWorkspace command) {
        var actor = identities.requireCurrentActor(authentication);
        var scope = command.scope();
        var commandScope = new CommandScope(scope.tenantId(), scope.workspaceId());
        String digest = DefaultCommandExecutor.digest(List.of(
                Long.toString(command.expectedVersion()), command.name(), command.description()));
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), commandScope, RENAME, command.meta().operationKey());
            return access.lock(principal, scope).flatMap(locked -> {
                Mono<WorkspaceSnapshot> snapshot = membershipSnapshot(principal, scope, locked);
                return receipts.findCurrent(identity)
                        .flatMap(saved -> replay(saved, command.meta(), digest, commandScope, ignored -> snapshot))
                        .switchIfEmpty(Mono.defer(() -> snapshot.flatMap(value -> apply(command, identity, digest, value))));
            });
        }));
    }

    private Mono<CommandReceipt<WorkspaceView>> replay(StoredCommandReceipt stored, CommandMeta meta, String digest,
                                                       CommandScope expected, Function<Scope, Mono<WorkspaceSnapshot>> readCurrent) {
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

    private <T> Mono<CommandReceipt<T>> save(CommandIdentity identity, String digest, CommandMeta meta,
                                             String operation, Instant accepted, String schema, T value, long version) {
        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                value, version, accepted, PlatformTimes.notBefore(clock, accepted));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, schema, receipt, 0))
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT, meta)))
                .thenReturn(receipt);
    }

    private static Mono<Void> writeOne(DatabaseClient.GenericExecuteSpec write, CommandMeta meta) {
        return write.fetch().rowsUpdated().filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT, meta)))
                .onErrorMap(DuplicateKeyException.class, failure -> error(PlatformErrorCodeEnum.VERSION_CONFLICT, meta)).then();
    }

    private static PlatformException error(PlatformErrorCodeEnum code, CommandMeta meta) {
        return new PlatformException(code, meta.traceId());
    }
}
