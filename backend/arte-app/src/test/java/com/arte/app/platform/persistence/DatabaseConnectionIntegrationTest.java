package com.arte.app.platform.persistence;

import com.arte.app.platform.fixture.FixtureDatabase;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.app.platform.ai.AiControlData;
import com.arte.app.platform.ai.DatabaseAiControlService;
import com.arte.app.platform.ai.DatabaseAiControlStartupSafety;
import com.arte.app.platform.ai.ReviewedModelSettings;
import com.arte.app.platform.ai.ReviewedModelConnectionTemplates;
import com.arte.app.platform.persistence.mapper.PlatformAiControlQueries;
import com.arte.app.web.controller.platform.WorkspaceAiConfigurationController;
import com.arte.app.web.platform.AiConnectionPayload;
import com.arte.core.api.workspace.WorkspacePolicyService;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.pojo.workspace.TenantCommands;
import com.arte.core.pojo.workspace.WorkspaceCommands;
import com.arte.core.spi.platform.AuditSink;
import com.arte.core.spi.workspace.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 隔离数据库、正式 Mapper／治理事务／HTTP；不连接业务库，不访问供应商。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/01 13:50 ✾
 */
class DatabaseConnectionIntegrationTest {

    final DatabaseAiControlIntegrationTest f = new DatabaseAiControlIntegrationTest();
    Scope scope;

    @BeforeEach
    void setup() throws Exception {
        f.setup();
        scope = f.f.initialize().value().workspace().scope();
        f.f.fixtureSql.update("INSERT INTO arte_rbac_relation VALUES('alice','user_to_operation','aiConfiguration:manage')");
    }

    @AfterEach
    void cleanup() {
        f.cleanup();
    }

    ApplicationContextRunner context() {
        return f.context().withUserConfiguration(DatabaseAiControlStartupSafety.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void incompatibleCatalogFailsStartupWithRevisionAndFieldWithoutChangingData(boolean explicitNull) {
        Map<String, Object> payload = new LinkedHashMap<>();
        for (String field : List.of("capabilities", "bindings", "connections", "rates", "legacyGrants", "legacyBudgets", "disabledConnections")) {
            payload.put(field, List.of());
        }
        payload.put("defaults", new com.arte.app.platform.ai.AiControlData.Preset(false, List.of(), List.of()));
        if (explicitNull) {
            payload.put("reviewedPlans", null);
        }
        String encoded = f.f.json.write(payload);
        f.f.fixtureSql.update("INSERT INTO arte_ai_control_revision(version,payload,published_by,published_at) VALUES(1,?,?,CURRENT_TIMESTAMP)",
                encoded, f.f.actor.principal().subjectId());
        f.f.fixtureSql.update("UPDATE arte_ai_control_head SET version=1 WHERE id=1");
        context().run(c -> {
            Throwable failure = c.getStartupFailure();
            assertNotNull(failure);
            List<String> messages = new ArrayList<>();
            while (failure != null) {
                assertFalse(failure instanceof NullPointerException);
                messages.add(String.valueOf(failure.getMessage()));
                failure = failure.getCause();
            }
            assertTrue(messages.stream().anyMatch(message -> message.contains("reviewedPlans")), messages.toString());
            assertTrue(messages.stream().anyMatch(message -> message.contains("修订 1")), messages.toString());
        });
        assertEquals(encoded, f.f.fixtureSql.queryForObject("SELECT payload FROM arte_ai_control_revision WHERE version=1", String.class));
        assertEquals(1, f.f.fixtureSql.queryForObject("SELECT version FROM arte_ai_control_head WHERE id=1", Integer.class));
        assertEquals(0, f.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_workspace_configuration", Integer.class));
        assertEquals(0, f.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_account", Integer.class));
    }

    @Test
    void currentEmptyCatalogWritesReviewedPlansAndStartsAfterReassembly() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            c.getBean(DatabaseAiControlService.class).initializeCatalog(f.f.actor, f.meta("current-empty-catalog"));
        });
        assertTrue(f.f.fixtureSql.queryForObject("SELECT payload FROM arte_ai_control_revision WHERE version=1", String.class)
                .contains("\"reviewedPlans\":[]"));
        context().run(c -> {
            assertNull(c.getStartupFailure());
            assertTrue(c.getBean(DatabaseAiControlService.class).catalog().catalog().reviewedPlans().isEmpty());
        });
    }

    @Test
    void emptyDatabaseStartsRealGenerationWithoutAnyFileModelDefinitions() {
        PlatformServiceTestFactory.withReactiveWorkspaceDependencies(new ApplicationContextRunner()).withUserConfiguration(
                        com.arte.app.platform.workspace.PlatformWorkspaceConfiguration.class, LegacyWorkspaceFixtureConfiguration.class,
                        com.arte.app.platform.identity.PlatformIdentityConfiguration.class, PlatformPersistenceConfiguration.class, LegacyPlatformFixtureConfiguration.class,
                        DatabaseAiControlService.class, DatabaseAiControlIntegrationTest.Stores.class,
                        com.arte.ai.config.AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class, DatabaseAiControlStartupSafety.class)
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(com.arte.ai.config.AiGenerationConfiguration.class, com.arte.ai.config.AiExecutionConfiguration.class))
                .withBean(com.arte.ai.spi.credential.ConnectionCredentialResolver.class, () -> (secret, context) ->
                        reactor.core.publisher.Mono.error(new AssertionError("Assembly must not resolve credentials")))
                .withBean("platformFixtureDatabase", FixtureDatabase.class, () -> f.f.source)
                .withBean(AiR2dbcTestDatabase.class, () -> f.f.reactiveDatabase)
                .withBean(com.arte.app.platform.identity.RbacAccountReader.class, () -> new com.arte.app.platform.identity.RbacAccountReader(
                        f.f.source, new com.arte.app.platform.identity.RbacAccountTestConfiguration().accountQueries(f.f.source)))
                .withBean(org.redisson.api.RedissonClient.class, () -> org.mockito.Mockito.mock(org.redisson.api.RedissonClient.class))
                .withPropertyValues("arte.ai.enabled=true", "arte.ai.release-ref=empty-database")
                .run(c -> {
                    assertNull(c.getStartupFailure());
                    assertNotNull(c.getBean(com.arte.ai.spi.gateway.ModelGateway.class));
                    assertTrue(c.getBean(DatabaseAiControlService.class).definitions().connections().isEmpty());
                });
    }

    AiControlData.ConnectionSettings settings(String path) {
        return new AiControlData.ConnectionSettings("reviewed-deepseek", "deepseek",
                URI.create("https://api.deepseek.com/" + path), 5, 120, 1048576);
    }

    @Test
    void emptyDatabaseIgnoresDeploymentModelsAndAllowsExplicitEmptyInitialization() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            var db = c.getBean(DatabaseAiControlService.class);
            // 夹具故意提供完整文件种子；数据库未初始化时也不得回退它。
            assertTrue(db.definitions().connections().isEmpty());
            assertTrue(db.definitions().bindings().isEmpty());
            assertTrue(db.definitions().rates().isEmpty());
            assertTrue(db.definitions().grants().isEmpty());
            var initialized = db.initializeCatalog(f.f.actor, f.meta("initialize"));
            assertEquals(1, initialized.resultVersion());
            assertEquals(initialized.operationId(), db.initializeCatalog(f.f.actor, f.meta("initialize")).operationId());
            assertTrue(db.catalog().catalog().connections().isEmpty());
            assertFalse(db.catalog().catalog().defaults().enabled());
            assertNotNull(DatabaseAiTestCatalog.prepareWithAccounts(c, f.f.actor, scope).configuration());
        });
    }

    @Test
    void databaseModeRejectsTheLegacyFileDefinitionsProfile() {
        context().withInitializer(c -> c.getEnvironment().setActiveProfiles("ai-fixed"))
                .run(c -> assertNotNull(c.getStartupFailure()));
    }

    @Test
    void firstConnectionInitializesDatabaseAndSurvivesReassemblyWithoutSeedFallback() {
        context().run(c -> {
            var db = c.getBean(DatabaseAiControlService.class);
            var first = db.publishConnection(f.f.actor, f.meta("first"), 0, settings("v1"));
            assertEquals(1, first.value().version());
            assertEquals(first.operationId(), db.publishConnection(f.f.actor, f.meta("first"), 0, settings("v1")).operationId());
            assertThrows(PlatformException.class, () -> db.publishConnection(f.f.actor, f.meta("first"), 0, settings("different")));
            assertThrows(PlatformException.class, () -> db.publishConnection(f.f.actor, f.meta("stale"), 0, settings("v2")));
            var second = db.publishConnection(f.f.actor, f.meta("second"), 1, settings("v2"));
            assertEquals(2, second.value().catalog().connections().size());
            assertEquals(first.value().catalog().connections().getFirst(), second.value().catalog().connections().getFirst());
            assertEquals("db-v2", second.value().catalog().connections().getLast().definition().version());
            assertTrue(second.value().catalog().connections().stream().allMatch(value -> value.credential() == null));
        });
        context().run(c -> {
            assertNull(c.getStartupFailure());
            var db = c.getBean(DatabaseAiControlService.class);
            assertEquals(2, db.connectionCatalog(f.f.actor).version());
            assertEquals(2, db.definitions().connections().size());
            assertTrue(db.definitions().connections().stream().allMatch(value -> value.definition().id().equals("reviewed-deepseek")));
        });
    }

    @Test
    void templatesUseDatabaseConnectionsAndBothPoliciesAndCurrentDisableState() {
        context().run(c -> {
            var db = c.getBean(DatabaseAiControlService.class);
            var saved = db.publishConnection(f.f.actor, f.meta("first"), 0, settings("v1"));
            assertTrue(templates(c).isEmpty());
            allowPersonalConnection(c);
            assertEquals(saved.value().catalog().connections().getFirst().definition(), templates(c).getFirst().definition());
            db.setConnectionEnabled(f.f.actor, f.meta("disable"), 1, "reviewed-deepseek", false);
            assertTrue(templates(c).isEmpty());
            assertEquals(com.arte.ai.pojo.control.ConnectionDefinition.State.DISABLED, db.definitions().connections().getFirst().state());
            // 当前停用不能覆盖历史发布内容。
            assertEquals(com.arte.ai.pojo.control.ConnectionDefinition.State.ENABLED,
                    f.f.json.read(c.getBean(PlatformAiControlQueries.class).revision(1), com.arte.app.platform.ai.AiControlData.Catalog.class).connections().getFirst().state());
            db.setConnectionEnabled(f.f.actor, f.meta("enable"), 2, "reviewed-deepseek", true);
            assertEquals(1, templates(c).size());
        });
    }

    @Test
    void versionAndConnectionSwitchesRemainIndependentAndSurviveReload() {
        context().run(c -> {
            DatabaseAiControlService db = c.getBean(DatabaseAiControlService.class);
            AiControlData.Catalog first = db.publishConnection(f.f.actor, f.meta("first"), 0, settings("v1")).value().catalog();
            assertFalse(first.connectionDisabled(first.connections().getFirst()));
            CommandReceipt<AiControlData.CatalogView> second = db.publishConnection(f.f.actor, f.meta("second"), 1, settings("v2"));
            DefinitionRef v2 = second.value().catalog().connections().getLast().definition();
            assertFalse(second.value().catalog().connectionDisabled(second.value().catalog().connections().getFirst()));
            AiConnectionPayload.View payload = AiConnectionPayload.View.from(second.value(), List.of());
            assertTrue(payload.connections().getLast().connectionEnabled());
            assertTrue(payload.connections().getLast().versionEnabled());
            assertEquals("ENABLED", payload.connections().getLast().state());
            CommandMeta disableV2 = f.meta("disable-v2");
            CommandReceipt<AiControlData.CatalogView> receipt = db.setConnectionVersionEnabled(f.f.actor, disableV2, 2, v2, false);
            assertEquals(receipt.operationId(), db.setConnectionVersionEnabled(f.f.actor, disableV2, 2, v2, false).operationId());
            assertThrows(PlatformException.class, () -> db.setConnectionVersionEnabled(f.f.actor, disableV2, 2, v2, true));
            ReviewedModelSettings plan = new ReviewedModelSettings("blocked", v2, "model", 4096, "CNY", "1", "2", false);
            assertThrows(IllegalArgumentException.class, () -> db.publishModelPlan(f.f.actor, f.meta("blocked-plan"), 3, plan));
            db.setConnectionEnabled(f.f.actor, f.meta("disable-group"), 3, "reviewed-deepseek", false);
            AiControlData.Catalog third = db.publishConnection(f.f.actor, f.meta("third"), 4, settings("v3")).value().catalog();
            assertTrue(third.connectionVersionEnabled(third.connections().getLast()));
            assertTrue(third.connections().stream().allMatch(third::connectionDisabled));
            AiControlData.Catalog current = db.setConnectionEnabled(f.f.actor, f.meta("enable-group"), 5, "reviewed-deepseek", true).value().catalog();
            assertFalse(current.connectionDisabled(current.connections().getFirst()));
            assertTrue(current.connectionDisabled(current.connections().get(1)));
            assertFalse(current.connectionDisabled(current.connections().getLast()));
            AiControlData.Catalog enabled = db.setConnectionVersionEnabled(f.f.actor, f.meta("enable-v2"), 6, v2, true).value().catalog();
            assertTrue(enabled.disabledConnectionVersions().isEmpty());
        });
        context().run(c -> {
            assertNull(c.getStartupFailure());
            AiControlData.Catalog catalog = c.getBean(DatabaseAiControlService.class).connectionCatalog(f.f.actor).catalog();
            assertEquals(3, catalog.connections().size());
            assertTrue(catalog.connections().stream().noneMatch(catalog::connectionDisabled));
        });
    }

    @Test
    void legacyCatalogWithoutVersionFieldsPreservesGroupState() {
        context().run(c -> {
            var db = c.getBean(DatabaseAiControlService.class);
            var catalog = db.publishConnection(f.f.actor, f.meta("legacy-source"), 0, settings("v1")).value().catalog();
            var legacy = new com.arte.app.platform.ai.AiControlData.Catalog(catalog.capabilities(), catalog.bindings(),
                    catalog.connections(), catalog.rates(), catalog.legacyGrants(), catalog.legacyBudgets(), catalog.defaults(),
                    Set.of("reviewed-deepseek"), catalog.reviewedPlans(), catalog.disabledModelPlans());
            String encoded = f.f.json.write(legacy).replace(",\"disabledConnectionVersions\":[]", "")
                    .replace(",\"enabledConnectionVersions\":[]", "");
            assertFalse(encoded.contains("ConnectionVersions"));
            var restored = f.f.json.read(encoded, com.arte.app.platform.ai.AiControlData.Catalog.class);
            assertTrue(restored.disabledConnectionVersions().isEmpty());
            assertTrue(restored.enabledConnectionVersions().isEmpty());
            assertTrue(restored.connectionDisabled(restored.connections().getFirst()));
            assertTrue(restored.connectionVersionEnabled(restored.connections().getFirst()));
        });
    }

    @Test
    void legacyDisabledDefinitionCanBeEnabledWithoutRewritingHistoricalContent() {
        context().run(c -> {
            var db = c.getBean(DatabaseAiControlService.class);
            var catalog = db.publishConnection(f.f.actor, f.meta("legacy-disabled"), 0, settings("v1")).value().catalog();
            var original = catalog.connections().getFirst();
            var legacyConnection = new com.arte.ai.pojo.control.ConnectionDefinition(original.definition(), original.providerId(),
                    original.protocol(), original.endpoint(), original.credential(), com.arte.ai.pojo.control.ConnectionDefinition.State.DISABLED,
                    original.connectTimeout(), original.responseTimeout(), original.maxResponseBytes());
            var legacy = new com.arte.app.platform.ai.AiControlData.Catalog(catalog.capabilities(), catalog.bindings(),
                    List.of(legacyConnection), catalog.rates(), catalog.legacyGrants(), catalog.legacyBudgets(), catalog.defaults(),
                    Set.of(), catalog.reviewedPlans(), catalog.disabledModelPlans());
            String encoded = f.f.json.write(legacy).replace(",\"disabledConnectionVersions\":[]", "")
                    .replace(",\"enabledConnectionVersions\":[]", "");
            f.f.fixtureSql.update("UPDATE arte_ai_control_revision SET payload=? WHERE version=1", encoded);
            var enabled = db.setConnectionVersionEnabled(f.f.actor, f.meta("enable-legacy"), 1, original.definition(), true).value().catalog();
            assertFalse(enabled.connectionDisabled(enabled.connections().getFirst()));
            assertEquals(com.arte.ai.pojo.control.ConnectionDefinition.State.DISABLED, enabled.connections().getFirst().state());
            assertEquals(com.arte.ai.pojo.control.ConnectionDefinition.State.ENABLED, enabled.effectiveConnection(enabled.connections().getFirst()).state());
            assertEquals(encoded, f.f.fixtureSql.queryForObject("SELECT payload FROM arte_ai_control_revision WHERE version=1", String.class));
        });
    }

    @Test
    void authorityFailureIsNotAnEmptyCatalogAndCurrentPermissionProtectsReplays() {
        context().run(c -> {
            var db = c.getBean(DatabaseAiControlService.class);
            db.publishConnection(f.f.actor, f.meta("first"), 0, settings("v1"));
            f.f.fixtureSql.update("DELETE FROM arte_rbac_relation");
            assertThrows(PlatformException.class, () -> db.connectionCatalog(f.f.actor));
            assertThrows(PlatformException.class, () -> db.publishConnection(f.f.actor, f.meta("first"), 0, settings("v1")));
            assertEquals(1, f.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_control_revision", Integer.class));
            f.f.fixtureSql.update("DELETE FROM arte_ai_control_head");
            assertThrows(PlatformException.class, db::definitions);
        });
        context().run(c -> assertNotNull(c.getStartupFailure()));
    }

    @Test
    void originLimitsAndAuditFailureCannotPartiallyPublishConnection() {
        context().run(c -> {
            var db = c.getBean(DatabaseAiControlService.class);
            assertThrows(IllegalArgumentException.class, () -> db.publishConnection(f.f.actor, f.meta("origin"), 0,
                    new AiControlData.ConnectionSettings("denied", "deepseek", URI.create("https://example.invalid/v1"), 5, 120, 1024)));
            Object effects = ReflectionTestUtils.getField(db, "effects");
            ReflectionTestUtils.setField(effects, "audit", (AuditSink) entry -> {
                throw new IllegalStateException("audit unavailable");
            });
            assertThrows(IllegalStateException.class, () -> db.publishConnection(f.f.actor, f.meta("rollback"), 0, settings("v1")));
            assertEquals(0, f.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_control_revision", Integer.class));
            assertEquals(0L, f.f.fixtureSql.queryForObject("SELECT version FROM arte_ai_control_head WHERE id=1", Long.class));
        });
    }

    @Test
    void egressIsIndependentOfCatalogPermissionAndTakesEffectOnExistingPolicyInstances() {
        f.allowOrigins();
        context().run(c -> {
            var db = c.getBean(DatabaseAiControlService.class);
            var policy = c.getBean("aiModelEgressPolicy", HttpEgressPolicy.class);
            var actor = f.f.actor;
            var endpoint = settings("v1").endpoint();
            assertFalse(db.configurationCapabilities(actor).manageEgress());
            assertThrows(PlatformException.class, () -> db.getEgressPolicy(actor));
            assertThrows(PlatformException.class, () -> db.updateEgressPolicy(actor, f.meta("unauthorized"), 0, List.of()));
            assertThrows(GenerationException.class, () -> policy.validateOrigin(endpoint));
            assertThrows(IllegalArgumentException.class, () -> db.publishConnection(actor, f.meta("empty-denied"), 0, settings("v1")));

            f.f.fixtureSql.update("INSERT INTO arte_rbac_relation VALUES('alice','user_to_operation','aiSecurity:manageEgress')");
            assertTrue(db.configurationCapabilities(actor).manageEgress());
            assertThrows(IllegalArgumentException.class, () -> db.updateEgressPolicy(actor, f.meta("bad-origin"), 0,
                    List.of("https://api.deepseek.com/v1")));
            var allowed = db.updateEgressPolicy(actor, f.meta("allow"), 0, List.of("HTTPS://API.DEEPSEEK.COM:443/"));
            assertEquals(List.of("https://api.deepseek.com"), allowed.value().origins());
            assertEquals(allowed.operationId(), db.updateEgressPolicy(actor, f.meta("allow"), 0,
                    List.of("https://api.deepseek.com")).operationId());
            policy.validateOrigin(endpoint);
            db.publishConnection(actor, f.meta("allowed-connection"), 0, settings("v1"));

            assertThrows(PlatformException.class, () -> db.updateEgressPolicy(actor, f.meta("stale"), 0, List.of()));
            assertEquals(2, db.updateEgressPolicy(actor, f.meta("revoke"), 1, List.of()).value().version());
            assertEquals("EGRESS_ORIGIN_DENIED", assertThrows(GenerationException.class,
                    () -> policy.validateOrigin(endpoint)).getMessage());
            assertEquals(1, db.catalog().catalog().connections().size());
        });
        context().run(c -> {
            var current = c.getBean(DatabaseAiControlService.class).getEgressPolicy(f.f.actor);
            assertEquals(2, current.version());
            assertTrue(current.origins().isEmpty());
        });
    }

    @Test
    void httpPublishesSafeDtoRejectsSecretsAndRequiresCurrentPlatformPermission() {
        context().withUserConfiguration(DatabaseAiControlIntegrationTest.HttpSecurity.class)
                .run(c -> {
                    var mapper = com.arte.core.serialize.SerializerFactory.buildJsonMapperWithoutTypeProperty();
                    var online = new com.arte.core.pojo.UserOnlineInfo().setId(1L).setUserName("alice").setAccountCreatedAt(f.f.fixtureSql.queryForObject(
                            "SELECT create_time FROM arte_rbac_user WHERE id=1", (row, index) -> row.getObject(1, java.time.LocalDateTime.class)));
                    var auth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(new com.arte.app.pojo.rbac.JwtUserDto(online), null, List.of());
                    try (var http = new ManagementHttpHarness(c.getBean(WorkspaceAiConfigurationController.class))) {
                        assertEquals(403, f.http(http, "getConnections", "{}", null, auth, online, false));
                        assertEquals(403, f.http(http, "getEgressPolicy", "{}", null, auth, online, true));
                        String request = mapper.writeValueAsString(java.util.Map.of("expectedVersion", 0, "settings", settings("v1")));
                        var saved = f.httpResponse(http, "publishConnection", request, "http-create", auth, online, true);
                        assertEquals(200, saved.getStatus().value(), saved.getResponseBody());
                        var body = mapper.readTree(saved.getResponseBody()).get("data");
                        assertEquals("db-v1", body.get("value").get("connections").get(0).get("reference").get("version").asString());
                        assertTrue(body.path("value").path("connections").get(0).path("versionEnabled").asBoolean());
                        assertTrue(body.path("value").path("connections").get(0).path("connectionEnabled").asBoolean());
                        assertFalse(body.get("value").get("connections").get(0).has("credential"));
                        var route = body.path("value").path("routes").get(0);
                        assertEquals("deepseek", route.path("providerId").asString());
                        assertEquals("v1", route.path("protocol").path("version").asString());
                        assertEquals("GENERATION", route.path("kind").asString());
                        assertEquals(400, f.http(http, "publishConnection", request.replace("\"https://api.deepseek.com/v1\"", "null"), "no-endpoint", auth, online, true));
                        assertEquals(400, f.http(http, "publishConnection", request.replace("\"providerId\"", "\"token\":\"forbidden\",\"providerId\""), "secret", auth, online, true));
                        assertEquals(400, f.http(http, "publishConnection", request, null, auth, online, true));
                        String versionState = mapper.writeValueAsString(Map.of("expectedVersion", 1, "reference",
                                new DefinitionRef("connection", "reviewed-deepseek", "db-v1"), "enabled", false));
                        assertEquals(403, f.http(http, "setConnectionVersionEnabled", versionState, "version-denied", auth, online, false));
                        assertEquals(400, f.http(http, "setConnectionVersionEnabled", versionState, null, auth, online, true));
                        var disabled = f.httpResponse(http, "setConnectionVersionEnabled", versionState, "version-disabled", auth, online, true);
                        assertEquals(200, disabled.getStatus().value(), disabled.getResponseBody());
                        assertFalse(mapper.readTree(disabled.getResponseBody()).path("data").path("value").path("connections").get(0).path("versionEnabled").asBoolean());
                        f.f.fixtureSql.update("DELETE FROM arte_rbac_relation");
                        assertEquals(403, f.http(http, "publishConnection", request, "http-create", auth, online, true));
                        f.f.fixtureSql.update("INSERT INTO arte_rbac_relation VALUES('alice','user_to_operation','aiSecurity:manageEgress')");
                        assertEquals(200, f.http(http, "getEgressPolicy", "{}", null, auth, online, false));
                        assertEquals(200, f.http(http, "updateEgressPolicy", "{\"expectedVersion\":0,\"origins\":[]}", "http-egress", auth, online, false));
                        assertEquals(403, f.http(http, "getConnections", "{}", null, auth, online, true));
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                });
    }

    void allowPersonalConnection(ApplicationContext c) {
        var service = c.getBean(WorkspacePolicyService.class);
        var tenant = service.getTenantPolicyView(f.f.actor, scope.tenantId());
        var rules = tenant.policy().rules();
        var allowed = new PolicyRules(rules.allowedCreationTypes(), rules.extraCreationRoles(), rules.guestAiAllowed(), true,
                Set.of("chat-completions-sse"), Set.of("deepseek"), Set.of("api.deepseek.com"), rules.exportTypes(), rules.egressTypes(), rules.shareTargetKinds());
        service.updateTenantPolicy(f.f.actor, new TenantCommands.UpdateTenantPolicy(f.meta("tenant-policy"), scope.tenantId(),
                tenant.tenantVersion(), tenant.policy().version(), allowed, tenant.policy().membersMayCreateWorkspace()));
        var workspace = service.getWorkspacePolicyView(f.f.actor, scope);
        service.updateWorkspacePolicy(f.f.actor, new WorkspaceCommands.UpdateWorkspacePolicy(f.meta("space-policy"), scope,
                workspace.workspaceVersion(), workspace.policy().version(), allowed));
    }

    List<com.arte.ai.pojo.control.ConnectionDefinition> templates(ApplicationContext c) {
        return f.f.tx.required(() -> {
            new WorkspaceGovernanceLocks(f.f.tx, c.getBean(TenantStore.class), c.getBean(WorkspaceStore.class),
                    c.getBean(TenantMembershipStore.class), c.getBean(WorkspaceMembershipStore.class), c.getBean(PreferenceStore.class))
                    .scopes(f.f.actor.principal().subjectId(), List.of(scope));
            return new ReviewedModelConnectionTemplates(c.getBean(DatabaseAiControlService.class)::definitions, c.getBean(PolicyStore.class),
                    c.getBean("aiModelEgressPolicy", HttpEgressPolicy.class)).available(scope);
        });
    }
}
