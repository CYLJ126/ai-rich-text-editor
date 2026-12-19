package com.arte.app.platform.persistence;

import com.arte.ai.pojo.model.ModelResourceCommands;
import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.app.platform.ai.PlatformModelDraftConfiguration;
import com.arte.app.platform.ai.R2dbcModelAclOperations;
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
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ModelDraftAssemblyIntegrationTest {

    @Test
    void coreAclIsAvailableWithAiDisabledAndModelEndpointsAreAbsent() throws Exception {
        try (var fixture = new R2dbcPlatformTestFixture()) {
            R2dbcModelTestFixture.context(fixture).withPropertyValues("arte.ai.enabled=false").run(c -> {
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
            R2dbcModelTestFixture.install(fixture);
            var db = fixture.database;
            var owner = fixture.alice();
            var scope = fixture.initialize(owner).value().workspace().scope();
            // Bob is an active member of the same workspace. A role alone must not expose Alice's model.
            var bob = fixture.addMember(scope, 2L, "bob");
            String member = fixture.actor(bob).principal().subjectId();

            R2dbcModelTestFixture.enabled(fixture)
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
    void modelAccessReadReturnsOnlyCurrentModeSharingGrants() throws Exception {
        try (var fixture = new R2dbcPlatformTestFixture()) {
            R2dbcModelTestFixture.install(fixture);
            var owner = fixture.alice();
            var scope = fixture.initialize(owner).value().workspace().scope();
            R2dbcModelTestFixture.enabled(fixture).run(c -> {
                assertNull(c.getStartupFailure());
                var models = c.getBean(R2dbcModelAclOperations.class);
                var command = new ModelResourceCommands.Create(new CommandMeta("create-sharing", "model-test"), scope, "Sharing");
                var resource = models.createModel(owner, command).block(R2dbcPlatformTestFixture.WAIT).value().resource();
                String prefix = "/resource/access/";
                var target = Map.of("scope", scope, "resourceType", resource.type().value(), "resourceId", resource.resourceId());
                String accessRequest = fixture.json.write(Map.of("target", target));
                try (var http = new ManagementHttpHarness(c.getBean(ResourceAccessController.class))) {
                    String spaceShare = fixture.json.write(Map.of("target", target, "expectedAclVersion", 0, "visibility", "SPACE_SHARED",
                            "sharedGrants", List.of(Map.of("recipient", Map.of("kind", "SPACE"), "actions", List.of("model:read")))));
                    http.ok(prefix + "changeResourceVisibility", spaceShare, "share-space", owner);
                    String roleShare = fixture.json.write(Map.of("target", target, "expectedAclVersion", 1, "visibility", "SPACE_SHARED",
                            "sharedGrants", List.of(Map.of("recipient", Map.of("kind", "SPACE_ROLE", "role", "MEMBER"),
                                    "actions", List.of("model:read")))));
                    http.ok(prefix + "changeResourceVisibility", roleShare, "share-role", owner);

                    var access = http.ok(prefix + "getResourceAccess", accessRequest, null, owner).getJSONObject("data");
                    assertEquals(2L, access.getLong("aclVersion"));
                    assertEquals("SPACE_SHARED", access.getStr("visibility"));
                    assertEquals(1, access.getJSONArray("sharedGrants").size());
                    var rule = access.getJSONArray("sharedGrants").getJSONObject(0);
                    assertEquals("MEMBER", rule.getJSONObject("recipient").getStr("role"));
                    assertEquals("model:read", rule.getStr("action"));

                    String close = fixture.json.write(Map.of("target", target, "expectedAclVersion", 2,
                            "visibility", "EXPLICIT", "sharedGrants", List.of()));
                    http.ok(prefix + "changeResourceVisibility", close, "close-sharing", owner);
                    assertTrue(http.ok(prefix + "getResourceAccess", accessRequest, null, owner)
                            .getJSONObject("data").getJSONArray("sharedGrants").isEmpty());
                }
            });
        }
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
}
