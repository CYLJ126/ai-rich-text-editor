package com.arte.app.platform.ai;

import com.arte.ai.application.model.DefaultModelPublicationService;
import com.arte.ai.config.AiProperties;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.model.*;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.mapper.PlatformModelPublicationQueries;
import com.arte.app.platform.persistence.mapper.PlatformModelResourceQueries;
import com.arte.app.service.platform.ModelPublicationStoreServiceImpl;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.workspace.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.time.Clock;

/**
 * 同步模型发布契约的测试装配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 22:07 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(PlatformModelPublicationConfiguration.class)
@ConditionalOnProperty(name = "test.arte.model-publication", havingValue = "true")
public class LegacyModelPublicationConfiguration {

    @Bean
    ModelPublicationStore modelPublicationStore(PlatformModelResourceQueries resources, PlatformModelPublicationQueries mapper,
                                                @Qualifier("platformTransactionRunner") SynchronousTransactionRunner tx, PlatformJson json,
                                                AiProperties properties, ModelManagementProperties management,
                                                ObjectProvider<ModelSharingStore> sharing, ModelResourceStore models) {
        if (!properties.enabled()) {
            throw new IllegalStateException("Personal model publication requires enabled model management and DATABASE AI on the same platform database");
        }
        ModelPublicationStoreServiceImpl store = new ModelPublicationStoreServiceImpl(resources, mapper, tx, json);
        store.sharing(sharing.getIfAvailable(), models);
        return store;
    }

    @Bean
    DefaultModelPublicationService modelPublicationService(ModelResourceStore models, ModelDraftStore drafts, ModelPublicationStore releases,
                                                           ModelConnectionTemplates templates, ReviewedModelPlanSource plans,
                                                           @Qualifier("platformTransactionRunner") SynchronousTransactionRunner tx,
                                                           IdentityProvider identity, TenantStore tenants, WorkspaceStore workspaces,
                                                           TenantMembershipStore tenantMembers, WorkspaceMembershipStore members,
                                                           PreferenceStore preferences, @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                           CommandReceiptStore receipts, SynchronousOutboxStore outbox, AuditSink audit,
                                                           PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock,
                                                           ObjectProvider<ModelGateway> gateway, ObjectProvider<ModelSharingStore> sharing) {
        DefaultModelPublicationService service = new DefaultModelPublicationService(models, drafts, releases, templates,
                plans,
                tx, identity, tenants, workspaces, tenantMembers, members, preferences, authorization, receipts, outbox, audit, ids, clock, gateway::getIfAvailable);
        service.sharing(sharing.getIfAvailable());
        return service;
    }

    @Bean
    ModelPublicationRuntimeAdapter modelPublicationRuntime(ModelPublicationStore releases, ModelResourceStore models,
                                                           DefaultModelPublicationService publications, IdentityProvider identity,
                                                           @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                           @Qualifier("platformWorkspaceClock") Clock clock, ObjectProvider<ModelSelectionSource> selections) {
        ModelPublicationRuntimeAdapter runtime = new ModelPublicationRuntimeAdapter(releases, models, publications, identity, authorization, clock);
        if (selections.getIfAvailable() != null) {
            runtime.selections(selections.getObject());
        }
        return runtime;
    }

}
