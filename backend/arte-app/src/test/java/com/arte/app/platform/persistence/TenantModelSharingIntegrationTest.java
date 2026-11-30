package com.arte.app.platform.persistence;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.api.entry.ChatService;
import com.arte.ai.api.model.ModelDraftService;
import com.arte.ai.api.model.ModelResourceService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.model.DefaultModelSharingService;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.entry.EntryRequests;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.model.*;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.control.BudgetDefinitionProvider;
import com.arte.app.platform.ai.DatabaseAiControlService;
import com.arte.app.platform.ai.PlatformModelSharingConfiguration;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.core.api.workspace.WorkspacePolicyService;
import com.arte.core.application.workspace.DefaultWorkspaceServices;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.constant.platform.PlatformResourceTypes;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.GrantRecipient;
import com.arte.core.pojo.access.ResourceAccessCommands;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.*;
import com.arte.core.serialize.SerializerFactory;
import com.arte.core.spi.access.ResourceGrantStore;
import com.arte.core.spi.platform.AuditSink;
import com.arte.core.spi.workspace.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.arte.core.constant.platform.PlatformActions.MODEL_READ;
import static com.arte.core.constant.platform.PlatformActions.MODEL_USE;
import static org.junit.jupiter.api.Assertions.*;

class TenantModelSharingIntegrationTest {

    final PersonalModelPublicationIntegrationTest f = new PersonalModelPublicationIntegrationTest();
    Scope target;
    TrustedActor bob;
    ModelResourceVersion version;

    @BeforeEach
    void setup() throws Exception {
        f.setup();
        f.f.f.f.jdbc.update("UPDATE arte_platform_tenant SET type=1,personal_subject_id=NULL,name='Model team' WHERE id=?", f.f.scope.tenantId());
        String sql = Files.readString(Path.of("scripts/arte-ai-model-sharing-ddl-mysql.sql"));
        if (f.f.f.f.mysql == null) {
            sql = sql.replaceAll("(?i)CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+", "").replaceAll("(?i)ENGINE=InnoDB", "");
        }
        try (Connection connection = f.f.f.f.source.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
        }
    }

    @AfterEach
    void cleanup() {
        f.cleanup();
    }

    @Test
    void legacySpaceMetadataAndCredentialReceiptsRetainTheirOriginalMeaning() {
        ModelDrafts.CredentialView legacyView = f.f.f.f.json.read(
                "{\"resourceId\":\"legacy\",\"state\":\"CONFIGURED\",\"version\":1,\"mayMaintain\":true}", ModelDrafts.CredentialView.class);
        assertEquals("PERSONAL", legacyView.kind());
        ModelResource original = new ModelResource(new ResourceRef(f.f.scope.tenantId(), PlatformResourceTypes.MODEL, "legacy"),
                new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, f.f.scope.tenantId(), f.f.scope.workspaceId()),
                "Legacy", actor().principal().subjectId(), ModelResource.State.DRAFT, null, 0, Instant.now());
        ObjectNode node = (ObjectNode) SerializerFactory.buildJsonMapperWithoutTypeProperty().readTree(f.f.f.f.json.write(original));
        node.remove("managementScope");
        assertEquals(original, f.f.f.f.json.read(node.toString(), ModelResource.class));
    }

    @Test
    void tenantModelExecutionUsesTargetSpacePolicyInsteadOfManagementSpacePolicy() {
        context().run(c -> {
            prepare(c);
            grant(c);
            scopes(c, 0, Set.of(target.workspaceId()));
            consumers(c, 1, Set.of(bob.principal().subjectId()));
            WorkspacePolicyService policies = c.getBean(WorkspacePolicyService.class);
            WorkspacePolicyViews.WorkspacePolicyView home = policies.getWorkspacePolicyView(actor(), f.f.scope);
            PolicyRules rules = home.policy().rules();
            policies.updateWorkspacePolicy(actor(), new WorkspaceCommands.UpdateWorkspacePolicy(meta("management-policy"), f.f.scope, home.workspaceVersion(), home.policy().version(),
                    new PolicyRules(rules.allowedCreationTypes(), rules.extraCreationRoles(), rules.guestAiAllowed(), false, rules.allowedProtocols(), rules.allowedProviders(), rules.allowedDestinations(), rules.exportTypes(), rules.egressTypes(), rules.shareTargetKinds())));
            assertTrue(status(c).valid(), status(c).reason());
        });
    }

    @Test
    void auditFailureRollsBackPolicyIndexTenantEpochAndCommandReceiptTogether() {
        context().run(c -> {
            prepare(c);
            DefaultModelSharingService service = c.getBean(DefaultModelSharingService.class);
            long epoch = f.f.f.f.jdbc.queryForObject("SELECT auth_epoch FROM arte_platform_tenant WHERE id=?", Long.class, f.f.scope.tenantId());
            Object effects = ReflectionTestUtils.getField(service, "effects");
            ReflectionTestUtils.setField(effects, "audit", (AuditSink) entry -> {
                throw new IllegalStateException("audit unavailable");
            });
            assertThrows(IllegalStateException.class, () -> scopes(c, 0, Set.of(target.workspaceId())));
            assertEquals(0, service.get(actor(), f.f.scope, f.model.resource()).version());
            assertEquals(Set.of(f.f.scope.workspaceId()), service.get(actor(), f.f.scope, f.model.resource()).workspaceIds());
            assertEquals(epoch, f.f.f.f.jdbc.queryForObject("SELECT auth_epoch FROM arte_platform_tenant WHERE id=?", Long.class, f.f.scope.tenantId()));
        });
    }

    @Test
    void tenantModelCannotAdoptLegacyBindingOutsideTheProtectedPublicationNamespace() {
        context().run(c -> {
            prepare(c);
            ModelResourceService models = c.getBean(ModelResourceService.class);
            ModelResource draft = models.create(actor(), new ModelResourceCommands.Create(meta("tenant-adoption-draft"), f.f.scope, "No legacy adoption", ModelResourceCommands.ModelKind.TENANT)).value();
            assertThrows(PlatformException.class, () -> models.associate(actor(), new ModelResourceCommands.Associate(
                    meta("tenant-adoption"), f.f.scope, draft.resource(), 0, f.f.f.ref("binding", "text"), ModelPublication.Source.DATABASE, 1L)));
            assertEquals(ModelResource.State.DRAFT, models.get(actor(), f.f.scope, draft.resource()).state());
        });
    }

    ApplicationContextRunner context() {
        return f.context().withUserConfiguration(PlatformModelSharingConfiguration.class, JdbcModelSharingFixture.class)
                .withPropertyValues("test.arte.model-sharing=true");
    }

    TrustedActor actor() {
        return f.f.f.f.actor;
    }

    CommandMeta meta(String key) {
        return f.f.f.meta(key);
    }

    void prepare(ApplicationContext c) {
        prepare(c, "api.deepseek.com", false);
    }

    void prepare(ApplicationContext c, String host, boolean network) {
        DatabaseAiControlService db = c.getBean(DatabaseAiControlService.class);
        DatabaseAiTestCatalog.publish(db, c, actor(), meta("catalog"));
        DatabaseAiTestCatalog.prepareWithAccounts(c, actor(), f.f.scope);
        f.policy(c, host, true);
        target = c.getBean(DefaultWorkspaceServices.class).workspaces().create(actor(), new WorkspaceCommands.CreateWorkspace(meta("target-space"), f.f.scope.tenantId(), "Target", "")).value().scope();
        DatabaseAiTestCatalog.prepareWithAccounts(c, actor(), target);
        f.model = c.getBean(ModelResourceService.class).create(actor(), new ModelResourceCommands.Create(meta("tenant-model"), f.f.scope, "Tenant model", ModelResourceCommands.ModelKind.TENANT)).value();
        assertNull(f.model.ownership().workspaceId());
        assertEquals(f.f.scope, f.model.managementScope());
        f.save(c, 0, "deepseek-chat");
        c.getBean(ModelDraftService.class).replaceCredential(actor(), meta("tenant-key"), f.f.scope, f.model.resource(), 0, PersonalModelPublicationIntegrationTest.TOKEN, ModelDrafts.CredentialKind.TENANT);
        f.validate(c, 1, 1, network);
        version = f.publishSelectedFixture(c, "publish-tenant", 0, 1, 1);
        f.f.f.f.jdbc.update("INSERT INTO arte_rbac_user VALUES(2,'bob',1,?)", java.sql.Timestamp.valueOf("2026-10-30 10:00:00"));
        RbacIdentityProvider identity = c.getBean(RbacIdentityProvider.class);
        bob = new TrustedActor(identity.resolveAuthenticatedName("bob").orElseThrow(), Instant.now());
        f.f.f.f.tx.required(() -> {
            WorkspaceGovernanceLocks locks = new WorkspaceGovernanceLocks(f.f.f.f.tx, c.getBean(TenantStore.class), c.getBean(WorkspaceStore.class),
                    c.getBean(TenantMembershipStore.class), c.getBean(WorkspaceMembershipStore.class), c.getBean(PreferenceStore.class));
            locks.tenant(bob.principal().subjectId(), target.tenantId());
            assertTrue(c.getBean(TenantMembershipStore.class).insert(new TenantMembership("tenant-bob", target.tenantId(), bob.principal().subjectId(),
                    TenantRoleEnum.MEMBER, MembershipStateEnum.ACTIVE, 0, 0)));
            assertTrue(c.getBean(WorkspaceMembershipStore.class).insert(new WorkspaceMembership("space-bob", target, bob.principal().subjectId(),
                    WorkspaceRoleEnum.MEMBER, MembershipStateEnum.ACTIVE, 0, 0)));
            return null;
        });
        assertTrue(c.getBean(WorkspaceMembershipStore.class).find(f.f.scope, bob.principal().subjectId()).isEmpty());
        DatabaseAiTestCatalog.prepareWithAccounts(c, bob, target);

    }

    void grant(ApplicationContext c) {
        long acl = c.getBean(ResourceGrantStore.class).findAccess(f.model.resource()).orElseThrow().aclVersion();
        c.getBean(DefaultWorkspaceServices.class).resources().grant(actor(), new ResourceAccessCommands.GrantResource(meta("grant-bob"), f.f.scope,
                f.model.resource(), acl, new GrantRecipient.Subject(bob.principal().subjectId()), Set.of(MODEL_READ, MODEL_USE), null));
    }

    void scopes(ApplicationContext c, long expected, Set<String> workspaces) {
        c.getBean(DefaultModelSharingService.class).scopes(actor(), meta("scopes-" + expected), f.f.scope, f.model.resource(), expected, workspaces);
        if (workspaces.contains(target.workspaceId())) {
            DatabaseAiTestCatalog.select(c, actor(), target, f.model.resource().resourceId(), version.publication().binding().definition());
        }
    }

    void consumers(ApplicationContext c, long expected, Set<String> subjects) {
        c.getBean(DefaultModelSharingService.class).consumers(actor(), meta("consumers-" + expected), f.f.scope, f.model.resource(), expected, 1, subjects);
    }

    ModelPublications.Status status(ApplicationContext c) {
        return f.f.f.f.tx.required(() -> {
            com.arte.ai.application.model.DefaultModelPublicationService publications = c.getBean(com.arte.ai.application.model.DefaultModelPublicationService.class);
            publications.lock(bob, target);
            com.arte.ai.pojo.model.ModelPublications.Release release = c.getBean(com.arte.ai.spi.model.ModelPublicationStore.class)
                    .find(target, version.publication().binding().definition(), true).orElseThrow();
            String reason = publications.readiness(bob, release, target);
            return new ModelPublications.Status(release.binding(), reason == null, reason == null ? "READY" : reason, release.maxOutputTokens());
        });
    }

    Invocation acceptBob(ApplicationContext c) {
        ExecutionAuthorization auth = c.getBean(DatabaseAiControlService.class).resolve("bob", target.tenantId(), target.workspaceId(),
                Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.READ, AdmissionAuthorization.CONVERSATION)).block(Duration.ofSeconds(10));
        ExecutionContext initial = new ExecutionContext(UUID.randomUUID().toString(), "tenant-bob", auth, Instant.now().plusSeconds(60), null, null, "release-v1", UUID.randomUUID().toString());
        String budget = c.getBean(BudgetDefinitionProvider.class).available(initial, BudgetDefinitionProvider.Operation.READ).block(Duration.ofSeconds(10)).getFirst().budgetRef();
        ExecutionContext context = new ExecutionContext(initial.executionId(), initial.traceId(), auth, initial.deadline(), null, budget, initial.releaseRef(), initial.idempotencyKey());
        String conversation = c.getBean(ConversationService.class).create("Tenant shared chat", null, List.of(), context).block(Duration.ofSeconds(10)).conversationId();
        ContextRequest input = new ContextRequest(List.of(new ChatMessage("user", ChatMessage.Role.USER,
                List.of(new ChatMessage.Text("hello")), List.of(), null)), null, List.of(), List.of(), null, new ContextBudget(8192, 4096, 512, 0));
        EntryRequests.Chat request = new EntryRequests.Chat(conversation, 0, null, null, input,
                version.publication().binding().capability().definition(), version.publication().binding().definition(),
                new GenerationOptions(128, null, null, List.of()),
                new ExecutionOptions(context.deadline(), 1, 4096, 0, 0, Duration.ofSeconds(60)));
        AcceptedExecution accepted = c.getBean(ChatService.class).submit(request, context).block(Duration.ofSeconds(10));
        assert accepted != null;
        return c.getBean(com.arte.app.platform.ai.R2dbcExecutionReadStore.class).find(ExecutionOwners.from(context), accepted.executionId()).block(Duration.ofSeconds(10));
    }

    @Test
    void tenantModelRequiresSeparateAclScopeAndCredentialUseAndDoesNotRequireSourceMembership() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            prepare(c);
            grant(c);
            assertThrows(RuntimeException.class, () -> status(c));
            scopes(c, 0, Set.of(f.f.scope.workspaceId(), target.workspaceId()));
            assertEquals("CREDENTIAL_USE_DENIED", status(c).reason());
            consumers(c, 1, Set.of(bob.principal().subjectId()));
            assertTrue(status(c).valid(), status(c).reason());
            ExecutionAuthorization auth = c.getBean(DatabaseAiControlService.class).resolve("bob", target.tenantId(), target.workspaceId(), Set.of(AdmissionAuthorization.INVOKE)).block(Duration.ofSeconds(10));
            ExecutionContext context = new ExecutionContext(UUID.randomUUID().toString(), "tenant-model", auth, Instant.now().plusSeconds(60), null, null, "release-v1", "test");
            assertEquals(version.publication().binding(), c.getBean(AiResourceEntitlementService.class).resolve(version.publication().binding().definition(),
                    version.publication().binding().capability().definition(), context).block(Duration.ofSeconds(10)).binding());
            consumers(c, 2, Set.of());
            assertEquals("CREDENTIAL_USE_DENIED", status(c).reason());
        });
    }

    @Test
    void rangeRemovalAndCredentialRotationCannotBeRevivedByOldPolicyOrReceiptReplay() {
        context().run(c -> {
            prepare(c);
            grant(c);
            scopes(c, 0, Set.of(target.workspaceId()));
            consumers(c, 1, Set.of(bob.principal().subjectId()));
            assertTrue(status(c).valid());
            c.getBean(ModelDraftService.class).replaceCredential(actor(), meta("rotate"), f.f.scope, f.model.resource(), 1, "replacement-test-key", ModelDrafts.CredentialKind.TENANT);
            assertEquals("CREDENTIAL_STALE", status(c).reason());
            assertEquals(2, c.getBean(DefaultModelSharingService.class).consumers(actor(), meta("consumers-1"), f.f.scope, f.model.resource(), 1, 1, Set.of(bob.principal().subjectId())).value().version());
            assertEquals("CREDENTIAL_STALE", status(c).reason());
            scopes(c, 2, Set.of());
            assertThrows(RuntimeException.class, () -> status(c));
        });
    }

    @Test
    void sharingRejectsForgedScopesStaleCasNonResponsibleConsumerChangesAndTenantCreateByMember() {
        context().run(c -> {
            prepare(c);
            grant(c);
            assertThrows(RuntimeException.class, () -> scopes(c, 0, Set.of("missing-space")));
            assertEquals(0, c.getBean(DefaultModelSharingService.class).get(actor(), f.f.scope, f.model.resource()).version());
            scopes(c, 0, Set.of(target.workspaceId()));
            assertThrows(RuntimeException.class, () -> scopes(c, 0, Set.of()));
            assertThrows(RuntimeException.class, () -> c.getBean(DefaultModelSharingService.class).consumers(bob, meta("stolen-key"), f.f.scope, f.model.resource(), 1, 1, Set.of(bob.principal().subjectId())));
            assertThrows(RuntimeException.class, () -> c.getBean(ModelResourceService.class).create(bob, new ModelResourceCommands.Create(meta("member-tenant"), target, "Denied", ModelResourceCommands.ModelKind.TENANT)));
        });
    }

    @Test
    void corruptUseIndexFailsClosed() {
        context().run(c -> {
            prepare(c);
            scopes(c, 0, Set.of(target.workspaceId()));
        });
        context().run(c -> {
            assertNull(c.getStartupFailure());
            f.f.f.f.jdbc.update("DELETE FROM arte_ai_model_use_scope WHERE workspace_id=?", target.workspaceId());
            assertThrows(RuntimeException.class, () -> c.getBean(DefaultModelSharingService.class).get(actor(), f.f.scope, f.model.resource()));
        });
    }

    @Test
    void rejoiningTenantDoesNotReviveOldCredentialUseEvenAfterExplicitFreshModelAcl() {
        context().run(c -> {
            prepare(c);
            grant(c);
            scopes(c, 0, Set.of(target.workspaceId()));
            consumers(c, 1, Set.of(bob.principal().subjectId()));
            assertTrue(status(c).valid());
            f.f.f.f.jdbc.update("UPDATE arte_platform_tenant_member SET generation=generation+1,version=version+1 WHERE subject_id=? AND tenant_id=?", bob.principal().subjectId(), target.tenantId());
            long acl = c.getBean(com.arte.core.spi.access.ResourceGrantStore.class).findAccess(f.model.resource()).orElseThrow().aclVersion();
            c.getBean(DefaultWorkspaceServices.class).resources().grant(actor(), new ResourceAccessCommands.GrantResource(meta("rejoined-model-acl"), target, f.model.resource(), acl,
                    new GrantRecipient.Subject(bob.principal().subjectId()), Set.of(MODEL_READ, MODEL_USE), null));
            assertEquals("CREDENTIAL_USE_DENIED", status(c).reason());
            consumers(c, 2, Set.of(bob.principal().subjectId()));
            assertTrue(status(c).valid());
        });
    }

    @Test
    void strictHttpPreservesCurrentAuthorizationAndDoesNotReturnSecretsOrMemberGenerations() {
        context().run(c -> {
            prepare(c);
            reactor.core.scheduler.Scheduler scheduler = reactor.core.scheduler.Schedulers.newBoundedElastic(2, 32, "tenant-sharing-http");
            com.arte.app.platform.identity.PlatformAuthenticatedExecutor executor = new com.arte.app.platform.identity.SynchronousPlatformAuthenticatedExecutor(
                    c.getBean(com.arte.app.platform.identity.RbacIdentityProvider.class), new PlatformPersistenceExecutor(scheduler, f.f.f.f.tx));
            try (ManagementHttpHarness http = new ManagementHttpHarness(JdbcModelSharingFixture.controller(executor, c.getBean(DefaultModelSharingService.class)))) {
                org.springframework.security.core.Authentication auth = ManagementHttpHarness.login(f.f.f.f.jdbc, 1, "alice");
                Map<String, Object> request = Map.of("scope", f.f.scope, "resourceId", f.model.resource().resourceId(), "expectedVersion", 0, "workspaceIds", List.of(target.workspaceId()));
                String json = f.f.f.f.json.write(request);
                assertEquals(400, http.execute("/ai/model-sharing/updateModelUseScopes", json, null, auth).getStatus().value());
                assertEquals(400, http.execute("/ai/model-sharing/updateModelUseScopes", json.replace("\"expectedVersion\"", "\"actor\":\"forged\",\"expectedVersion\""), "forged", auth).getStatus().value());
                cn.hutool.json.JSONObject result = http.ok("/ai/model-sharing/updateModelUseScopes", json, "http-scope", auth);
                assertEquals(1, result.getJSONObject("data").getLong("resultVersion"));
                String policy = http.ok("/ai/model-sharing/getModelSharing", f.f.f.f.json.write(Map.of("scope", f.f.scope, "resourceId", f.model.resource().resourceId())), null, auth).toString();
                assertFalse(policy.contains("ciphertext"));
                assertFalse(policy.contains("generation"));
                assertFalse(policy.contains(PersonalModelPublicationIntegrationTest.TOKEN));
                assertEquals(200, http.execute("/ai/model-sharing/listTenantModelMembers", f.f.f.f.json.write(Map.of("scope", f.f.scope)), null, auth).getStatus().value());
                assertEquals(404, http.execute("/ai/model-sharing/getModelSharing", f.f.f.f.json.write(Map.of("scope", target, "resourceId", f.model.resource().resourceId())), null, auth).getStatus().value());
            } finally {
                scheduler.dispose();
            }
        });
    }
}
