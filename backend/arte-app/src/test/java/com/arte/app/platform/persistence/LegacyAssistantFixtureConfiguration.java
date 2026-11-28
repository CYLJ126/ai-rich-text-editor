package com.arte.app.platform.persistence;

import com.arte.ai.api.control.AssistantManager;
import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.assistant.DefaultAssistantManager;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.context.TextContextService;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.config.AiProperties;
import com.arte.ai.persistence.mybatis.MybatisExecutionPersistence;
import com.arte.ai.persistence.mybatis.MybatisPayloadPersistence;
import com.arte.ai.spi.assistant.AssistantStore;
import com.arte.ai.spi.assistant.AssistantTrialVerifier;
import com.arte.app.platform.assistant.AssistantAccessAdapter;
import com.arte.app.platform.assistant.AssistantTrialService;
import com.arte.app.platform.assistant.JdbcAssistantTrialFixture;
import com.arte.app.platform.assistant.PlatformAssistantExecutionAccess;
import com.arte.app.platform.assistant.R2dbcAssistantTrialStore;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.workspace.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.time.Clock;

/**
 * 助手旧版管理及执行的 H2 对照装配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 19:55 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte", name = {"ai.enabled", "ai-assistant.enabled", "platform.identity.enabled",
        "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
class LegacyAssistantFixtureConfiguration {

    @Bean
    JdbcAssistantStore assistantStore(@Qualifier("appDataSource") DataSource source,
                                  @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx, PlatformJson json) {
        return new JdbcAssistantStore(source, tx, json);
    }

    @Bean
    AssistantAccessAdapter assistantAccessAdapter(AssistantStore store) {
        return new AssistantAccessAdapter(store);
    }

    @Bean
    AssistantManager assistantManager(AssistantStore store, @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx,
                                      @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                      ResourceRegistrationService registration, IdentityProvider identity,
                                      TenantStore tenants, WorkspaceStore workspaces, TenantMembershipStore tenantMembers,
                                      WorkspaceMembershipStore members, PreferenceStore preferences, CommandReceiptStore receipts,
                                      JdbcOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids,
                                      @Qualifier("platformWorkspaceClock") Clock clock, ObjectProvider<AssistantTrialVerifier> trials) {
        var locks = new WorkspaceGovernanceLocks(tx, tenants, workspaces, tenantMembers, members, preferences);
        return new DefaultAssistantManager(store, tx, locks, authorization, registration, identity, receipts,
                outbox, audit, ids, clock, trials.getIfAvailable());
    }

    @Bean
    PlatformAssistantExecutionAccess assistantExecutionAccess(JdbcAssistantStore store,
                                                              @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx,
                                                              @Qualifier("platformAuthorizationService") AuthorizationService authorization, IdentityProvider identity,
                                                              TenantStore tenants, WorkspaceStore workspaces, TenantMembershipStore tenantMembers, WorkspaceMembershipStore members,
                                                              PreferenceStore preferences, PlatformPersistenceExecutor executor, ObjectProvider<MybatisPayloadPersistence> payloads,
                                                              ObjectProvider<MybatisExecutionPersistence> executions, @Qualifier("platformWorkspaceClock") Clock clock,
                                                              ObjectProvider<R2dbcAssistantTrialStore> reactive) {
        var locks = new WorkspaceGovernanceLocks(tx, tenants, workspaces, tenantMembers, members, preferences);
        return new PlatformAssistantExecutionAccess(store, tx, locks, authorization, identity, executor, payloads, executions, clock, reactive);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-execution", name = "enabled", havingValue = "true")
    AssistantTrialService assistantTrialService(ObjectProvider<JdbcAssistantStore> store, ObjectProvider<PlatformAssistantExecutionAccess> access,
                                                ObjectProvider<PlatformPersistenceExecutor> executor, ObjectProvider<MybatisPayloadPersistence> payloads,
                                                ObjectProvider<MybatisExecutionPersistence> executions,
                                                TextContextService contexts, BindingManager bindings, InvocationCoordinator coordinator,
                                                AdmissionAuthorization admissionAuthorization,
                                                AiProperties properties, AiExecutionProperties execution) {
        return JdbcAssistantTrialFixture.service(store.getObject(), access.getObject(), executor.getObject(), payloads.getObject(),
                executions.getObject(), contexts, bindings, coordinator, admissionAuthorization, properties, execution);
    }
}
