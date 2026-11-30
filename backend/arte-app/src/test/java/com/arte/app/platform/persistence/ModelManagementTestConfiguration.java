package com.arte.app.platform.persistence;

import com.arte.ai.api.model.*;
import com.arte.ai.application.model.DefaultModelDraftService;
import com.arte.ai.application.model.DefaultModelPublicationService;
import com.arte.ai.application.model.DefaultModelResourceService;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.model.*;
import com.arte.app.platform.ai.*;
import com.arte.app.platform.fixture.FixtureDatabase;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.identity.RbacToolPermissionFixture;
import com.arte.app.platform.identity.RbacToolPermissionReader;
import com.arte.app.web.controller.platform.ModelPublicationController;
import com.arte.app.web.controller.platform.ModelUsagePreparationController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.workspace.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.time.Clock;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 为旧 H2 模型管理契约提供 R2DBC 夹具，保留已关闭命令的回归覆盖。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 22:54 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
class ModelManagementTestConfiguration {
    @Bean
    ModelPublicationSource modelPublicationSource() {
        // 实际模型通过审核方案及验证记录发布，旧认领发布入口保持关闭。
        return (actor, scope, source, revision, binding) -> {
            throw new PlatformException(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED, "model-source");
        };
    }

    @Bean
    ModelResourceService modelResourceService(ModelResourceStore store, ModelPublicationSource publications,
                                              @Qualifier("platformTransactionRunner") SynchronousTransactionRunner tx,
                                              IdentityProvider identity, TenantStore tenants, WorkspaceStore workspaces,
                                              TenantMembershipStore tenantMembers, WorkspaceMembershipStore members,
                                              PreferenceStore preferences, @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                              ResourceRegistrationService registration, CommandReceiptStore receipts,
                                              SynchronousOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids,
                                              @Qualifier("platformWorkspaceClock") Clock clock, ObjectProvider<ModelSharingStore> sharing,
                                              RbacIdentityProvider identities, @Qualifier("platformFixtureDatabase") FixtureDatabase source) {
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
                                                      @Qualifier("platformFixtureDatabase") FixtureDatabase source,
                                                      @Qualifier("platformTransactionRunner") SynchronousTransactionRunner tx,
                                                      @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                      TenantStore tenants, WorkspaceStore workspaces, TenantMembershipStore tenantMembers,
                                                      WorkspaceMembershipStore members, PreferenceStore preferences) {
        return new PlatformModelAclMigrationService(scopes, identities, RbacToolPermissionFixture.reader(source),
                tx, authorization, tenants, workspaces, tenantMembers, members, preferences);
    }

    @Bean
    @ConditionalOnProperty(name = "test.arte.model-management", havingValue = "true")
    ModelDraftService modelDraftService(ModelResourceStore models, ModelDraftStore store, ObjectProvider<ModelPublicationStore> publications, ModelConnectionTemplates templates,
                                        ModelCredentialCipher cipher, ReviewedModelPlanSource plans, ObjectProvider<ModelGateway> gateway, @Qualifier("platformTransactionRunner") SynchronousTransactionRunner tx,
                                        IdentityProvider identity, TenantStore tenants, WorkspaceStore workspaces, TenantMembershipStore tenantMembers,
                                        WorkspaceMembershipStore members, PreferenceStore preferences, @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                        CommandReceiptStore receipts, SynchronousOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        return new DefaultModelDraftService(models, store, publications::getIfAvailable, templates, cipher, plans, gateway::getIfAvailable, tx, identity, tenants, workspaces, tenantMembers,
                members, preferences, authorization, receipts, outbox, audit, ids, clock);
    }

    @Bean
    @ConditionalOnProperty(name = "test.arte.model-publication", havingValue = "true")
    DatabaseModelUsagePreparationService modelUsagePreparationService(DatabaseAiControlService control, WorkspaceAiGovernanceService governance,
            DefaultModelPublicationService publications, ModelPublicationRuntimeAdapter runtime, ModelPublicationStore releases, ModelResourceStore models,
            @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                                      @Qualifier("platformTransactionRunner") SynchronousTransactionRunner transactions, IdentityProvider identity, CommandReceiptStore receipts,
                                                                      SynchronousOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        return new DatabaseModelUsagePreparationService(control, governance, publications, runtime, releases, models,
                authorization, transactions, identity, receipts, outbox, audit, ids, clock);
    }

    static ModelPublicationController publicationController(PlatformAuthenticatedExecutor executor, ModelPublicationService publications) {
        var publisher = mock(R2dbcModelPublicationCommands.class);
        when(publisher.publish(any(), any())).thenAnswer(call -> {
            R2dbcModelPublicationCommands.Publish command = call.getArgument(1);
            return executor.call(call.getArgument(0), actor -> publications.publish(actor, command.meta(), command.scope(),
                    command.resource(), command.expectedVersion(), command.draftVersion(), command.credentialVersion(),
                    command.validationId(), command.plan(), command.catalogRevision()));
        });
        var models = mock(R2dbcModelAclOperations.class);
        when(models.publicationStatus(any(), any(), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0),
                actor -> publications.status(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3))));
        return new ModelPublicationController(models, publisher);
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
