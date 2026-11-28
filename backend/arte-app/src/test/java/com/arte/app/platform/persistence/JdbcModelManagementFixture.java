package com.arte.app.platform.persistence;

import com.arte.app.platform.identity.RbacToolPermissionFixture;

import com.arte.ai.api.model.ModelAclMigrationService;
import com.arte.ai.api.model.ModelDraftService;
import com.arte.ai.api.model.ModelResourceService;
import com.arte.ai.api.model.ModelUsagePreparationService;
import com.arte.ai.application.model.DefaultModelDraftService;
import com.arte.ai.application.model.DefaultModelPublicationService;
import com.arte.ai.application.model.DefaultModelResourceService;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.model.ModelAclScopeStore;
import com.arte.ai.spi.model.ModelConnectionTemplates;
import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.ai.spi.model.ModelDraftStore;
import com.arte.ai.spi.model.ModelPublicationStore;
import com.arte.ai.spi.model.ReviewedModelPlanSource;
import com.arte.ai.spi.model.ModelPublicationSource;
import com.arte.ai.spi.model.ModelResourceStore;
import com.arte.ai.spi.model.ModelSharingStore;
import com.arte.app.platform.ai.DatabaseAiControlService;
import com.arte.app.platform.ai.DatabaseModelUsagePreparationService;
import com.arte.app.platform.ai.ModelPublicationRuntimeAdapter;
import com.arte.app.platform.ai.PlatformModelAclMigrationService;
import com.arte.app.platform.ai.R2dbcModelUsagePreparation;
import com.arte.app.platform.ai.WorkspaceAiGovernanceService;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.identity.RbacToolPermissionReader;
import com.arte.app.web.controller.platform.ModelUsagePreparationController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.spi.platform.AuditSink;
import com.arte.core.spi.platform.CommandReceiptStore;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.platform.JdbcOutboxStore;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.workspace.PreferenceStore;
import com.arte.core.spi.workspace.TenantMembershipStore;
import com.arte.core.spi.workspace.TenantStore;
import com.arte.core.spi.workspace.WorkspaceMembershipStore;
import com.arte.core.spi.workspace.WorkspaceStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 为旧 H2 模型管理契约提供 JDBC 夹具，保留已关闭命令的回归覆盖。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 22:54 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
class JdbcModelManagementFixture {
    @Bean
    ModelPublicationSource modelPublicationSource() {
        // 实际模型通过审核方案及验证记录发布，旧认领发布入口保持关闭。
        return (actor, scope, source, revision, binding) -> {
            throw new PlatformException(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED, "model-source");
        };
    }

    @Bean
    ModelResourceService modelResourceService(ModelResourceStore store, ModelPublicationSource publications,
                                              @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx,
                                              IdentityProvider identity, TenantStore tenants, WorkspaceStore workspaces,
                                              TenantMembershipStore tenantMembers, WorkspaceMembershipStore members,
                                              PreferenceStore preferences, @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                              ResourceRegistrationService registration, CommandReceiptStore receipts,
                                              JdbcOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids,
                                              @Qualifier("platformWorkspaceClock") Clock clock, ObjectProvider<ModelSharingStore> sharing,
                                              RbacIdentityProvider identities, @Qualifier("appDataSource") DataSource source) {
        DefaultModelResourceService service = new DefaultModelResourceService(store, publications, tx, identity, tenants,
                workspaces, tenantMembers, members, preferences, authorization, registration, receipts, outbox, audit, ids, clock);
        service.sharing(sharing.getIfAvailable());
        RbacToolPermissionReader permissions = RbacToolPermissionFixture.reader(source);
        service.tenantCreation(actor -> {
            String name = identities.currentSubjectName(actor.principal().subjectId()).orElseThrow(() ->
                    new PlatformException(PlatformErrorCodeEnum.UNAUTHENTICATED, "tenant-model"));
            Set<String> current = permissions.current(name);
            if (!current.contains("tenantModel:create") && !current.contains("aiConfiguration:manage") && !current.contains("admin")) {
                throw new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "tenant-model");
            }
        });
        return service;
    }

    @Bean
    ModelAclMigrationService modelAclMigrationService(ModelAclScopeStore scopes, RbacIdentityProvider identities,
                                                      @Qualifier("appDataSource") DataSource source,
                                                      @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx,
                                                      @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                      TenantStore tenants, WorkspaceStore workspaces, TenantMembershipStore tenantMembers,
                                                      WorkspaceMembershipStore members, PreferenceStore preferences) {
        return new PlatformModelAclMigrationService(scopes, identities, RbacToolPermissionFixture.reader(source),
                tx, authorization, tenants, workspaces, tenantMembers, members, preferences);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-model-management", name = "enabled", havingValue = "true")
    ModelDraftService modelDraftService(ModelResourceStore models, ModelDraftStore store, ObjectProvider<ModelPublicationStore> publications, ModelConnectionTemplates templates,
                                        ModelCredentialCipher cipher, ReviewedModelPlanSource plans, ObjectProvider<ModelGateway> gateway, @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx,
                                        IdentityProvider identity, TenantStore tenants, WorkspaceStore workspaces, TenantMembershipStore tenantMembers,
                                        WorkspaceMembershipStore members, PreferenceStore preferences, @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                        CommandReceiptStore receipts, JdbcOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        return new DefaultModelDraftService(models, store, publications::getIfAvailable, templates, cipher, plans, gateway::getIfAvailable, tx, identity, tenants, workspaces, tenantMembers,
                members, preferences, authorization, receipts, outbox, audit, ids, clock);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-model-publication", name = "enabled", havingValue = "true")
    DatabaseModelUsagePreparationService modelUsagePreparationService(DatabaseAiControlService control, WorkspaceAiGovernanceService governance,
            DefaultModelPublicationService publications, ModelPublicationRuntimeAdapter runtime, ModelPublicationStore releases, ModelResourceStore models,
            @Qualifier("platformAuthorizationService") AuthorizationService authorization,
            @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions, IdentityProvider identity, CommandReceiptStore receipts,
            JdbcOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        return new DatabaseModelUsagePreparationService(control, governance, publications, runtime, releases, models,
                authorization, transactions, identity, receipts, outbox, audit, ids, clock);
    }

    static ModelUsagePreparationController usageController(PlatformAuthenticatedExecutor executor, ModelUsagePreparationService preparation) {
        var service = mock(R2dbcModelUsagePreparation.class);
        when(service.status(any(), any(), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                preparation.status(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3))));
        when(service.checks(any(), any(), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                preparation.checks(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3))));
        when(service.prepare(any(), any(), any(), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                preparation.prepare(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4))));
        return new ModelUsagePreparationController(service);
    }
}
