package com.arte.app.platform.persistence;

import com.arte.app.platform.ai.PlatformModelDraftConfiguration;
import com.arte.app.platform.ai.R2dbcModelAclOperations;
import com.arte.app.platform.ai.R2dbcModelValidationService;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.workspace.R2dbcWorkspaceDefaultScopeStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceDisplayAccess;
import com.arte.app.web.controller.platform.ModelDraftController;
import com.arte.app.web.controller.platform.ModelResourceController;
import com.arte.app.web.controller.platform.ResourceAccessController;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.io.IOException;
import java.time.Clock;
import java.util.Base64;
import java.util.UUID;

final class R2dbcModelTestFixture {

    private R2dbcModelTestFixture() {
    }

    static void install(R2dbcPlatformTestFixture fixture) throws IOException {
        fixture.installSchema(AppSchemaSql.RESOURCE_ACL, AppSchemaSql.MODEL_RESOURCE, AppSchemaSql.MODEL_ACL_SCOPE,
                AppSchemaSql.MODEL_DRAFT, AppSchemaSql.MODEL_SHARING);
    }

    static ApplicationContextRunner context(R2dbcPlatformTestFixture fixture) {
        return new ApplicationContextRunner().withUserConfiguration(TransactionAdvice.class, PlatformModelDraftConfiguration.class,
                        R2dbcWorkspaceDefaultScopeStore.class, R2dbcWorkspaceDisplayAccess.class,
                        R2dbcModelAclOperations.class, R2dbcModelValidationService.class,
                        ModelDraftController.class, ModelResourceController.class, ResourceAccessController.class)
                .withBean(DatabaseClient.class, fixture.database::client)
                .withBean(PublicTransactionRunner.class, fixture.database::transactions)
                .withBean(PlatformJson.class, () -> fixture.json)
                .withBean("platformWorkspaceClock", Clock.class, () -> fixture.clock)
                .withBean(R2dbcRbacIdentityService.class, () -> fixture.identities)
                .withBean(R2dbcCommandReceiptStore.class, () -> fixture.receipts)
                .withBean(PublicOutboxStore.class, () -> fixture.outbox)
                .withBean(PlatformIdGenerator.class, () -> () -> UUID.randomUUID().toString());
    }

    static ApplicationContextRunner enabled(R2dbcPlatformTestFixture fixture) {
        return context(fixture).withPropertyValues("arte.ai.enabled=true",
                "arte.ai-model-management.active-key-id=primary", "arte.ai-model-management.fingerprint-key-id=primary",
                "arte.ai-model-management.encryption-keys.primary=" + Base64.getEncoder().encodeToString(new byte[16]));
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class TransactionAdvice {
    }
}
