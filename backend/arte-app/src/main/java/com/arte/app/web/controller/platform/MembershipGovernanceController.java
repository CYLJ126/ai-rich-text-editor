package com.arte.app.web.controller.platform;

import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.persistence.PlatformPersistenceExecutor;
import com.arte.app.platform.workspace.R2dbcMembershipAcceptanceService;
import com.arte.app.platform.workspace.R2dbcMembershipManagementService;
import com.arte.app.platform.workspace.R2dbcMembershipManagementService.MemberRow;
import com.arte.app.platform.workspace.R2dbcWorkspaceWriteService;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.app.web.platform.StrictPlatformRequest;
import com.arte.core.application.workspace.DefaultMembershipGovernanceService;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.InvitationStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.workspace.Tenant;
import com.arte.core.pojo.workspace.TenantInvitation;
import com.arte.core.pojo.workspace.WorkspaceInvitation;
import com.arte.core.pojo.workspace.TenantCommands;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceCommands;
import com.arte.core.pojo.workspace.WorkspaceViews.*;
import com.arte.core.spi.workspace.InvitationStore;
import com.arte.core.spi.workspace.TenantInvitationStore;
import com.arte.core.spi.workspace.TenantStore;
import com.arte.core.spi.workspace.WorkspaceStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Locale;
import java.util.function.Function;

/**
 * 租户和空间成员治理及本人邀请箱的 HTTP 适配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/05 21:08 ✾
 */
@RestController
@RequestMapping("/workspace")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public class MembershipGovernanceController {

    private final DefaultMembershipGovernanceService service;
    private final PlatformAuthenticatedExecutor executor;
    private final RbacIdentityProvider identities;
    private final TenantStore tenants;
    private final WorkspaceStore workspaces;
    private final InvitationStore invitations;
    private final TenantInvitationStore tenantInvitations;
    private final R2dbcWorkspaceWriteService workspaceWrites;
    private final R2dbcMembershipAcceptanceService membershipAcceptance;
    private final R2dbcMembershipManagementService membershipManagement;

    public MembershipGovernanceController(DefaultMembershipGovernanceService service, RbacIdentityProvider identities,
                                          PlatformPersistenceExecutor persistence, TenantStore tenants, WorkspaceStore workspaces,
                                          InvitationStore invitations,
                                          TenantInvitationStore tenantInvitations, R2dbcWorkspaceWriteService workspaceWrites,
                                          R2dbcMembershipAcceptanceService membershipAcceptance, R2dbcMembershipManagementService membershipManagement) {
        this.service = service;
        this.executor = new PlatformAuthenticatedExecutor(identities, persistence);
        this.identities = identities;
        this.tenants = tenants;
        this.workspaces = workspaces;
        this.invitations = invitations;
        this.tenantInvitations = tenantInvitations;
        this.workspaceWrites = workspaceWrites;
        this.membershipAcceptance = membershipAcceptance;
        this.membershipManagement = membershipManagement;
    }

    public record Target(@NotBlank @Size(max = 256) String tenantId, Scope scope) implements StrictPlatformRequest {
        public Target {
            if (scope != null && !scope.tenantId().equals(tenantId)) {
                throw new IllegalArgumentException("Scope mismatch");
            }
        }
    }

    public record Lookup(@NotBlank @Size(max = 256) String tenantId, Scope scope,
                         @NotBlank @Size(max = 100) String account) implements StrictPlatformRequest {
        public Lookup {
            if (scope != null && !scope.tenantId().equals(tenantId)) {
                throw new IllegalArgumentException("Scope mismatch");
            }
        }
    }

    public record InvitationTarget(String subjectId, String displayName) {
    }

    public record InvitationRow(String invitationId, String tenantId, Scope scope, String targetSubjectId,
                                String targetDisplayName, String targetName, Integer role, int state,
                                Instant expiresAt, long version, String tenantName, Integer tenantType,
                                String hostDisplayName, String inviterDisplayName, String sharingBoundary) {
    }

    public record TenantPage(@NotBlank @Size(max = 256) String tenantId, @Min(1) Long current,
                             @Min(1) @Max(100) Long size) implements StrictPlatformRequest {
    }

    public record SpacePage(@NotNull Scope scope, @Min(1) Long current, @Min(1) @Max(100) Long size)
            implements StrictPlatformRequest {
    }

    public record TenantInvitationPage(@NotBlank @Size(max = 256) String tenantId, @Min(1) Long current,
                                       @Min(1) @Max(100) Long size, @Min(0) @Max(4) Integer state)
            implements StrictPlatformRequest {
    }

    public record SpaceInvitationPage(@NotNull Scope scope, @Min(1) Long current, @Min(1) @Max(100) Long size,
                                      @Min(0) @Max(4) Integer state) implements StrictPlatformRequest {
    }

    public record Page(@Min(1) Long current, @Min(1) @Max(100) Long size,
                       @Min(0) @Max(4) Integer state) implements StrictPlatformRequest {
    }

    public record TenantInvite(@NotBlank @Size(max = 256) String tenantId, @NotNull @Min(0) Long expectedTenantVersion,
                               @NotBlank @Size(max = 256) String targetSubjectId,
                               Instant expiresAt) implements StrictPlatformRequest {
    }

    public record SpaceInvite(@NotNull Scope scope, @NotNull @Min(0) Long expectedWorkspaceVersion,
                              @NotBlank @Size(max = 256) String targetSubjectId,
                              @NotNull @Min(2) @Max(3) Integer role,
                              Instant expiresAt) implements StrictPlatformRequest {
    }

    public record TenantRevoke(@NotBlank @Size(max = 256) String tenantId, @NotNull @Min(0) Long expectedTenantVersion,
                               @NotBlank @Size(max = 256) String invitationId,
                               @NotNull @Min(0) Long expectedInvitationVersion)
            implements StrictPlatformRequest {
    }

    public record SpaceRevoke(@NotNull Scope scope, @NotNull @Min(0) Long expectedWorkspaceVersion,
                              @NotBlank @Size(max = 256) String invitationId,
                              @NotNull @Min(0) Long expectedInvitationVersion)
            implements StrictPlatformRequest {
    }

    public record Accept(@NotBlank @Size(max = 256) String invitationId,
                         @NotNull @Min(0) Long expectedInvitationVersion)
            implements StrictPlatformRequest {
    }

    public record TenantRole(@NotBlank @Size(max = 256) String tenantId, @NotBlank @Size(max = 256) String memberId,
                             @NotNull @Min(0) Long expectedMemberVersion, @NotNull @Min(0) Long expectedTenantVersion,
                             @NotNull @Min(1) @Max(2) Integer role) implements StrictPlatformRequest {
    }

    public record SpaceRole(@NotNull Scope scope, @NotBlank @Size(max = 256) String memberId,
                            @NotNull @Min(0) Long expectedMemberVersion, @NotNull @Min(0) Long expectedWorkspaceVersion,
                            @NotNull @Min(1) @Max(3) Integer role) implements StrictPlatformRequest {
    }

    public record TenantRemove(@NotBlank @Size(max = 256) String tenantId, @NotBlank @Size(max = 256) String memberId,
                               @NotNull @Min(0) Long expectedMemberVersion, @NotNull @Min(0) Long expectedTenantVersion)
            implements StrictPlatformRequest {
    }

    public record SpaceRemove(@NotNull Scope scope, @NotBlank @Size(max = 256) String memberId,
                              @NotNull @Min(0) Long expectedMemberVersion,
                              @NotNull @Min(0) Long expectedWorkspaceVersion)
            implements StrictPlatformRequest {
    }

    public record Leave(@NotNull Scope scope, @NotNull @Min(0) Long expectedMemberVersion,
                        @NotNull @Min(0) Long expectedWorkspaceVersion) implements StrictPlatformRequest {
    }

    public record TenantTransfer(@NotBlank @Size(max = 256) String tenantId,
                                 @NotBlank @Size(max = 256) String targetMemberId,
                                 @NotNull @Min(0) Long expectedOwnerMemberVersion,
                                 @NotNull @Min(0) Long expectedTargetMemberVersion,
                                 @NotNull @Min(0) Long expectedTenantVersion) implements StrictPlatformRequest {
    }

    public record SpaceTransfer(@NotNull Scope scope, @NotBlank @Size(max = 256) String targetMemberId,
                                @NotNull @Min(0) Long expectedOwnerMemberVersion,
                                @NotNull @Min(0) Long expectedTargetMemberVersion,
                                @NotNull @Min(0) Long expectedWorkspaceVersion) implements StrictPlatformRequest {
    }

    private <T> Mono<ResultContext<T>> call(Authentication auth, Locale locale, Function<TrustedActor, T> work) {
        return executor.call(auth, work).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    private static PageQuery page(Long current, Long size) {
        return new PageQuery(current == null ? 1 : current, size == null ? 20 : size);
    }

    private String name(String subject) {
        return identities.subjectName(subject).orElse(null);
    }

    @PostMapping("/getMembershipCapabilities")
    public Mono<ResultContext<MembershipCapabilities>> capabilities(Authentication auth, @Valid @RequestBody Target request, Locale locale) {
        return membershipManagement.capabilities(auth, request.tenantId(), request.scope())
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/findInvitationTarget")
    public Mono<ResultContext<InvitationTarget>> lookup(Authentication auth, @Valid @RequestBody Lookup request, Locale locale) {
        return call(auth, locale, actor -> {
            service.requireInvitationAccess(actor, request.tenantId(), request.scope());
            String name = request.account().strip();
            return identities.findInvitationPrincipal(name)
                    .map(value -> new InvitationTarget(value.subjectId(), name))
                    .orElseThrow(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "invitation-target"));
        });
    }

    @PostMapping("/listTenantMembers")
    public Mono<ResultContext<PageResult<MemberRow>>> tenantMembers(Authentication auth, @Valid @RequestBody TenantPage request, Locale locale) {
        return membershipManagement.listTenantMembers(auth, request.tenantId(), page(request.current(), request.size()))
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/listWorkspaceMembers")
    public Mono<ResultContext<PageResult<MemberRow>>> workspaceMembers(Authentication auth, @Valid @RequestBody SpacePage request, Locale locale) {
        return membershipManagement.listWorkspaceMembers(auth, request.scope(), page(request.current(), request.size()))
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale));
    }

    private InvitationRow invitationRow(String id, String tenantId, Scope scope, String target, Integer role,
                                        int state, Instant expiresAt, long version, boolean inbox, String issuer) {
        String ownerTenant = scope == null ? tenantId : scope.tenantId();
        Tenant tenant = tenants.find(ownerTenant).orElse(null);
        String boundary = scope == null
                ? "仅加入此组织，不自动加入任何工作空间或获得资源读取权限。"
                : "仅加入此工作空间，不开放其他空间；私有文章、会话和凭据仍按各自权限保护。负责人交接不改变空间归属。";
        return new InvitationRow(id, tenantId, scope, target, inbox ? null : name(target),
                scope == null ? tenant == null ? null : tenant.name()
                        : workspaces.find(scope).map(Workspace::name).orElse(null),
                role, state, expiresAt, version, tenant == null ? null : tenant.name(),
                tenant == null ? null : tenant.type().getValue(),
                tenant == null || tenant.personalSubjectId() == null ? null : name(tenant.personalSubjectId()),
                issuer == null ? null : name(issuer), boundary);
    }

    private InvitationRow tenantRow(TenantInvitationView view, boolean inbox) {
        String issuer = tenantInvitations.findTenantInvitation(view.invitationId()).map(TenantInvitation::issuedBy).orElse(null);
        return invitationRow(view.invitationId(), view.tenantId(), null, view.targetSubjectId(), null,
                view.state().getValue(), view.expiresAt(), view.version(), inbox, issuer);
    }

    private InvitationRow workspaceRow(InvitationView view, boolean inbox) {
        String issuer = invitations.find(view.invitationId()).map(WorkspaceInvitation::issuedBy).orElse(null);
        return invitationRow(view.invitationId(), null, view.scope(), view.targetSubjectId(), view.role().getValue(),
                view.state().getValue(), view.expiresAt(), view.version(), inbox, issuer);
    }

    private static InvitationStateEnum invitationState(Integer state) {
        return state == null ? null : InvitationStateEnum.values()[state];
    }

    @PostMapping("/getMyPendingInvitationCounts")
    public Mono<ResultContext<DefaultMembershipGovernanceService.InvitationCounts>> pendingCounts(Authentication auth, Locale locale) {
        return membershipManagement.pendingInvitationCounts(auth)
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/listTenantInvitations")
    public Mono<ResultContext<PageResult<InvitationRow>>> tenantInvitations(Authentication auth, @Valid @RequestBody TenantInvitationPage request, Locale locale) {
        return call(auth, locale, actor -> service.listTenantInvitations(actor, request.tenantId(), page(request.current(), request.size()), invitationState(request.state())).map(v -> tenantRow(v, false)));
    }

    @PostMapping("/listWorkspaceInvitations")
    public Mono<ResultContext<PageResult<InvitationRow>>> workspaceInvitations(Authentication auth, @Valid @RequestBody SpaceInvitationPage request, Locale locale) {
        return call(auth, locale, actor -> service.listWorkspaceInvitations(actor, request.scope(), page(request.current(), request.size()), invitationState(request.state())).map(v -> workspaceRow(v, false)));
    }

    @PostMapping("/listMyTenantInvitations")
    public Mono<ResultContext<PageResult<InvitationRow>>> myTenantInvitations(Authentication auth, @Valid @RequestBody Page request, Locale locale) {
        return call(auth, locale, actor -> service.listMyTenantInvitations(actor, page(request.current(), request.size()), invitationState(request.state())).map(v -> tenantRow(v, true)));
    }

    @PostMapping("/listMyWorkspaceInvitations")
    public Mono<ResultContext<PageResult<InvitationRow>>> myWorkspaceInvitations(Authentication auth, @Valid @RequestBody Page request, Locale locale) {
        return call(auth, locale, actor -> service.listInvitations(actor, page(request.current(), request.size()), invitationState(request.state())).map(v -> workspaceRow(v, true)));
    }

    @PostMapping("/inviteTenantMember")
    public Mono<ResultContext<CommandReceipt<TenantInvitationView>>> inviteTenantMember(Authentication auth,
                                                                                        @Valid @RequestBody TenantInvite request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        TenantCommands.InviteTenantMember command = new TenantCommands.InviteTenantMember(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.tenantId(), request.expectedTenantVersion(), request.targetSubjectId(), request.expiresAt());
        return workspaceWrites.inviteTenantMember(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/inviteWorkspaceMember")
    public Mono<ResultContext<CommandReceipt<InvitationView>>> inviteWorkspaceMember(Authentication auth,
                                                                                     @Valid @RequestBody SpaceInvite request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        WorkspaceCommands.InviteMember command = new WorkspaceCommands.InviteMember(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.scope(), request.expectedWorkspaceVersion(), request.targetSubjectId(),
                WorkspaceRoleEnum.values()[request.role()], request.expiresAt());
        return workspaceWrites.inviteMember(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/revokeTenantInvitation")
    public Mono<ResultContext<CommandReceipt<TenantInvitationView>>> revokeTenantInvitation(Authentication auth,
                                                                                            @Valid @RequestBody TenantRevoke request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        TenantCommands.RevokeTenantInvitation command = new TenantCommands.RevokeTenantInvitation(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.tenantId(), request.expectedTenantVersion(), request.invitationId(),
                request.expectedInvitationVersion());
        return workspaceWrites.revokeTenantInvitation(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/revokeWorkspaceInvitation")
    public Mono<ResultContext<CommandReceipt<InvitationView>>> revokeWorkspaceInvitation(Authentication auth,
                                                                                         @Valid @RequestBody SpaceRevoke request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        WorkspaceCommands.RevokeInvitation command = new WorkspaceCommands.RevokeInvitation(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.scope(), request.invitationId(), request.expectedInvitationVersion(),
                request.expectedWorkspaceVersion());
        return workspaceWrites.revokeInvitation(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/acceptTenantInvitation")
    public Mono<ResultContext<CommandReceipt<TenantJoinResult>>> acceptTenantInvitation(Authentication auth,
                                                                                        @Valid @RequestBody Accept request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        TenantCommands.AcceptTenantInvitation command = new TenantCommands.AcceptTenantInvitation(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.invitationId(), request.expectedInvitationVersion());
        return membershipAcceptance.acceptTenant(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/acceptWorkspaceInvitation")
    public Mono<ResultContext<CommandReceipt<JoinResult>>> acceptWorkspaceInvitation(Authentication auth,
                                                                                     @Valid @RequestBody Accept request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        WorkspaceCommands.AcceptInvitation command = new WorkspaceCommands.AcceptInvitation(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.invitationId(), request.expectedInvitationVersion());
        return membershipAcceptance.acceptWorkspace(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/declineTenantInvitation")
    public Mono<ResultContext<CommandReceipt<TenantInvitationView>>> declineTenantInvitation(Authentication auth,
                                                                                             @Valid @RequestBody Accept request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        return workspaceWrites.declineTenantInvitation(auth, new TenantCommands.DeclineTenantInvitation(
                        new CommandMeta(key, PlatformHttpContext.traceId(http)), request.invitationId(), request.expectedInvitationVersion()))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/declineWorkspaceInvitation")
    public Mono<ResultContext<CommandReceipt<InvitationView>>> declineWorkspaceInvitation(Authentication auth,
                                                                                          @Valid @RequestBody Accept request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        return workspaceWrites.declineInvitation(auth, new WorkspaceCommands.DeclineInvitation(
                        new CommandMeta(key, PlatformHttpContext.traceId(http)), request.invitationId(), request.expectedInvitationVersion()))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/changeTenantMemberRole")
    public Mono<ResultContext<CommandReceipt<TenantMemberView>>> changeTenantMemberRole(Authentication auth,
                                                                                        @Valid @RequestBody TenantRole request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        TenantCommands.ChangeTenantMemberRole command = new TenantCommands.ChangeTenantMemberRole(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.tenantId(), request.memberId(), request.expectedMemberVersion(),
                request.expectedTenantVersion(), TenantRoleEnum.values()[request.role()]);
        return membershipManagement.changeTenantRole(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/changeWorkspaceMemberRole")
    public Mono<ResultContext<CommandReceipt<MemberView>>> changeWorkspaceMemberRole(Authentication auth,
                                                                                     @Valid @RequestBody SpaceRole request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        WorkspaceCommands.ChangeMemberRole command = new WorkspaceCommands.ChangeMemberRole(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.scope(), request.memberId(), request.expectedMemberVersion(),
                request.expectedWorkspaceVersion(), WorkspaceRoleEnum.values()[request.role()]);
        return membershipManagement.changeWorkspaceRole(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/removeTenantMember")
    public Mono<ResultContext<CommandReceipt<Void>>> removeTenantMember(Authentication auth,
                                                                        @Valid @RequestBody TenantRemove request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        TenantCommands.RemoveTenantMember command = new TenantCommands.RemoveTenantMember(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.tenantId(), request.memberId(), request.expectedMemberVersion(),
                request.expectedTenantVersion());
        return membershipManagement.removeTenant(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/removeWorkspaceMember")
    public Mono<ResultContext<CommandReceipt<Void>>> removeWorkspaceMember(Authentication auth,
                                                                           @Valid @RequestBody SpaceRemove request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        WorkspaceCommands.RemoveMember command = new WorkspaceCommands.RemoveMember(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.scope(), request.memberId(), request.expectedMemberVersion(),
                request.expectedWorkspaceVersion());
        return membershipManagement.removeWorkspace(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/leaveWorkspace")
    public Mono<ResultContext<CommandReceipt<Void>>> leaveWorkspace(Authentication auth,
                                                                    @Valid @RequestBody Leave request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        WorkspaceCommands.LeaveWorkspace command = new WorkspaceCommands.LeaveWorkspace(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.scope(), request.expectedMemberVersion(), request.expectedWorkspaceVersion());
        return workspaceWrites.leave(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/transferTenantOwner")
    public Mono<ResultContext<CommandReceipt<TenantView>>> transferTenantOwner(Authentication auth,
                                                                               @Valid @RequestBody TenantTransfer request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        TenantCommands.TransferTenantOwner command = new TenantCommands.TransferTenantOwner(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.tenantId(), request.targetMemberId(), request.expectedOwnerMemberVersion(),
                request.expectedTargetMemberVersion(), request.expectedTenantVersion());
        return membershipManagement.transferTenant(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/transferWorkspaceOwner")
    public Mono<ResultContext<CommandReceipt<WorkspaceView>>> transferWorkspaceOwner(Authentication auth,
                                                                                     @Valid @RequestBody SpaceTransfer request, @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        WorkspaceCommands.TransferOwner command = new WorkspaceCommands.TransferOwner(new CommandMeta(key, PlatformHttpContext.traceId(http)),
                request.scope(), request.targetMemberId(), request.expectedOwnerMemberVersion(),
                request.expectedTargetMemberVersion(), request.expectedWorkspaceVersion());
        return membershipManagement.transferWorkspace(auth, command).map(receipt -> ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale));
    }
}
