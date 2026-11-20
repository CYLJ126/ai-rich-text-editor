package com.arte.app.platform.workspace;

import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.workspace.TenantBrowseQuery;
import com.arte.core.pojo.workspace.TenantCommands;
import com.arte.core.pojo.workspace.TenantDirectoryViews;
import com.arte.core.pojo.workspace.WorkspaceViews;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

/**
 * 调用响应式租户治理事务与目录查询。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/05 13:11 ✾
 */
public final class ReactiveTenantQueries {

    private final TenantDirectoryBrowser browser;
    private final R2dbcTenantGovernanceService governance;

    public ReactiveTenantQueries(TenantDirectoryBrowser browser, R2dbcTenantGovernanceService governance) {
        this.browser = browser;
        this.governance = governance;
    }

    public Mono<TenantDirectoryBrowser.Page> browse(Authentication authentication, String token, TenantBrowseQuery query) {
        return browser.browse(authentication, token, query);
    }

    public Mono<TenantDirectoryViews.Detail> detail(Authentication authentication, String tenantId) {
        return governance.detail(authentication, tenantId);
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
