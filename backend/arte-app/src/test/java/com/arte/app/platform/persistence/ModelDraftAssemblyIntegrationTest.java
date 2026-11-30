package com.arte.app.platform.persistence;

import com.arte.ai.pojo.model.ModelResourceCommands;
import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.app.platform.ai.PlatformModelDraftConfiguration;
import com.arte.app.platform.ai.R2dbcModelAclOperations;
import com.arte.app.platform.ai.R2dbcModelValidationService;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.workspace.R2dbcWorkspaceDisplayAccess;
import com.arte.app.web.controller.platform.ModelDraftController;
import com.arte.app.web.controller.platform.ModelResourceController;
import com.arte.app.web.controller.platform.ResourceAccessController;
import com.arte.core.constant.platform.PlatformActions;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.GrantRecipient;
import com.arte.core.pojo.access.ResourceAccessCommands.GrantResource;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ModelDraftAssemblyIntegrationTest {

    @Test
    void coreAclIsAvailableWithAiDisabledAndModelEndpointsAreAbsent() throws Exception {
        try (var fixture = new R2dbcPlatformTestFixture()) {
            context(fixture).withPropertyValues("arte.ai.enabled=false").run(c -> {
                assertNull(c.getStartupFailure());
                assertEquals(1, c.getBeansOfType(ResourceAccessController.class).size());
                assertTrue(c.getBeansOfType(ModelResourceController.class).isEmpty());
                assertTrue(c.getBeansOfType(ModelDraftController.class).isEmpty());
                assertTrue(c.getBeansOfType(ModelCredentialCipher.class).isEmpty());
            });
        }
    }

    @Test
    void privateModelUsesTheProductionDraftAndAclWiringAndRollsBackWithTheCaller() throws Exception {
        try (var fixture = new R2dbcPlatformTestFixture()) {
            fixture.installDdl("scripts/arte-platform-resource-acl-ddl-mysql.sql", "scripts/arte-ai-model-resource-ddl-mysql.sql",
                    "scripts/arte-ai-model-acl-scope-ddl-mysql.sql", "scripts/arte-ai-model-draft-ddl-mysql.sql",
                    "scripts/arte-ai-model-sharing-ddl-mysql.sql");
            var db = fixture.database;
            var owner = fixture.alice();
            var scope = fixture.initialize(owner).value().workspace().scope();
            // Bob is an active member of the same workspace. A role alone must not expose Alice's model.
            db.execute("INSERT INTO arte_rbac_user VALUES (2, 'bob', '1', '2026-10-10 10:00:00')");
            var bob = ManagementHttpHarness.login(db, 2L, "bob");
            String member = fixture.actor(bob).principal().subjectId();
            addWorkspaceMember(db, scope, member);

            context(fixture).withPropertyValues("arte.ai.enabled=true",
                            "arte.ai-model-management.active-key-id=primary", "arte.ai-model-management.fingerprint-key-id=primary",
                            "arte.ai-model-management.encryption-keys.primary=" + Base64.getEncoder().encodeToString(new byte[16]))
                    .run(c -> {
                        assertNull(c.getStartupFailure());
                        var models = c.getBean(R2dbcModelAclOperations.class);
                        var command = new ModelResourceCommands.Create(new CommandMeta("create-private", "model-test"), scope, "Preparation");
                        long auditBefore = db.scalar("SELECT COUNT(*) FROM arte_platform_audit", Long.class);
                        long eventsBefore = db.scalar("SELECT COUNT(*) FROM arte_platform_outbox", Long.class);
                        long receiptsBefore = db.scalar("SELECT COUNT(*) FROM arte_platform_command", Long.class);
                        var failure = assertThrows(IllegalStateException.class, () -> db.transactions().required(() ->
                                        models.createModel(owner, command).then(Mono.error(new IllegalStateException("rollback model"))))
                                .block(R2dbcPlatformTestFixture.WAIT));
                        assertEquals("rollback model", failure.getMessage());
                        assertEquals(0L, db.scalar("SELECT COUNT(*) FROM arte_ai_model_resource", Long.class));
                        assertEquals(0L, db.scalar("SELECT COUNT(*) FROM arte_platform_resource_access", Long.class));
                        assertEquals(0L, db.scalar("SELECT COUNT(*) FROM arte_platform_resource_grant", Long.class));
                        assertEquals(receiptsBefore, db.scalar("SELECT COUNT(*) FROM arte_platform_command", Long.class));
                        assertEquals(auditBefore, db.scalar("SELECT COUNT(*) FROM arte_platform_audit", Long.class));
                        assertEquals(eventsBefore, db.scalar("SELECT COUNT(*) FROM arte_platform_outbox", Long.class));

                        var model = models.createModel(owner, command).block(R2dbcPlatformTestFixture.WAIT).value();
                        String listBody = fixture.json.write(Map.of("scope", scope, "size", 20));
                        try (var http = new ManagementHttpHarness(c.getBean(ModelDraftController.class))) {
                            String listPath = "/ai/model-draft/listModelResources";
                            var records = http.ok(listPath, listBody, null, owner).getJSONObject("data").getJSONArray("records");
                            assertEquals(1, records.size());
                            assertEquals(model.resource().resourceId(), records.getJSONObject(0).getStr("resourceId"));
                            assertTrue(http.ok(listPath, listBody, null, bob).getJSONObject("data").getJSONArray("records").isEmpty());
                            var detail = http.ok("/ai/model-draft/getModelDraft",
                                    fixture.json.write(Map.of("scope", scope, "resourceId", model.resource().resourceId())),
                                    null, owner).getJSONObject("data");
                            assertNull(detail.getJSONObject("draft"));
                            assertEquals("MISSING", detail.getJSONObject("credential").getStr("state"));
                        }
                        var denied = assertThrows(PlatformException.class, () ->
                                models.managedDraft(bob, scope, model.resource(), true).block(R2dbcPlatformTestFixture.WAIT));
                        assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, denied.getCode());
                        try (var http = new ManagementHttpHarness(c.getBean(ResourceAccessController.class))) {
                            verifyAclCommands(fixture, models, http, owner, bob, scope, model.resource(), member);
                        }
                    });
        }
    }

    private static void verifyAclCommands(R2dbcPlatformTestFixture fixture, R2dbcModelAclOperations models, ManagementHttpHarness http,
                                          Authentication owner, Authentication bob, Scope scope, ResourceRef resource, String member) {
        var db = fixture.database;
        var wait = R2dbcPlatformTestFixture.WAIT;
        var grant = new GrantResource(new CommandMeta("grant-read", "model-test"), scope, resource, 0,
                new GrantRecipient.Subject(member), Set.of(PlatformActions.MODEL_READ), null);
        var failure = assertThrows(IllegalStateException.class, () -> db.transactions().required(() ->
                models.grant(owner, grant).then(Mono.error(new IllegalStateException("rollback ACL grant")))).block(wait));
        assertEquals("rollback ACL grant", failure.getMessage());
        assertEquals(0L, models.get(owner, scope, resource).block(wait).aclVersion());
        assertEquals(0L, db.scalar("SELECT COUNT(*) FROM arte_platform_command WHERE operation_key='grant-read'", Long.class));
        assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                () -> models.managedDraft(bob, scope, resource, true).block(wait)).getCode());

        String prefix = "/resource/access/";
        var target = Map.of("scope", scope, "resourceType", resource.type().value(), "resourceId", resource.resourceId());
        var recipient = Map.of("kind", "SUBJECT", "subjectId", member);
        String input = fixture.json.write(Map.of("target", target, "expectedAclVersion", 0, "recipient", recipient, "actions", List.of("model:read")));
        var granted = http.ok(prefix + "grantResourceAccess", input, "grant-read", owner).getJSONObject("data");
        var replay = http.ok(prefix + "grantResourceAccess", input, "grant-read", owner).getJSONObject("data");
        assertEquals(granted.getStr("operationId"), replay.getStr("operationId"));
        assertEquals(1L, models.get(owner, scope, resource).block(wait).aclVersion());
        assertNotNull(models.managedDraft(bob, scope, resource, true).block(wait));
        http.rejected(prefix + "getResourceAccess", fixture.json.write(Map.of("target", target)), null, bob, 403, "ACCESS_DENIED");

        var grantedRead = granted.getJSONObject("value").getJSONArray("grants").getJSONObject(0);
        String revoke = fixture.json.write(Map.of("target", target, "grantId", grantedRead.getStr("id"),
                "expectedAclVersion", 1, "expectedGrantVersion", grantedRead.getLong("version")));
        var revoked = http.ok(prefix + "revokeResourceGrant", revoke, "revoke-read", owner).getJSONObject("data");
        assertEquals(revoked.getStr("operationId"),
                http.ok(prefix + "revokeResourceGrant", revoke, "revoke-read", owner).getJSONObject("data").getStr("operationId"));
        assertEquals(2L, models.get(owner, scope, resource).block(wait).aclVersion());
        assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                () -> models.managedDraft(bob, scope, resource, true).block(wait)).getCode());
    }

    @Test
    void explicitlyEnabledPreparationRejectsMissingEncryptionKeysAtStartup() {
        new ApplicationContextRunner().withUserConfiguration(PlatformModelDraftConfiguration.class)
                .withPropertyValues("arte.ai.enabled=true")
                .run(c -> {
                    assertNotNull(c.getStartupFailure());
                    assertTrue(c.getStartupFailure().getMessage().contains("modelCredentialCipher"));
                });
    }

    private static ApplicationContextRunner context(R2dbcPlatformTestFixture fixture) {
        return new ApplicationContextRunner().withUserConfiguration(TransactionAdvice.class, PlatformModelDraftConfiguration.class,
                        R2dbcWorkspaceDisplayAccess.class, R2dbcModelAclOperations.class, R2dbcModelValidationService.class,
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

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class TransactionAdvice {
    }

    private static void addWorkspaceMember(AiR2dbcTestDatabase db, Scope scope, String subject) {
        db.execute("""
                INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                VALUES ('bob-tenant', ?, ?, 2, 0, 0, 0)
                """, scope.tenantId(), subject);
        db.execute("""
                INSERT INTO arte_platform_workspace_member (id, tenant_id, workspace_id, subject_id, subject_digest,
                    workspace_created_at, role, state, generation, version)
                SELECT 'bob-space', tenant_id, id, ?, ?, created_at, 2, 0, 0, 0 FROM arte_platform_workspace
                WHERE tenant_id = ? AND id = ?
                """, subject, ContentDigests.sha256(subject), scope.tenantId(), scope.workspaceId());
    }
}
