package com.arte.app.platform.persistence;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.entry.ChatService;
import com.arte.ai.api.model.ModelDraftService;
import com.arte.ai.api.model.ModelPublicationService;
import com.arte.ai.api.model.ModelResourceService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.control.ChatConfigurationQueryService;
import com.arte.ai.common.execution.*;
import com.arte.ai.config.AiAdmissionConfiguration;
import com.arte.ai.config.AiGenerationConfiguration;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.AiEntitlement;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ChatConfigurationOptions;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.entry.EntryRequests;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.model.ModelDrafts.Probe;
import com.arte.ai.pojo.model.ModelDrafts.ProbeResult;
import com.arte.ai.pojo.model.ModelDrafts.Settings;
import com.arte.ai.pojo.model.ModelDrafts.ValidationState;
import com.arte.ai.pojo.model.*;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.credential.ConnectionCredentialResolver;
import com.arte.ai.spi.model.ModelConnectionValidator;
import com.arte.app.platform.ai.*;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.platform.identity.PlatformIdentityConfiguration;
import com.arte.app.platform.identity.RbacAccountMapperConfiguration;
import com.arte.app.platform.identity.RbacAccountReader;
import com.arte.app.platform.workspace.PlatformWorkspaceConfiguration;
import com.arte.app.web.controller.platform.ModelPublicationController;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.workspace.*;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 Spring、DDL、Mapper、普通用户发布、受理／外发复核及回环生成和结算；不连接业务库或真实供应商。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/31 20:55 ✾
 */
class PersonalModelPublicationIntegrationTest {

    final ModelAclRuntimeIntegrationTest f = new ModelAclRuntimeIntegrationTest();
    static final Duration WAIT = Duration.ofSeconds(20);
    static final String TOKEN = "private-personal-key-for-test";
    ModelResource model;
    String validation;

    @BeforeEach
    void setup() throws Exception {
        f.setup();
        for (String file : List.of("arte-ai-model-draft-ddl-mysql.sql", "arte-ai-model-publication-ddl-mysql.sql")) {
            String sql = Files.readString(Path.of("scripts", file));
            if (f.f.f.mysql == null) {
                sql = sql.replaceAll("(?i)CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+", "").replaceAll("(?i)ENGINE=InnoDB", "").replaceAll("(?im)^SET\\s+[^;]*;", "");
            }
            try (java.sql.Connection connection = f.f.f.source.getConnection()) {
                ScriptUtils.executeSqlScript(connection, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
            }
        }
    }

    @AfterEach
    void cleanup() {
        f.cleanup();
    }

    ApplicationContextRunner context() {
        return personalConfiguration(f.context());
    }

    ApplicationContextRunner personalConfiguration(ApplicationContextRunner base) {
        return base.withUserConfiguration(LegacyModelDraftConfiguration.class, LegacyModelPublicationConfiguration.class)
                .withPropertyValues("arte.ai-model-management.enabled=true", "arte.ai-model-publication.enabled=true",
                        "arte.ai-model-management.active-key-id=primary", "arte.ai-model-management.fingerprint-key-id=primary",
                        "arte.ai-model-management.encryption-keys.primary=" + Base64.getEncoder().encodeToString(new byte[16]));
    }

    private ControlConfiguration runtimeSeed;

    void useLoopbackSeed(String origin, boolean tools) {
        var seed = f.f.seed();
        var old = seed.connections().getFirst();
        var connection = new com.arte.ai.pojo.control.ConnectionDefinition(old.definition(), old.providerId(), old.protocol(),
                java.net.URI.create(origin + "/v1"), old.credential(), old.state(), old.connectTimeout(), old.responseTimeout(), old.maxResponseBytes());
        var previous = seed.capabilities().getFirst();
        var features = new java.util.HashSet<>(previous.features());
        if (tools) features.add(com.arte.ai.pojo.control.CapabilityDescriptor.Feature.TOOL_CALLS);
        var capability = new com.arte.ai.pojo.control.CapabilityDescriptor(previous.definition(), previous.kind(), previous.inputSchema(), previous.outputSchema(),
                features, previous.sideEffect(), previous.availability());
        var oldBinding = seed.bindings().getFirst();
        var binding = new com.arte.ai.pojo.control.ResolvedBinding(oldBinding.definition(), capability, oldBinding.target(), oldBinding.contextWindowTokens(), oldBinding.rate());
        runtimeSeed = new ControlConfiguration(seed.enabled(), seed.releaseRef(), seed.limits(), seed.grants(), List.of(capability),
                List.of(binding), List.of(connection), seed.rates(), seed.budgets());
    }

    ApplicationContextRunner realGenerationContext() {
        return realGenerationContext(true);
    }

    ApplicationContextRunner realGenerationContext(boolean fileSeed) {
        ApplicationContextRunner base = PlatformServiceTestFactory.withReactiveWorkspaceDependencies(new ApplicationContextRunner()).withUserConfiguration(
                        PlatformWorkspaceConfiguration.class, LegacyWorkspaceFixtureConfiguration.class,
                        PlatformIdentityConfiguration.class, PlatformPersistenceConfiguration.class, LegacyPlatformJdbcConfiguration.class,
                        DatabaseAiControlService.class, DatabaseAiControlIntegrationTest.Stores.class, AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class,
                        PlatformModelResourceConfiguration.class, PlatformModelAclConfiguration.class, JdbcModelManagementFixture.class)
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(AiGenerationConfiguration.class))
                .withPropertyValues("arte.platform.identity.enabled=true", "arte.platform.identity.legacy-user-id-ceiling=0",
                        "arte.platform.persistence.enabled=true", "arte.platform.workspace.enabled=true", "arte.ai-generation.enabled=true")
                .withBean("appDataSource", javax.sql.DataSource.class, () -> f.f.f.source)
                .withBean(ControlConfiguration.class, () -> runtimeSeed == null ? f.f.seed() : runtimeSeed)
                .withBean(RbacAccountReader.class, () -> new RbacAccountReader(f.f.f.source,
                        new RbacAccountMapperConfiguration().identityUserMapper(f.f.f.source)))
                .withBean(org.redisson.api.RedissonClient.class, () -> org.mockito.Mockito.mock(org.redisson.api.RedissonClient.class));
        base = fileSeed ? base.withPropertyValues(f.f.seedProperties()) : base.withPropertyValues(
                "arte.ai.enabled=true", "arte.ai.release-ref=release-v1");
        return personalConfiguration(base);
    }

    void policy(ApplicationContext c, String host, boolean allowed) {
        f.f.f.tx.required(() -> {
            new WorkspaceGovernanceLocks(f.f.f.tx, c.getBean(TenantStore.class), c.getBean(WorkspaceStore.class),
                    c.getBean(TenantMembershipStore.class), c.getBean(WorkspaceMembershipStore.class), c.getBean(PreferenceStore.class))
                    .scopes(f.f.f.actor.principal().subjectId(), List.of(f.scope));
            PolicyStore store = c.getBean(PolicyStore.class);
            TenantPolicy tenant = store.findCurrentTenantPolicy(f.scope.tenantId()).orElseThrow();
            PolicyRules old = tenant.rules();
            PolicyRules rules = new PolicyRules(old.allowedCreationTypes(), old.extraCreationRoles(), old.guestAiAllowed(), allowed,
                    Set.of("chat-completions-sse"), Set.of("deepseek"), Set.of(host), old.exportTypes(), old.egressTypes(), old.shareTargetKinds());
            assertTrue(store.replaceTenantPolicy(new TenantPolicy(tenant.tenantId(), rules, tenant.membersMayCreateWorkspace(), tenant.policySchemaVersion(), tenant.rolePresetVersion(), tenant.version() + 1, tenant.personalTemplateVersion()), tenant.version()));
            WorkspacePolicy workspace = store.findCurrentWorkspacePolicy(f.scope).orElseThrow();
            assertTrue(store.replaceWorkspacePolicy(new WorkspacePolicy(f.scope, rules, workspace.policySchemaVersion(), workspace.rolePresetVersion(), workspace.version() + 1), workspace.version()));
            return null;
        });
    }

    void prepare(ApplicationContext c) {
        prepare(c, "api.deepseek.com", false);
    }

    void prepare(ApplicationContext c, String host, boolean network) {
        DatabaseAiControlService db = c.getBean(DatabaseAiControlService.class);
        DatabaseAiTestCatalog.publish(db, c, f.f.f.actor, f.f.meta("import"));
        DatabaseAiTestCatalog.prepare(c, f.f.f.actor, f.scope);
        policy(c, host, true);
        f.f.f.jdbc.update("DELETE FROM arte_rbac_relation");
        model = c.getBean(ModelResourceService.class).create(f.f.f.actor, new ModelResourceCommands.Create(f.f.meta("create-personal"), f.scope, "Personal")).value();
        save(c, 0, "deepseek-chat");
        ModelDraftService drafts = c.getBean(ModelDraftService.class);
        drafts.replaceCredential(f.f.f.actor, f.f.meta("credential"), f.scope, model.resource(), 0, TOKEN);
        validate(c, 1, 1, network);
    }

    void save(ApplicationContext c, long version, String remote) {
        c.getBean(ModelDraftService.class).save(f.f.f.actor, f.f.meta("draft-" + model.resource().resourceId() + "-" + version), f.scope, model.resource(), version, "Personal",
                new Settings(f.f.ref("model-plan", "text"), 8192, 128));
    }

    void validate(ApplicationContext c, long dv, long cv, boolean network) {
        ModelDraftService drafts = c.getBean(ModelDraftService.class);
        validation = drafts.requestValidation(f.f.f.actor, f.f.meta("validation-" + model.resource().resourceId() + "-" + dv + "-" + cv), f.scope, model.resource(), dv, cv).value().id();
        Probe probe = drafts.claimValidation(f.f.f.actor, f.scope, validation).orElseThrow();
        ProbeResult result = network ? c.getBean(ModelConnectionValidator.class).validate(probe).block(WAIT) : new ProbeResult(true, "MODEL_FOUND");
        assertEquals(ValidationState.SUCCEEDED, drafts.completeValidation(f.f.f.actor, f.scope, validation, result).state());
    }

    ModelResourceVersion publishSelectedFixture(ApplicationContext c, String key, long mv, long dv, long cv) {
        ModelResourceVersion version = c.getBean(ModelPublicationService.class).publish(f.f.f.actor, f.f.meta(key), f.scope, model.resource(), mv, dv, cv,
                validation, f.f.ref("model-plan", "text"), 1).value();
        // 发布后显式调用真实空间启用与本人准备接口。
        DatabaseAiTestCatalog.select(c, f.f.f.actor, f.scope, model.resource().resourceId(), version.publication().binding().definition());
        DatabaseAiTestCatalog.prepareOwn(c, f.f.f.actor, f.scope, model.resource().resourceId(), version.publication().binding().definition());
        return version;
    }

    ModelPublications.Status status(ApplicationContext c, ModelResourceVersion version) {
        return c.getBean(ModelPublicationService.class).status(f.f.f.actor, f.scope, model.resource(), version.publication().binding().definition());
    }

    Invocation accept(ApplicationContext c, ModelResourceVersion version, int output) {
        return accept(c, version, output, f.conversation(c));
    }

    Invocation accept(ApplicationContext c, ModelResourceVersion version, int output, String conversation) {
        ExecutionContext execution = f.execution(c, "submit-" + UUID.randomUUID());
        ContextRequest input = new ContextRequest(List.of(new ChatMessage("user", ChatMessage.Role.USER, List.of(new ChatMessage.Text("hello")), List.of(), null)),
                null, List.of(), List.of(), null, new ContextBudget(8192, 4096, 512, 0));
        EntryRequests.Chat request = new EntryRequests.Chat(conversation, 0, null, null, input,
                version.publication().binding().capability().definition(), version.publication().binding().definition(),
                new GenerationOptions(output, null, null, List.of()), new ExecutionOptions(execution.deadline(), 1, 4096, 0, 0, Duration.ofSeconds(60)));
        AcceptedExecution accepted = c.getBean(ChatService.class).submit(request, execution).block(WAIT);
        return c.getBean(com.arte.app.platform.ai.R2dbcExecutionReadStore.class).find(ExecutionOwners.from(execution), accepted.executionId()).block(WAIT);
    }

    AiAdmissionAuthorizationGuard.Check check(ApplicationContext c, Invocation invocation, ModelResourceVersion version, AiAdmissionAuthorizationGuard.Boundary boundary) {
        ContextSnapshot snapshot = c.getBean(com.arte.app.platform.ai.R2dbcExecutionReadStore.class).findSnapshot(ExecutionOwners.from(invocation.request().context()), invocation.contextSnapshotId()).block(WAIT);
        return new AiAdmissionAuthorizationGuard.Check(invocation.request(), version.publication().binding(), snapshot, null, boundary);
    }

    @Test
    void ordinaryUserPublishesWithoutLegacyMigrationAndDiscoversSameImmutableDefinitions() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            prepare(c);
            long accounts = f.count("arte_ai_account");
            assertEquals(1, c.getBean(ModelPublicationService.class).options(f.f.f.actor, f.scope, model.resource()).size());
            ModelResourceVersion version = publishSelectedFixture(c, "publish", 0, 1, 1);
            assertEquals(version, publishSelectedFixture(c, "publish", 0, 1, 1));
            assertEquals(0, f.count("arte_ai_model_acl_scope"));
            assertEquals(accounts + 1, f.count("arte_ai_account"));
            assertEquals("VALID", status(c, version).reason());
            ExecutionContext execution = f.execution(c, "discover");
            AiEntitlement entitlement = c.getBean(AiResourceEntitlementService.class).resolve(version.publication().binding().definition(), version.publication().binding().capability().definition(), execution).block(WAIT);
            assertEquals(model.resource(), entitlement.modelAccess().resource());
            assertEquals(ModelPublication.Source.RESOURCE, entitlement.modelAccess().definitionSource());
            assertEquals(ExecutionOwners.from(execution), entitlement.executionOwner());
            ChatConfigurationOptions.ModelOption option = c.getBean(ChatConfigurationQueryService.class).discover(execution).block(WAIT).options().stream()
                    .filter(value -> value.binding().equals(version.publication().binding().definition())).findFirst().orElseThrow();
            assertEquals(128, option.limits().maxOutputTokens());
            assertEquals("Personal", option.displayName());
            assertEquals(model.resource().resourceId(), option.resourceId());
            assertEquals("RESOURCE", option.source());
            assertThrows(RuntimeException.class, () -> c.getBean(ModelDraftService.class).save(f.f.f.actor, f.f.meta("unreviewed-plan"), f.scope, model.resource(), 1,
                    "Unreviewed", new Settings(new DefinitionRef("model-plan", "missing", "v1"), 8192, 128)));
            assertEquals(version.publication().binding(), c.getBean(BindingManager.class).resolve(version.publication().binding().definition(), version.publication().binding().capability().definition(), execution).block(WAIT));
        });
    }

    @Test
    void publicationRejectsStaleValidationCatalogAndForgedTemplateWithoutWrites() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            prepare(c);
            ModelPublicationService service = c.getBean(ModelPublicationService.class);
            assertThrows(RuntimeException.class, () -> service.publish(f.f.f.actor, f.f.meta("wrong-catalog"), f.scope, model.resource(), 0, 1, 1, validation, f.f.ref("model-plan", "text"), 2));
            assertThrows(RuntimeException.class, () -> service.publish(f.f.f.actor, f.f.meta("wrong-binding"), f.scope, model.resource(), 0, 1, 1, validation, f.f.ref("binding", "other"), 1));
            save(c, 1, "deepseek-chat");
            assertThrows(RuntimeException.class, () -> publishSelectedFixture(c, "stale-validation", 0, 2, 1));
            assertEquals(0, f.count("arte_ai_model_publication"));
            assertEquals(0, f.count("arte_ai_model_version"));
            validate(c, 2, 1, false);
            assertNotNull(publishSelectedFixture(c, "fresh", 0, 2, 1));
            assertThrows(RuntimeException.class, () -> publishSelectedFixture(c, "fresh", 1, 2, 1));
        });
    }

    @Test
    void credentialRotationBlocksOldVersionAndRepublishingKeepsHistoryAndIdentity() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            prepare(c);
            ModelResourceVersion first = publishSelectedFixture(c, "first", 0, 1, 1);
            String firstValidation = validation;
            ModelDraftService drafts = c.getBean(ModelDraftService.class);
            assertEquals(Boolean.TRUE, drafts.get(f.f.f.actor, f.scope, model.resource()).currentPublicationMatchesDraft());
            drafts.replaceCredential(f.f.f.actor, f.f.meta("rotate"), f.scope, model.resource(), 1, "replacement-personal-key");
            assertEquals(Boolean.FALSE, drafts.get(f.f.f.actor, f.scope, model.resource()).currentPublicationMatchesDraft());
            assertEquals("CREDENTIAL_STALE", status(c, first).reason());
            assertThrows(RuntimeException.class, () -> accept(c, first, 128));
            validate(c, 1, 2, false);
            ModelResourceVersion second = publishSelectedFixture(c, "second", 1, 1, 2);
            assertEquals(first.resource(), second.resource());
            assertEquals(first.publication().binding().definition().id(), second.publication().binding().definition().id());
            assertNotEquals(first.publication().connection().credential(), second.publication().connection().credential());
            assertEquals(2, f.count("arte_ai_model_version"));
            assertEquals("VALID", status(c, second).reason());
            assertEquals(first, c.getBean(ModelPublicationService.class).publish(f.f.f.actor, f.f.meta("first"), f.scope,
                    model.resource(), 0, 1, 1, firstValidation, f.f.ref("model-plan", "text"), 1).value());
            c.getBean(ModelDraftService.class).revokeCredential(f.f.f.actor, f.f.meta("revoke"), f.scope, model.resource(), 2);
            assertEquals("CREDENTIAL_STALE", status(c, second).reason());
        });
    }

    @Test
    void missingBudgetKeepsPublishedRecordButFiltersChatDiscovery() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            prepare(c);
            ModelResourceVersion version = publishSelectedFixture(c, "publish", 0, 1, 1);
            f.f.f.jdbc.update("DELETE FROM arte_ai_account");
            f.f.f.jdbc.update("DELETE FROM arte_ai_budget_definition");
            assertEquals("VALID", status(c, version).reason());
            ExecutionContext execution = f.f.execution(c.getBean(DatabaseAiControlService.class), f.scope, Set.of(AdmissionAuthorization.INVOKE), "discover");
            assertTrue(c.getBean(ChatConfigurationQueryService.class).discover(execution).block(WAIT).options().isEmpty());
            assertEquals(1, f.count("arte_ai_model_publication"));
        });
    }

    @Test
    void policyTighteningAndExpiredValidationRejectPublication() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            prepare(c);
            ModelPublicationService service = c.getBean(ModelPublicationService.class);
            ReflectionTestUtils.setField(service, "clock", Clock.offset(Clock.systemUTC(), Duration.ofMinutes(11)));
            assertThrows(RuntimeException.class, () -> publishSelectedFixture(c, "expired", 0, 1, 1));
            ReflectionTestUtils.setField(service, "clock", Clock.systemUTC());
            policy(c, "api.deepseek.com", false);
            assertThrows(RuntimeException.class, () -> publishSelectedFixture(c, "policy-denied", 0, 1, 1));
            assertEquals(0, f.count("arte_ai_model_version"));
        });
    }

    @Test
    void auditFailureRollsBackPublicationReceiptAndDefinitions() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            prepare(c);
            Object effects = ReflectionTestUtils.getField(c.getBean(ModelPublicationService.class), "effects");
            ReflectionTestUtils.setField(effects, "audit", (AuditSink) entry -> {
                throw new IllegalStateException("test audit failure");
            });
            long receipts = f.count("arte_platform_command");
            assertThrows(RuntimeException.class, () -> publishSelectedFixture(c, "rollback", 0, 1, 1));
            assertEquals(0, f.count("arte_ai_model_publication"));
            assertEquals(0, f.count("arte_ai_model_version"));
            assertEquals(0, f.count("arte_ai_model_definition_source"));
            assertEquals(receipts, f.count("arte_platform_command"));
        });
    }

    @Test
    void httpContractsRejectExtraFieldsAndReturnOnlySafePublicationViews() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            prepare(c);
            PlatformAuthenticatedExecutor executor = new PlatformAuthenticatedExecutor(c.getBean(com.arte.app.platform.identity.RbacIdentityProvider.class),
                    new PlatformPersistenceExecutor(c.getBean("aiPersistenceScheduler", reactor.core.scheduler.Scheduler.class), f.f.f.tx));
            ModelPublicationController controller = new ModelPublicationController(executor, c.getBean(ModelPublicationService.class));
            String scopeJson = f.f.f.json.write(f.scope);
            String body = "{\"scope\":" + scopeJson + ",\"resourceId\":\"" + model.resource().resourceId() + "\"}";
            try (ManagementHttpHarness http = new ManagementHttpHarness(controller, new com.arte.app.web.controller.platform.ReviewedModelPlanController(executor, c.getBean(ModelDraftService.class)))) {
                org.springframework.security.core.Authentication auth = ManagementHttpHarness.login(f.f.f.jdbc, 1, "alice");
                http.ok("/ai/model-draft/listReviewedModelPlans", body, null, auth);
                http.rejected("/ai/model-draft/listReviewedModelPlans", body.substring(0, body.length() - 1) + ",\"endpoint\":\"https://attacker.invalid\"}", null, auth, 400, "INVALID_ARGUMENT");
                String publish = body.substring(0, body.length() - 1) + ",\"expectedVersion\":0,\"draftVersion\":1,\"credentialVersion\":1,\"validationId\":\"" + validation + "\",\"planRef\":" + f.f.f.json.write(f.f.ref("model-plan", "text")) + ",\"catalogRevision\":1}";
                String result = http.ok("/ai/model-resource/publishModel", publish, "http-publish", auth).toString();
                assertTrue(result.contains("PERSONAL"));
                assertFalse(result.contains(TOKEN));
                assertFalse(result.contains("ciphertext"));
                assertFalse(result.contains("endpoint"));
                assertFalse(result.contains("model-resource-"));
            }
        });
    }

    @Test
    void sharedModelActionsDoNotGrantUseOfAnotherPersonsCredential() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            prepare(c);
            ModelResourceVersion version = publishSelectedFixture(c, "publish", 0, 1, 1);
            f.f.f.jdbc.update("INSERT INTO arte_rbac_user VALUES(2,'bob',1,?)", java.sql.Timestamp.valueOf("2026-10-30 10:00:00"));
            com.arte.app.platform.identity.RbacIdentityProvider identity = c.getBean(com.arte.app.platform.identity.RbacIdentityProvider.class);
            TrustedActor bob = new TrustedActor(identity.resolveAuthenticatedName("bob").orElseThrow(), Instant.now());
            f.f.f.tx.required(() -> {
                new WorkspaceGovernanceLocks(f.f.f.tx, c.getBean(TenantStore.class), c.getBean(WorkspaceStore.class), c.getBean(TenantMembershipStore.class),
                        c.getBean(WorkspaceMembershipStore.class), c.getBean(PreferenceStore.class)).tenant(bob.principal().subjectId(), f.scope.tenantId());
                assertTrue(c.getBean(TenantMembershipStore.class).insert(new TenantMembership("bob-tenant", f.scope.tenantId(), bob.principal().subjectId(),
                        com.arte.core.enums.workspace.TenantRoleEnum.MEMBER, com.arte.core.enums.workspace.MembershipStateEnum.ACTIVE, 0, 0)));
                assertTrue(c.getBean(WorkspaceMembershipStore.class).insert(new WorkspaceMembership("bob-space", f.scope, bob.principal().subjectId(),
                        com.arte.core.enums.workspace.WorkspaceRoleEnum.MEMBER, com.arte.core.enums.workspace.MembershipStateEnum.ACTIVE, 0, 0)));
                return null;
            });
            long acl = c.getBean(com.arte.core.spi.access.ResourceGrantStore.class).findAccess(model.resource()).orElseThrow().aclVersion();
            c.getBean(com.arte.core.application.workspace.DefaultWorkspaceServices.class).resources().grant(f.f.f.actor,
                    new com.arte.core.pojo.access.ResourceAccessCommands.GrantResource(f.f.meta("share"), f.scope, model.resource(), acl,
                            new com.arte.core.pojo.access.GrantRecipient.Subject(bob.principal().subjectId()),
                            Set.of(com.arte.core.constant.platform.PlatformActions.MODEL_READ, com.arte.core.constant.platform.PlatformActions.MODEL_USE,
                                    com.arte.core.constant.platform.PlatformActions.MODEL_PUBLISH), null));
            ModelPublicationService service = c.getBean(ModelPublicationService.class);
            assertEquals("VALID", service.status(bob, f.scope, model.resource(), version.publication().binding().definition()).reason());
            assertThrows(RuntimeException.class, () -> service.publish(bob, f.f.meta("bob-publish"), f.scope, model.resource(), 1, 1, 1, validation, f.f.ref("model-plan", "text"), 1));
            ExecutionAuthorization authorization = c.getBean(DatabaseAiControlService.class).resolve("bob", f.scope.tenantId(), f.scope.workspaceId(), Set.of(AdmissionAuthorization.INVOKE)).block(WAIT);
            ExecutionContext execution = new ExecutionContext(UUID.randomUUID().toString(), "bob-test", authorization, Instant.now().plusSeconds(60), null, null, "release-v1", "bob");
            assertThrows(RuntimeException.class, () -> c.getBean(AiResourceEntitlementService.class).resolve(version.publication().binding().definition(), version.publication().binding().capability().definition(), execution).block(WAIT));
        });
    }

    @Test
    void concurrentPublishWithSameExpectedVersionCommitsOnlyOneVersion() {
        context().run(c -> {
            assertNull(c.getStartupFailure());
            prepare(c);
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            try (java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                List<java.util.concurrent.Future<Boolean>> results = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    String key = "concurrent-" + i;
                    results.add(threads.submit(() -> {
                        start.await();
                        try {
                            publishSelectedFixture(c, key, 0, 1, 1);
                            return true;
                        } catch (com.arte.core.exception.platform.PlatformException conflict) {
                            assertEquals(com.arte.core.enums.platform.PlatformErrorCodeEnum.VERSION_CONFLICT, conflict.getCode());
                            return false;
                        }
                    }));
                }
                start.countDown();
                int successes = 0;
                for (java.util.concurrent.Future<Boolean> result : results) {
                    if (result.get(15, java.util.concurrent.TimeUnit.SECONDS)) {
                        successes++;
                    }
                }
                assertEquals(1, successes);
                assertEquals(1, f.count("arte_ai_model_publication"));
                assertEquals(1, f.count("arte_ai_model_version"));
            }
        });
    }

    @Test
    void mysqlSourceConstraintMigrationAcceptsPersonalAndRejectsRepeatedExecution() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(f.f.f.mysql != null, "Requires isolated MySQL");
        f.f.f.jdbc.execute("ALTER TABLE arte_ai_model_definition_source DROP CHECK ck_ai_model_definition_source, ADD CONSTRAINT old_source_check CHECK (source >= 0 AND source <= 1)");
        String sql = Files.readString(Path.of("scripts/arte-ai-model-personal-source-migration-mysql.sql"));
        try (java.sql.Connection connection = f.f.f.source.getConnection()) {
            ByteArrayResource script = new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8));
            ScriptUtils.executeSqlScript(connection, script);
            assertThrows(RuntimeException.class, () -> ScriptUtils.executeSqlScript(connection, script));
        }
        assertEquals(1, f.f.f.jdbc.update("INSERT INTO arte_ai_model_definition_source VALUES(?,?,?,?,?,?)", "a".repeat(64), "binding", "migration-test", "v1", 2, "b".repeat(64)));
        assertThrows(RuntimeException.class, () -> f.f.f.jdbc.update("INSERT INTO arte_ai_model_definition_source VALUES(?,?,?,?,?,?)", "c".repeat(64), "binding", "invalid-source", "v1", 3, "d".repeat(64)));
    }
}
