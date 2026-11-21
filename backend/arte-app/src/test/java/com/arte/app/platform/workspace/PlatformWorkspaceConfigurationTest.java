package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.persistence.PlatformPersistenceExecutor;
import com.arte.app.web.controller.platform.MembershipGovernanceController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.workspace.*;
import com.arte.core.application.workspace.DefaultWorkspaceServices;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.workspace.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

class PlatformWorkspaceConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PlatformWorkspaceConfiguration.class, MembershipGovernanceController.class);

    @Test
    void disabledDoesNotRequireIdentityDatabaseRedisOrRegisterServices() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBeansOfType(WorkspaceService.class).isEmpty());
            assertTrue(context.getBeansOfType(TenantQueryService.class).isEmpty());
            assertTrue(context.getBeansOfType(ReactiveTenantQueries.class).isEmpty());
            assertTrue(context.getBeansOfType(ReactiveWorkspaceOperations.class).isEmpty());
            assertTrue(context.getBeansOfType(MembershipGovernanceController.class).isEmpty());
        });
    }

    @Test
    void incompletePrerequisitesFailExplicitly() {
        runner.withPropertyValues("arte.platform.workspace.enabled=true").run(context -> {
            assertNotNull(context.getStartupFailure());
            assertTrue(root(context.getStartupFailure()).getMessage().contains("arte.platform.identity.enabled=true"));
        });
    }

    @Test
    void enabledUsesReactiveWorkspaceOperationsWithoutSynchronousWorkspaceServices() {
        dependencies().withPropertyValues("arte.platform.workspace.enabled=true",
                        "arte.platform.identity.enabled=true", "arte.platform.persistence.enabled=true")
                .withBean("legacyAuthorizationService", com.arte.app.api.rbac.AuthorizationService.class,
                        () -> mock(com.arte.app.api.rbac.AuthorizationService.class))
                .withBean("legacyClock", Clock.class, Clock::systemDefaultZone)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBeansOfType(com.arte.core.api.access.ResourceAccessService.class).isEmpty());
                    assertTrue(context.getBeansOfType(com.arte.core.api.access.ResourceRegistrationService.class).isEmpty());
                    assertTrue(context.getBeansOfType(DefaultWorkspaceServices.class).isEmpty());
                    assertTrue(context.getBeansOfType(PersonalWorkspaceService.class).isEmpty());
                    assertTrue(context.getBeansOfType(WorkspaceService.class).isEmpty());
                    assertTrue(context.getBeansOfType(TenantQueryService.class).isEmpty());
                    assertTrue(context.getBeansOfType(TenantGovernanceService.class).isEmpty());
                    assertEquals(1, context.getBeansOfType(ReactiveTenantQueries.class).size());
                    assertTrue(context.getBeansOfType(com.arte.core.spi.workspace.InvitationStore.class).isEmpty());
                    assertTrue(context.getBeansOfType(com.arte.core.spi.workspace.TenantInvitationStore.class).isEmpty());
                    assertEquals(1, context.getBeansOfType(MembershipGovernanceController.class).size());
                    assertTrue(context.getBeansOfType(WorkspacePreferenceService.class).isEmpty());
                    assertTrue(context.getBeansOfType(WorkspacePolicyService.class).isEmpty());
                    assertTrue(context.getBeansOfType(ScopeResolver.class).isEmpty());
                    assertEquals(1, context.getBeansOfType(AuthorizationService.class).size());
                    assertEquals(1, context.getBeansOfType(WorkspaceWriteGuard.class).size());
                    assertTrue(context.getBeansOfType(com.arte.core.api.platform.CommandReceiptQueryService.class).isEmpty());
                    assertEquals(1, context.getBeansOfType(ReactiveWorkspaceOperations.class).size());
                    assertEquals(java.time.ZoneOffset.UTC, context.getBean("platformWorkspaceClock", Clock.class).getZone());
                    assertEquals(1, context.getBeansOfType(com.arte.app.api.rbac.AuthorizationService.class).size());
                    assertTrue(context.getBeansOfType(org.springframework.transaction.PlatformTransactionManager.class).isEmpty());
                    assertTrue(context.getBeansOfType(WorkspaceLifecycleService.class).isEmpty());
                    assertEquals(1, context.getBeansOfType(R2dbcWorkspaceClosureService.class).size());
                });
    }

    @Test
    void removedPolicyConfigurationAndUnknownPropertiesFailStartup() {
        for (String invalid : java.util.List.of("personal-policy.creation-types=article", "unknown-property=true")) {
            dependencies().withPropertyValues("arte.platform.workspace.enabled=true",
                    "arte.platform.identity.enabled=true", "arte.platform.persistence.enabled=true",
                    "arte.platform.workspace." + invalid).run(context -> assertNotNull(context.getStartupFailure()));
        }
    }

    private ApplicationContextRunner dependencies() {
        return runner.withBean(RbacIdentityProvider.class, () -> mock(RbacIdentityProvider.class))
                .withBean(R2dbcTenantGovernanceService.class, () -> mock(R2dbcTenantGovernanceService.class))
                .withBean(R2dbcWorkspaceDirectoryService.class, () -> mock(R2dbcWorkspaceDirectoryService.class))
                .withBean(R2dbcWorkspaceWriteService.class, () -> mock(R2dbcWorkspaceWriteService.class))
                .withBean(R2dbcWorkspaceClosureService.class, () -> mock(R2dbcWorkspaceClosureService.class))
                .withBean(R2dbcMembershipAcceptanceService.class, () -> mock(R2dbcMembershipAcceptanceService.class))
                .withBean(R2dbcMembershipManagementService.class, () -> mock(R2dbcMembershipManagementService.class))
                .withBean(R2dbcPersonalWorkspaceService.class, () -> mock(R2dbcPersonalWorkspaceService.class))
                .withBean(R2dbcWorkspacePolicyService.class, () -> mock(R2dbcWorkspacePolicyService.class))
                .withBean(com.arte.app.platform.persistence.PlatformJson.class, com.arte.app.platform.persistence.PlatformJson::new)
                .withBean("appDataSource", javax.sql.DataSource.class, () -> mock(javax.sql.DataSource.class, RETURNS_DEEP_STUBS))
                .withBean("platformTransactionRunner", JdbcTransactionRunner.class, () -> mock(JdbcTransactionRunner.class))
                .withBean(com.arte.core.spi.access.ResourceGrantStore.class, () -> mock(com.arte.core.spi.access.ResourceGrantStore.class))
                .withBean(TenantStore.class, () -> mock(TenantStore.class))
                .withBean(WorkspaceStore.class, () -> mock(WorkspaceStore.class))
                .withBean(TenantMembershipStore.class, () -> mock(TenantMembershipStore.class))
                .withBean(WorkspaceMembershipStore.class, () -> mock(WorkspaceMembershipStore.class))
                .withBean(PersonalTenantPolicyTemplateStore.class, () -> mock(PersonalTenantPolicyTemplateStore.class))
                .withBean(PolicyStore.class, () -> mock(PolicyStore.class))
                .withBean(PreferenceStore.class, () -> mock(PreferenceStore.class))
                .withBean(CommandReceiptStore.class, () -> mock(CommandReceiptStore.class))
                .withBean(JdbcOutboxStore.class, () -> mock(JdbcOutboxStore.class))
                .withBean(AuditSink.class, () -> mock(AuditSink.class))
                .withBean(PlatformIdGenerator.class, () -> () -> java.util.UUID.randomUUID().toString())
                .withBean(WorkspaceAccessFactsStore.class, () -> mock(WorkspaceAccessFactsStore.class))
                .withBean(PlatformPersistenceExecutor.class, () -> mock(PlatformPersistenceExecutor.class))
                .withBean(com.arte.app.platform.persistence.WorkspaceCursorStore.class,
                        () -> mock(com.arte.app.platform.persistence.WorkspaceCursorStore.class));
    }

    @Test
    void directoryBudgetsBindAndInvalidLimitsFailAtStartup() {
        dependencies().withPropertyValues("arte.platform.workspace.enabled=true", "arte.platform.identity.enabled=true",
                "arte.platform.persistence.enabled=true", "arte.platform.workspace.directory.max-candidates=40",
                "arte.platform.workspace.directory.batch-size=10", "arte.platform.workspace.directory.max-batches=4",
                "arte.platform.workspace.directory.max-work-time=100ms").run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(40, context.getBean(PlatformWorkspaceProperties.class).directory().budget().maxCandidates());
        });
        dependencies().withPropertyValues("arte.platform.workspace.enabled=true", "arte.platform.identity.enabled=true",
                        "arte.platform.persistence.enabled=true", "arte.platform.workspace.directory.max-candidates=0")
                .run(context -> assertNotNull(context.getStartupFailure()));
    }

    private Throwable root(Throwable failure) {
        while (failure.getCause() != null) failure = failure.getCause();
        return failure;
    }
}
