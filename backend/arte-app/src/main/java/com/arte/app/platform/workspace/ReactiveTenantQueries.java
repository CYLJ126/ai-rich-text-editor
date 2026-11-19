package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.persistence.PlatformPersistenceExecutor;
import com.arte.core.api.workspace.TenantQueryService;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.workspace.TenantBrowseQuery;
import com.arte.core.pojo.workspace.TenantCommands;
import com.arte.core.pojo.workspace.TenantDirectoryViews;
import com.arte.core.pojo.workspace.WorkspaceViews;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.function.Function;

/**
 * 调用响应式租户治理事务，并为待迁移的租户目录查询适配可信会话。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/05 13:11 ✾
 */
public final class ReactiveTenantQueries {

    private final PlatformAuthenticatedExecutor authenticated;
    private final TenantQueryService tenants;
    private final TenantDirectoryBrowser browser;
    private final R2dbcTenantGovernanceService governance;

    public ReactiveTenantQueries(RbacIdentityProvider identities, PlatformPersistenceExecutor executor,
                                 TenantQueryService tenants, TenantDirectoryBrowser browser, R2dbcTenantGovernanceService governance) {
        this.authenticated = new PlatformAuthenticatedExecutor(identities, executor);
        this.tenants = tenants;
        this.browser = browser;
        this.governance = governance;
    }

    public Mono<TenantDirectoryBrowser.Page> browse(Authentication authentication, String token, TenantBrowseQuery query) {
        return authenticated.call(authentication, Function.identity()).flatMap(actor -> browser.browse(actor, token, query));
    }

    public Mono<TenantDirectoryViews.Detail> detail(Authentication authentication, String tenantId) {
        return authenticated.call(authentication, actor -> tenants.getTenant(actor, tenantId));
    }

    public Mono<CommandReceipt<WorkspaceViews.TenantView>> createOrganization(Authentication authentication,
                                                                              TenantCommands.CreateOrganization command) {
        return governance.create(authentication, command);
    }

    public Mono<CommandReceipt<WorkspaceViews.TenantView>> updateTenant(Authentication authentication, TenantCommands.UpdateTenant command) {
        return governance.update(authentication, command);
    }

    public Mono<TenantDirectoryViews.CreationOptions> creationOptions(Authentication authentication) {
        return governance.creationOptions(authentication);
    }
}
