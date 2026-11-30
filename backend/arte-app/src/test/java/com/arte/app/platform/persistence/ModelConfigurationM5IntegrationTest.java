package com.arte.app.platform.persistence;

import com.arte.ai.api.model.ModelAclMigrationService;
import com.arte.ai.api.model.ModelPublicationService;
import com.arte.ai.api.model.ModelResourceService;
import com.arte.ai.pojo.model.ModelResourceCommands;
import com.arte.ai.pojo.model.ModelResourceVersion;
import com.arte.app.platform.ai.WorkspaceAiGovernanceService;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.identity.SynchronousPlatformAuthenticatedExecutor;
import com.arte.app.web.controller.platform.ModelResourceController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.platform.Scope;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import reactor.core.scheduler.Scheduler;

import java.util.List;
import java.util.Set;

import static com.arte.core.constant.platform.PlatformActions.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * M5 隔离新装、菜单和当前创建资格验收，不连接业务库。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/03 22:20 ✾
 */
class ModelConfigurationM5IntegrationTest {

    @Test
    void creationOptionsAreReadOnlyAndRecheckTenantPermissionBeforeSubmitting() throws Exception {
        TenantModelSharingIntegrationTest fixture = new TenantModelSharingIntegrationTest();
        fixture.setup();
        try {
            fixture.context().run(context -> {
                ModelResourceService models = context.getBean(ModelResourceService.class);
                Scope scope = fixture.f.f.scope;
                var database = fixture.f.f.f.f.reactiveDatabase;
                long resources = database.scalar("SELECT COUNT(*) FROM arte_ai_model_resource", Long.class);
                long receipts = database.scalar("SELECT COUNT(*) FROM arte_platform_command", Long.class);
                assertEquals(List.of(ModelResourceCommands.ModelKind.PERSONAL, ModelResourceCommands.ModelKind.TENANT), models.creationOptions(fixture.actor(), scope));
                database.execute("DELETE FROM arte_rbac_relation WHERE target='aiConfiguration:manage'");
                assertEquals(List.of(ModelResourceCommands.ModelKind.PERSONAL), models.creationOptions(fixture.actor(), scope));
                assertThrows(RuntimeException.class, () -> models.create(fixture.actor(), new ModelResourceCommands.Create(fixture.meta("forged-tenant"), scope,
                        "Denied", ModelResourceCommands.ModelKind.TENANT)));
                assertEquals(resources, database.scalar("SELECT COUNT(*) FROM arte_ai_model_resource", Long.class));
                assertEquals(receipts, database.scalar("SELECT COUNT(*) FROM arte_platform_command", Long.class));
                PlatformAuthenticatedExecutor executor = new SynchronousPlatformAuthenticatedExecutor(context.getBean(RbacIdentityProvider.class),
                        new PlatformPersistenceExecutor(context.getBean("aiPersistenceScheduler", Scheduler.class), fixture.f.f.f.f.tx));
                try (ManagementHttpHarness http = new ManagementHttpHarness(new ModelResourceController(executor, models,
                        context.getBean(ModelAclMigrationService.class)))) {
                    Authentication auth = fixture.f.f.f.f.login(1, "alice");
                    String body = "{\"scope\":" + fixture.f.f.f.f.json.write(scope) + "}";
                    assertEquals("PERSONAL", http.ok("/ai/model-resource/getModelCreationOptions", body, null, auth).getJSONArray("data").getStr(0));
                    http.rejected("/ai/model-resource/getModelCreationOptions", body.substring(0, body.length() - 1) + ",\"extra\":true}", null, auth, 400, "INVALID_ARGUMENT");
                }
            });
        } finally {
            fixture.cleanup();
        }
    }

    @Test
    void publishedTenantModelBatchChecksReadSharingFactsInsideTransaction() throws Exception {
        TenantModelSharingIntegrationTest fixture = new TenantModelSharingIntegrationTest();
        fixture.setup();
        try {
            fixture.context().run(context -> {
                fixture.prepare(context);
                AuthorizationService authorization = context.getBean("platformAuthorizationService", AuthorizationService.class);
                List<AccessRequest> requests = List.of(MODEL_READ,
                                MODEL_EDIT, MODEL_USE).stream()
                        .map(action -> new AccessRequest(fixture.f.f.scope, fixture.f.model.resource(), action, "m5-batch")).toList();
                assertTrue(authorization.batchCheck(fixture.actor(), requests).stream().allMatch(AccessDecision::allowed));
                assertTrue(fixture.f.f.f.f.tx.readOnly(() -> authorization.batchCheck(fixture.actor(), requests)
                        .stream().allMatch(AccessDecision::allowed)));
                fixture.scopes(context, 0, Set.of());
                List<AccessDecision> denied = authorization.batchCheck(fixture.actor(), requests);
                assertTrue(denied.get(0).allowed());
                assertTrue(denied.get(1).allowed());
                assertFalse(denied.get(2).allowed());
                assertEquals(AccessReasonEnum.DOMAIN_DENIED, denied.get(2).reason());
            });
        } finally {
            fixture.cleanup();
        }
    }

    @Test
    void existingPersonalPublisherDoesNotNeedWorkspaceGovernanceOrPlatformMenu() throws Exception {
        PersonalModelPublicationIntegrationTest fixture = new PersonalModelPublicationIntegrationTest();
        fixture.setup();
        try {
            fixture.context().run(context -> {
                fixture.prepare(context);
                var database = fixture.f.f.f.reactiveDatabase;
                database.execute("UPDATE arte_platform_workspace_member SET role=2,version=version+1 WHERE tenant_id=? AND workspace_id=? AND subject_id=?",
                        fixture.f.scope.tenantId(), fixture.f.scope.workspaceId(), fixture.f.f.f.actor.principal().subjectId());
                assertFalse(context.getBean(WorkspaceAiGovernanceService.class).get(fixture.f.f.f.actor, fixture.f.scope).canManage());
                ModelResourceVersion version = context.getBean(ModelPublicationService.class).publish(fixture.f.f.f.actor,
                        fixture.f.f.meta("m5-member-publish"), fixture.f.scope, fixture.model.resource(), 0, 1, 1, fixture.validation,
                        fixture.f.f.ref("model-plan", "text"), 1).value();
                assertEquals(fixture.model.resource(), version.resource());
                assertEquals(0L, database.scalar("SELECT COUNT(*) FROM arte_ai_account", Long.class));
            });
        } finally {
            fixture.cleanup();
        }
    }

    @Test
    void newSchemaAndMenuInstallPreserveBusinessGrantsAndExposeMissingOldRoleMenu() throws Exception {
        try (var fixture = new R2dbcPlatformTestFixture()) {
            fixture.installDdl("scripts/arte-platform-resource-acl-ddl-mysql.sql",
                    "scripts/arte-ai-model-resource-ddl-mysql.sql", "scripts/arte-ai-model-draft-ddl-mysql.sql",
                    "scripts/arte-ai-model-publication-ddl-mysql.sql", "scripts/arte-platform-ai-control-ddl-mysql.sql");
            var db = fixture.database;
            db.execute("""
                    CREATE TABLE arte_rbac_menu (id BIGINT AUTO_INCREMENT PRIMARY KEY, menu_code VARCHAR(96), menu_name VARCHAR(100),
                        icon VARCHAR(100), menu_url VARCHAR(256), father_id BIGINT, order_id INT, status INT, description VARCHAR(512),
                        show_flag VARCHAR(8), row_version BIGINT, create_by VARCHAR(96), create_time DATETIME, update_by VARCHAR(96), update_time DATETIME)
                    """);
            db.execute("CREATE TABLE arte_rbac_role (role_code VARCHAR(96) PRIMARY KEY, status INT)");
            db.execute("""
                    CREATE TABLE arte_rbac_relation (source VARCHAR(256), binding_type VARCHAR(64), target VARCHAR(256),
                        create_by VARCHAR(96), create_time DATETIME)
                    """);
            db.execute("INSERT INTO arte_rbac_role VALUES ('admin', 1), ('governor', 1)");
            db.execute("""
                    INSERT INTO arte_rbac_relation (source, binding_type, target)
                    VALUES ('governor', 'role_to_menu', 'aiModels'), ('governor', 'role_to_operation', 'aiConfiguration:manage')
                    """);

            fixture.installDdl("scripts/arte-environment-menu-dml-mysql.sql", "scripts/arte-environment-menu-dml-mysql.sql");
            assertEquals(5L, db.scalar("SELECT COUNT(*) FROM arte_rbac_menu WHERE menu_code LIKE 'Environment%'", Long.class));
            assertEquals(1L, db.scalar("""
                    SELECT COUNT(*) FROM arte_rbac_relation
                    WHERE source='admin' AND target='EnvironmentWorkspaces' AND binding_type='role_to_menu'
                    """, Long.class));
            assertEquals(0L, db.scalar("""
                    SELECT COUNT(*) FROM arte_rbac_relation WHERE source='governor' AND target='EnvironmentWorkspaces'
                    """, Long.class));
            assertEquals(1L, db.scalar("SELECT COUNT(*) FROM arte_rbac_relation WHERE binding_type LIKE '%operation'", Long.class));
            assertEquals("aiConfiguration:manage", db.scalar("""
                    SELECT target FROM arte_rbac_relation WHERE source='governor' AND binding_type='role_to_operation'
                    """, String.class));
            assertEquals(0L, db.scalar("SELECT COUNT(*) FROM arte_ai_workspace_budget_rule", Long.class));
            assertEquals(0L, db.scalar("SELECT COUNT(*) FROM arte_ai_model_resource", Long.class));
            assertEquals(0L, db.scalar("""
                    SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE LOWER(TABLE_NAME)='arte_ai_personal_publication'
                    AND (LOWER(TABLE_SCHEMA)=LOWER(DATABASE()) OR LOWER(TABLE_CATALOG)=LOWER(DATABASE()))
                    """, Long.class));
            assertEquals(1L, db.scalar("""
                    SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE LOWER(TABLE_NAME)='arte_ai_model_publication'
                    AND (LOWER(TABLE_SCHEMA)=LOWER(DATABASE()) OR LOWER(TABLE_CATALOG)=LOWER(DATABASE()))
                    """, Long.class));
        }
    }
}
