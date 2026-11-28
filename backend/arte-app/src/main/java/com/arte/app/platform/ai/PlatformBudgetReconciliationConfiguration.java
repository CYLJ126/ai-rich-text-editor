package com.arte.app.platform.ai;

import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.identity.RbacToolPermissionReader;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.spi.access.ResourceGrantStore;
import com.arte.core.spi.platform.AuditSink;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.spi.workspace.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.time.Clock;

/**
 * 具体账户核对的公共边界装配
 * <p>
 * 不在启动时补授角色、读账本或修改权限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/08 17:30 ✾
 */
@ConditionalOnProperty(prefix = "arte", name = {"ai.enabled", "platform.identity.enabled", "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
public class PlatformBudgetReconciliationConfiguration {

    @Bean
    PlatformBudgetAccountAccess budgetAccountAccess(@Qualifier("appDataSource") DataSource source, RbacIdentityProvider identities,
                                                    RbacToolPermissionReader.Factory permissionReaders,
                                                    @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions,
                                                    TenantStore tenants, WorkspaceStore workspaces, TenantMembershipStore tenantMembers, WorkspaceMembershipStore members,
                                                    PreferenceStore preferences, @Qualifier("platformAuthorizationService") ObjectProvider<AuthorizationService> authorization,
                                                    ResourceGrantStore grants, AuditSink audit, @Qualifier("aiClock") Clock clock,
                                                    @Qualifier("aiPersistenceScheduler") Scheduler scheduler, com.arte.ai.config.AiProperties properties) {
        if (!"appDataSource".equals(properties.dataSourceBean()))
            throw new IllegalStateException("Budget reconciliation requires the same appDataSource transaction");
        return new PlatformBudgetAccountAccess(source, identities, permissionReaders.create(source), transactions,
                new WorkspaceGovernanceLocks(transactions, tenants, workspaces, tenantMembers, members, preferences),
                authorization, grants, audit, clock, scheduler);
    }
}
