package com.arte.app.platform.persistence;

import com.arte.ai.application.model.DefaultModelSharingService;
import com.arte.ai.spi.model.ModelDraftStore;
import com.arte.ai.spi.model.ModelResourceStore;
import com.arte.ai.spi.model.ModelSharingStore;
import com.arte.app.platform.ai.R2dbcModelAclOperations;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.web.controller.platform.ModelSharingController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.workspace.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.core.Authentication;

import java.time.Clock;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 保留 H2 模型共享契约用例使用的同步存储和 HTTP 测试适配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 22:14 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "test.arte.model-sharing", havingValue = "true")
class ModelSharingTestConfiguration {
    @Bean
    DefaultModelSharingService modelSharingService(ModelResourceStore models, ModelDraftStore drafts, ModelSharingStore store,
                                                   @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                   @Qualifier("platformTransactionRunner") SynchronousTransactionRunner tx,
                                                   IdentityProvider identity, TenantStore tenants, WorkspaceStore workspaces,
                                                   TenantMembershipStore tenantMembers, WorkspaceMembershipStore members,
                                                   PreferenceStore preferences, CommandReceiptStore receipts, SynchronousOutboxStore outbox,
                                                   AuditSink audit, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        return new DefaultModelSharingService(models, drafts, store, authorization, tx, identity, tenants, workspaces, tenantMembers,
                members, preferences, receipts, outbox, audit, ids, clock);
    }

    static ModelSharingController controller(PlatformAuthenticatedExecutor executor, DefaultModelSharingService service) {
        var modelAcl = mock(R2dbcModelAclOperations.class);
        when(modelAcl.sharingMembers(nullable(Authentication.class), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0),
                actor -> service.members(actor, call.getArgument(1), call.getArgument(2)).map(member ->
                        new R2dbcModelAclOperations.SharingMember(member.subjectId(), null, member.role(), member.state()))));
        when(modelAcl.managedSharing(nullable(Authentication.class), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0),
                actor -> new R2dbcModelAclOperations.ManagedSharing(service.get(actor, call.getArgument(1), call.getArgument(2)),
                        service.credential(actor, call.getArgument(1), call.getArgument(2)),
                        service.mayManageScopes(actor, call.getArgument(1), call.getArgument(2)), true)));
        when(modelAcl.updateUseScopes(nullable(Authentication.class), any(), any(), any(), anyLong(), any())).thenAnswer(call ->
                executor.call(call.getArgument(0), actor -> service.scopes(actor, call.getArgument(1), call.getArgument(2),
                        call.getArgument(3), call.getArgument(4), call.getArgument(5))));
        when(modelAcl.updateCredentialConsumers(nullable(Authentication.class), any(), any(), any(), anyLong(), anyLong(), any())).thenAnswer(call ->
                executor.call(call.getArgument(0), actor -> service.consumers(actor, call.getArgument(1), call.getArgument(2),
                        call.getArgument(3), call.getArgument(4), call.getArgument(5), call.getArgument(6))));
        return new ModelSharingController(modelAcl);
    }
}
