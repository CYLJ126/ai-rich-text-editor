package com.arte.app.platform.persistence;

import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.identity.RbacToolPermissionReader;
import com.arte.app.platform.workspace.PlatformWorkspaceConfiguration;
import com.arte.app.platform.workspace.PlatformWorkspaceProperties;
import com.arte.app.platform.workspace.TenantGovernanceProperties;
import com.arte.core.api.workspace.*;
import com.arte.core.application.access.DefaultAuthorizationService;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.platform.CurrentPrincipalResolver;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.workspace.DefaultWorkspacePolicies;
import com.arte.core.application.workspace.DefaultWorkspaceServices;
import com.arte.core.application.workspace.WorkspaceAccessSupport;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.application.workspace.WorkspaceMutationEffects;
import com.arte.core.spi.access.DomainAccessConditionProvider;
import com.arte.core.spi.access.ResourceDescriptorProvider;
import com.arte.core.spi.access.ResourceGrantStore;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.workspace.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.List;

/**
 * 旧同步空间业务的 H2 对照装配，保留原有存储与权限回归用例。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 16:47 ✾
 */
@Configuration(proxyBeanMethods = false)
class LegacyWorkspaceFixtureConfiguration {
    @Bean
    DefaultResourceAccessService platformResourceAccessService(ResourceGrantStore grants,
            List<ResourceDescriptorProvider> descriptors, List<DomainAccessConditionProvider> conditions,
            WorkspaceAccessSupport access, DefaultAuthorizationService authorization, WorkspaceGovernanceLocks locks,
            @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions, TenantStore tenants, WorkspaceStore workspaces,
            IdentityProvider identity, CommandReceiptStore receipts, JdbcOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids,
            @Qualifier("platformWorkspaceClock") Clock clock) {
        var commands = new DefaultCommandExecutor(transactions, new CurrentPrincipalResolver(identity), receipts, ids, clock);
        var effects = new WorkspaceMutationEffects(outbox, audit, ids, clock);
        return new DefaultResourceAccessService(grants, descriptors, conditions, access, authorization, locks, commands, effects,
                transactions, tenants, workspaces, identity, ids, clock);
    }

    @Bean
    DefaultWorkspaceServices platformWorkspaceServices(IdentityProvider identity,
                                                       @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions,
                                                       TenantStore tenants, WorkspaceStore workspaces, TenantMembershipStore tenantMembers,
                                                       WorkspaceMembershipStore workspaceMembers, PolicyStore policies, PreferenceStore preferences,
                                                       CommandReceiptStore receipts, JdbcOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids,
                                                       @Qualifier("platformWorkspaceClock") Clock clock,
                                                       @Qualifier("platformWorkspacePolicies") DefaultWorkspacePolicies defaults,
                                                       WorkspaceAccessFactsStore facts, java.util.List<WorkspaceProvisioningParticipant> provisioning,
                                                       PlatformWorkspaceProperties properties,
                                                       com.arte.core.spi.access.ResourceGrantStore grants,
                                                       java.util.List<com.arte.core.spi.access.ResourceDescriptorProvider> descriptors,
                                                       java.util.List<com.arte.core.spi.access.DomainAccessConditionProvider> conditions,
                                                       TenantGovernanceProperties tenantGovernance, PlatformJson json,
                                                       RbacIdentityProvider identities, @Qualifier("appDataSource") DataSource dataSource,
                                                       ObjectProvider<TenantInvitationStore> tenantInvitations,
                                                       ObjectProvider<InvitationStore> spaceInvitations) {
        RbacToolPermissionReader permissions = new RbacToolPermissionReader(dataSource);
        TenantUpdatePolicy update = (actor, tenantId, current) -> {
            String subject = actor.principal().subjectId();
            return (current ? identities.currentSubjectName(subject) : identities.subjectName(subject))
                    .map(name -> (current ? permissions.current(name) : permissions.snapshot(name)).contains("EnvironmentTenants:update"))
                    .orElse(false);
        };
        TenantProvisioningPolicy create = actor -> tenantGovernance.organizationCreationEnabled()
                && identities.currentSubjectName(actor.principal().subjectId())
                .map(name -> permissions.current(name).contains("EnvironmentTenants:create")).orElse(false);
        var template = PlatformWorkspaceConfiguration.organizationTemplate(tenantGovernance, json);
        return new DefaultWorkspaceServices(identity, transactions, tenants, workspaces, tenantMembers,
                workspaceMembers, policies, preferences, receipts, outbox, audit, ids, clock, defaults, facts, provisioning,
                properties.directory().budget(), System::nanoTime, grants, descriptors, conditions, update, create, () -> template,
                tenantInvitations.getIfAvailable(), spaceInvitations.getIfAvailable());
    }

    @Bean
    PersonalWorkspaceService personalWorkspaceService(DefaultWorkspaceServices services) {
        return services.personal();
    }

    @Bean
    WorkspaceService workspaceService(DefaultWorkspaceServices services) {
        return services.workspaces();
    }

    @Bean
    WorkspacePreferenceService workspacePreferenceService(DefaultWorkspaceServices services) {
        return services.preferences();
    }

    @Bean
    WorkspacePolicyService workspacePolicyService(DefaultWorkspaceServices services) {
        return services.policies();
    }

    @Bean
    ScopeResolver workspaceScopeResolver(DefaultWorkspaceServices services) {
        return services.scopes();
    }

    @Bean
    TenantQueryService tenantQueryService(DefaultWorkspaceServices services) {
        return services.tenantQueries();
    }

    @Bean
    TenantGovernanceService tenantGovernanceService(DefaultWorkspaceServices services) {
        return services.tenantGovernance();
    }
}
