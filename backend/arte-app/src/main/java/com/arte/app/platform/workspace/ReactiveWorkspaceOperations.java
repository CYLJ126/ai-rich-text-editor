package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.persistence.PlatformPersistenceExecutor;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.workspace.*;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.VerifiedAccess;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.workspace.*;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.function.Function;

/**
 * 可信会话到公共 API 的响应式适配，不实现空间领域规则。
 * 调用时复制最小会话身份。空间命令和回执使用 R2DBC 事务。
 * 通用授权在订阅后由有界数据库线程核验身份并执行同步调用。
 * 不读取 UserContext，不缓存权限、不自动重试或改变 operationKey。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 18:22 ✾
 */
public final class ReactiveWorkspaceOperations {

    private final PlatformAuthenticatedExecutor authenticated;
    private final R2dbcPersonalWorkspaceService personal;
    private final R2dbcTenantGovernanceService tenants;
    private final R2dbcWorkspaceDirectoryService directory;
    private final AuthorizationService authorization;
    private final R2dbcWorkspacePolicyService policies;
    private final WorkspaceDirectoryBrowser browser;
    private final R2dbcWorkspaceWriteService writes;
    private final R2dbcWorkspaceClosureService lifecycle;
    private final R2dbcMembershipAcceptanceService acceptance;
    private final R2dbcMembershipManagementService membership;

    public ReactiveWorkspaceOperations(RbacIdentityProvider identities, PlatformPersistenceExecutor executor,
                                       R2dbcPersonalWorkspaceService personal, R2dbcTenantGovernanceService tenants,
                                       R2dbcWorkspaceDirectoryService directory,
                                       AuthorizationService authorization,
                                       R2dbcWorkspacePolicyService policies,
                                       WorkspaceDirectoryBrowser browser, R2dbcWorkspaceWriteService writes,
                                       R2dbcWorkspaceClosureService lifecycle, R2dbcMembershipAcceptanceService acceptance,
                                       R2dbcMembershipManagementService membership) {
        this.authenticated = new PlatformAuthenticatedExecutor(identities, executor);
        this.personal = personal;
        this.tenants = tenants;
        this.directory = directory;
        this.authorization = authorization;
        this.policies = policies;
        this.browser = browser;
        this.writes = writes;
        this.lifecycle = lifecycle;
        this.acceptance = acceptance;
        this.membership = membership;
    }

    public Mono<CommandReceipt<WorkspaceViews.PersonalWorkspaceView>> initializePersonal(Authentication authentication, CommandMeta meta) {
        return personal.initialize(authentication, meta);
    }

    public Mono<PageResult<WorkspaceViews.WorkspaceSummary>> listAccessible(Authentication authentication, PageQuery query) {
        return directory.listAccessible(authentication, query);
    }

    public Mono<WorkspaceDirectoryBrowser.Page> browseAccessible(Authentication authentication, String token, WorkspaceBrowseQuery query) {
        return browser.browse(authentication, token, query);
    }

    public Mono<Long> countAccessible(Authentication authentication) {
        return directory.countAccessible(authentication);
    }

    public Mono<WorkspaceViews.WorkspaceView> get(Authentication authentication, Scope scope) {
        return writes.get(authentication, scope);
    }

    public Mono<CommandReceipt<WorkspaceViews.WorkspaceView>> create(Authentication authentication, WorkspaceCommands.CreateWorkspace command) {
        return writes.create(authentication, command);
    }

    public Mono<CommandReceipt<WorkspaceViews.WorkspaceView>> rename(Authentication authentication, WorkspaceCommands.RenameWorkspace command) {
        return writes.rename(authentication, command);
    }

    public Mono<WorkspaceViews.PreferenceView> getPreference(Authentication authentication) {
        return personal.getPreference(authentication);
    }

    public Mono<CommandReceipt<?>> getCommandReceipt(Authentication authentication, String operationId) {
        return writes.receipt(authentication, operationId)
                .switchIfEmpty(policies.receipt(authentication, operationId))
                .switchIfEmpty(tenants.receipt(authentication, operationId))
                .switchIfEmpty(personal.receipt(authentication, operationId))
                .switchIfEmpty(acceptance.receipt(authentication, operationId))
                .switchIfEmpty(membership.receipt(authentication, operationId))
                .switchIfEmpty(lifecycle.receipt(authentication, operationId))
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "command-receipt")));
    }

    public Mono<CommandReceipt<WorkspaceViews.PreferenceView>> updatePreference(Authentication authentication, WorkspaceCommands.UpdatePreference command) {
        return personal.updatePreference(authentication, command);
    }

    public Mono<WorkspacePolicyViews.TenantPolicyView> getTenantPolicy(Authentication authentication, String tenantId) {
        return policies.getTenantPolicy(authentication, tenantId);
    }

    public Mono<WorkspacePolicyViews.WorkspacePolicyView> getWorkspacePolicy(Authentication authentication, Scope scope) {
        return policies.getWorkspacePolicy(authentication, scope);
    }

    public Mono<WorkspacePolicyViews.PolicyPreview> previewWorkspacePolicy(Authentication authentication, Scope scope,
                                                                           long workspaceVersion, long policyVersion,
                                                                           long tenantPolicyVersion, PolicyRules rules) {
        return policies.previewWorkspacePolicy(authentication, scope, workspaceVersion, policyVersion, tenantPolicyVersion, rules);
    }

    public Mono<CommandReceipt<TenantPolicy>> updateTenantPolicy(Authentication authentication, TenantCommands.UpdateTenantPolicy command) {
        return policies.updateTenantPolicy(authentication, command);
    }

    public Mono<CommandReceipt<WorkspacePolicy>> updateWorkspacePolicy(Authentication authentication, WorkspaceCommands.UpdateWorkspacePolicy command) {
        return policies.updateWorkspacePolicy(authentication, command);
    }

    public Mono<VerifiedScope> verifyScope(Authentication authentication, Scope scope) {
        return writes.verifyScope(authentication, scope);
    }

    public Mono<AccessDecision> check(Authentication authentication, AccessRequest request) {
        return call(authentication, actor -> authorization.check(actor, request));
    }

    public Mono<VerifiedAccess> require(Authentication authentication, AccessRequest request) {
        return call(authentication, actor -> authorization.require(actor, request));
    }

    public Mono<List<AccessDecision>> batchCheck(Authentication authentication, List<AccessRequest> requests) {
        var snapshot = List.copyOf(requests);
        return call(authentication, actor -> authorization.batchCheck(actor, snapshot));
    }

    private <T> Mono<T> call(Authentication authentication, Function<TrustedActor, T> work) {
        return authenticated.call(authentication, work);
    }
}
