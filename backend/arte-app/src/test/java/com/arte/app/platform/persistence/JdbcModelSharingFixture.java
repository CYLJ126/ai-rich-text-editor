package com.arte.app.platform.persistence;

import com.arte.ainew.application.model.DefaultModelSharingService;
import com.arte.ainew.spi.model.ModelDraftStore;
import com.arte.ainew.spi.model.ModelResourceStore;
import com.arte.ainew.spi.model.ModelSharingStore;
import com.arte.app.platform.ai.R2dbcModelAclOperations;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.web.controller.platform.ModelSharingController;
import com.arte.core.api.access.AuthorizationService;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.core.Authentication;

import java.time.Clock;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 保留 H2 模型共享契约用例使用的同步存储和 HTTP 测试适配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 22:14 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.ai-new-model-sharing", name = "enabled", havingValue = "true")
class JdbcModelSharingFixture {
    @Bean
    DefaultModelSharingService modelSharingService(ModelResourceStore models, ModelDraftStore drafts, ModelSharingStore store,
                                                   @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                   @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx,
                                                   IdentityProvider identity, TenantStore tenants, WorkspaceStore workspaces,
                                                   TenantMembershipStore tenantMembers, WorkspaceMembershipStore members,
                                                   PreferenceStore preferences, CommandReceiptStore receipts, JdbcOutboxStore outbox,
                                                   AuditSink audit, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        return new DefaultModelSharingService(models, drafts, store, authorization, tx, identity, tenants, workspaces, tenantMembers,
                members, preferences, receipts, outbox, audit, ids, clock);
    }

    static ModelSharingController controller(PlatformAuthenticatedExecutor executor, DefaultModelSharingService service) {
        var modelAcl = mock(R2dbcModelAclOperations.class);
        when(modelAcl.sharingMembers(nullable(Authentication.class), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0),
                actor -> service.members(actor, call.getArgument(1), call.getArgument(2))));
        when(modelAcl.managedSharing(nullable(Authentication.class), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0),
                actor -> new R2dbcModelAclOperations.ManagedSharing(service.get(actor, call.getArgument(1), call.getArgument(2)),
                        service.credential(actor, call.getArgument(1), call.getArgument(2)),
                        service.mayManageScopes(actor, call.getArgument(1), call.getArgument(2)))));
        when(modelAcl.updateUseScopes(nullable(Authentication.class), any(), any(), any(), anyLong(), any())).thenAnswer(call ->
                executor.call(call.getArgument(0), actor -> service.scopes(actor, call.getArgument(1), call.getArgument(2),
                        call.getArgument(3), call.getArgument(4), call.getArgument(5))));
        when(modelAcl.updateCredentialConsumers(nullable(Authentication.class), any(), any(), any(), anyLong(), anyLong(), any())).thenAnswer(call ->
                executor.call(call.getArgument(0), actor -> service.consumers(actor, call.getArgument(1), call.getArgument(2),
                        call.getArgument(3), call.getArgument(4), call.getArgument(5), call.getArgument(6))));
        return new ModelSharingController(modelAcl);
    }
}
