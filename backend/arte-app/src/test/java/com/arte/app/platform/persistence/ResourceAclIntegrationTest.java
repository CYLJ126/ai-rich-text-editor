package com.arte.app.platform.persistence;

import com.arte.ainew.common.execution.ExecutionAuthorization;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionPrincipal;
import com.arte.ainew.pojo.automation.Automation;
import com.arte.ainew.pojo.budget.Money;
import com.arte.app.service.platform.ResourceGrantStoreServiceImpl;
import com.arte.article.application.*;
import com.arte.article.application.access.ArticleResourceStates;
import com.arte.article.configuration.ArticleModuleConfiguration;
import com.arte.article.contract.ArticleCollaboration.*;
import com.arte.article.contract.*;
import com.arte.article.contract.ArticleOrganization.*;
import com.arte.article.infrastructure.*;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleDeliveryPolicy.LinkRules;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.arte.article.spi.ArticlePublicDeliveryQueries;
import com.arte.article.spi.ArticleReadSessionExchange;
import com.arte.article.spi.ArticleWritingSettingsCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.transport.*;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.collection.ResourceCollectionService;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.workspace.DefaultWorkspacePolicies;
import com.arte.core.application.workspace.DefaultWorkspaceServices;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.enums.access.*;
import com.arte.core.enums.collection.CollectionMemberOperation;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.collection.CollectionMemberChange;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.pojo.workspace.*;
import com.arte.core.serialize.SerializerFactory;
import com.arte.core.spi.access.DomainAccessConditionProvider;
import com.arte.core.spi.access.ResourceDescriptorProvider;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.AuditSink;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 真正的 Mapper/DDL/事务：领域适配仅用于测试，不注册生产模型或修改现有 AI 来源。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/30 17:50 ✾
 */
class ResourceAclIntegrationTest {

    JdbcTemplate jdbc;
    java.sql.Connection articleSchemaSession;
    DriverManagerDataSource source;
    String database;
    final String mysql = System.getProperty("platform.acl.test.mysql");
    JdbcPublicTransactionRunner tx;
    PlatformServiceTestFactory stores;
    ResourceGrantStoreServiceImpl grants;
    DefaultWorkspaceServices services;
    Scope scope;
    ResourceRef resource;
    TrustedActor alice, bob, carol;
    final Map<String, Principal> principals = new ConcurrentHashMap<>();
    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-30T00:00:00Z"));
    final Clock clock = new Clock() {
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        public Clock withZone(ZoneId zone) {
            return this;
        }

        public Instant instant() {
            return now.get();
        }
    };
    final IdentityProvider identity = new IdentityProvider() {
        public Optional<Principal> resolveAuthenticatedName(String name) {
            return findBySubjectId(name);
        }

        public Optional<Principal> findBySubjectId(String id) {
            return Optional.ofNullable(principals.get(id));
        }

        public Optional<Principal> findCurrentBySubjectId(String id) {
            tx.requireActive();
            return findBySubjectId(id);
        }
    };
    final ResourceDescriptorProvider descriptor = new ResourceDescriptorProvider() {
        public boolean supports(ResourceType type) {
            return Set.of(MODEL, ARTICLE, ARTICLE_FOLDER, ARTICLE_ATTACHMENT).contains(type);
        }

        public Optional<ResourceDescriptor> find(ResourceRef ref) {
            return readDescriptor(ref, false);
        }

        public Optional<ResourceDescriptor> findCurrent(ResourceRef ref) {
            tx.requireWritable();
            return readDescriptor(ref, true);
        }
    };
    final DomainAccessConditionProvider condition = new DomainAccessConditionProvider() {
        public boolean supports(ResourceType type, Action action) {
            return descriptor.supports(type);
        }

        public AccessReasonEnum evaluate(TrustedActor actor, AccessRequest r, ResourceDescriptor d, VerifiedScope s) {
            if (!r.resource().type().equals(MODEL)) return ArticleResourceStates.restrict(d, r.action());
            return r.action().equals(MODEL_USE) && !d.domainState().equals("ACTIVE") ? AccessReasonEnum.DOMAIN_DENIED : AccessReasonEnum.ALLOWED;
        }

        public AccessReasonEnum evaluateCurrent(TrustedActor actor, AccessRequest r, ResourceDescriptor d, VerifiedScope s) {
            tx.requireWritable();
            return evaluate(actor, r, d, s);
        }
    };

    @BeforeEach
    void setup() throws Exception {
        database = "acl_test_" + UUID.randomUUID().toString().replace("-", "");
        if (mysql == null) {
            source = new DriverManagerDataSource("jdbc:h2:mem:" + database + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "");
        } else {
            // 只能传专用隔离测试实例；随机库在用例结束删除，不连接业务库。
            new JdbcTemplate(new DriverManagerDataSource(mysql, "root", "platform-test")).execute("CREATE DATABASE " + database + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            source = new DriverManagerDataSource(mysql.replace("/mysql?", "/" + database + "?"), "root", "platform-test");
        }
        jdbc = new JdbcTemplate(source);
        for (String script : List.of("identity", "workspace", "personal-policy-template", "resource-acl")) {
            String sql = Files.readString(Path.of("scripts/arte-platform-" + script + "-ddl-mysql.sql"));
            if (mysql == null) sql = sql.replaceAll("(?i)CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+", "")
                    .replaceAll("(?i)ENGINE=InnoDB", "").replaceAll("(?im)^SET\\s+[^;]*;", "");
            try (var connection = source.getConnection()) {
                ScriptUtils.executeSqlScript(connection, new ByteArrayResource(sql.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
        }
        jdbc.execute("CREATE TABLE test_model(id VARCHAR(256) PRIMARY KEY,tenant_id VARCHAR(256),workspace_id VARCHAR(256),state VARCHAR(30),version BIGINT,created_by VARCHAR(256))");
        jdbc.execute("CREATE TABLE arte_rbac_user(id BIGINT PRIMARY KEY,user_name VARCHAR(64),status INT,create_time DATETIME(6))");
        int account = 0;
        for (String id : List.of("alice", "bob", "carol")) {
            account++;
            jdbc.update("INSERT INTO arte_rbac_user VALUES(?,?,1,CURRENT_TIMESTAMP)", account, id);
            principals.put(id, new Principal(id, PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE));
            jdbc.update("INSERT INTO arte_platform_principal_identity(subject_id,provider,external_user_id,external_created_at,created_at) VALUES(?,'arte-rbac',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", id, Integer.toString(account));
        }
        alice = actor("alice");
        bob = actor("bob");
        carol = actor("carol");
        tx = new JdbcPublicTransactionRunner(source, new DataSourceTransactionManager(source), 15);
        stores = new PlatformServiceTestFactory(source, tx, new PlatformJson(), null);
        grants = stores.grants();
        services = graph(stores.audit(), List.of(descriptor), List.of(condition));
        scope = services.personal().initialize(alice, meta("initialize")).value().workspace().scope();
        resource = new ResourceRef(scope.tenantId(), MODEL, "model-1");
        // 成员治理尚未开放；以真实存储和门控建立测试成员事实。
        for (String id : List.of("bob", "carol")) {
            tx.required(() -> {
                var gates = new WorkspaceGovernanceLocks(tx, stores.tenants(), stores.workspaces(), stores.tenantMembers(), stores.workspaceMembers(), stores.preferences());
                gates.tenant(id, scope.tenantId());
                assertTrue(stores.tenantMembers().insert(new TenantMembership("tenant-" + id, scope.tenantId(), id, TenantRoleEnum.MEMBER, MembershipStateEnum.ACTIVE, 0, 0)));
                assertTrue(stores.workspaceMembers().insert(new WorkspaceMembership("space-" + id, scope, id, id.equals("carol") ? WorkspaceRoleEnum.ADMIN : WorkspaceRoleEnum.MEMBER, MembershipStateEnum.ACTIVE, 0, 0)));
                return null;
            });
        }
    }

    @AfterEach
    void cleanup() {
        if (articleSchemaSession != null) {
            try {
                articleSchemaSession.close();
            } catch (java.sql.SQLException e) {
                throw new AssertionError("Cannot close article schema session", e);
            }
        }
        if (mysql != null && database != null)
            new JdbcTemplate(new DriverManagerDataSource(mysql, "root", "platform-test")).execute("DROP DATABASE " + database);
    }

    DefaultWorkspaceServices graph(AuditSink audit, List<ResourceDescriptorProvider> descriptors, List<DomainAccessConditionProvider> conditions) {
        return new DefaultWorkspaceServices(identity, tx, stores.tenants(), stores.workspaces(), stores.tenantMembers(), stores.workspaceMembers(),
                stores.policies(), stores.preferences(), stores.receipts(), stores.outbox(), audit, () -> UUID.randomUUID().toString(), clock,
                new DefaultWorkspacePolicies(stores.templates()), stores.facts(), List.of(), WorkspaceBrowseBudget.defaults(), System::nanoTime,
                grants, descriptors, conditions);
    }

    Optional<ResourceDescriptor> readDescriptor(ResourceRef ref, boolean current) {
        if (!descriptor.supports(ref.type())) return Optional.empty();
        return jdbc.query("SELECT * FROM test_model WHERE id=? AND tenant_id=?" + (current ? " FOR UPDATE" : ""),
                (row, n) -> new ResourceDescriptor(ref, new ResourceOwnership(row.getString("workspace_id") == null ? ResourceOwnershipTypeEnum.TENANT : ResourceOwnershipTypeEnum.WORKSPACE, row.getString("tenant_id"), row.getString("workspace_id")),
                        row.getString("state"), row.getLong("version"), row.getString("created_by")), ref.resourceId(), ref.tenantId()).stream().findFirst();
    }

    TrustedActor actor(String id) {
        return new TrustedActor(principals.get(id), now.get());
    }

    CommandMeta meta(String key) {
        return new CommandMeta(key, "acl-test");
    }

    AccessRequest request(Action action) {
        return new AccessRequest(scope, resource, action, "acl-test");
    }

    boolean allowed(TrustedActor actor, Action action) {
        return services.authorization().check(actor, request(action)).allowed();
    }

    ResourceAccess root() {
        return grants.findAccess(resource).orElseThrow();
    }

    ResourceAccess register() {
        return tx.required(() -> {
            jdbc.update("INSERT INTO test_model VALUES(?,?,?,'ACTIVE',0,'alice')", resource.resourceId(), scope.tenantId(), scope.workspaceId());
            return services.resources().registerCreated(alice, descriptor.findCurrent(resource).orElseThrow(), meta("register"));
        });
    }

    ResourceAccessCommands.GrantResource grantCommand(String key, long version, String recipient, Set<Action> actions) {
        return new ResourceAccessCommands.GrantResource(meta(key), scope, resource, version, new GrantRecipient.Subject(recipient), actions, null);
    }

    CommandReceipt<ResourceAccessViews.GrantResult> give(String key, String target, Set<Action> actions) {
        return services.resources().grant(alice, grantCommand(key, root().aclVersion(), target, actions));
    }

    long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    void revoke(ResourceAccessViews.GrantView grant, String key) {
        services.resources().revoke(alice, new ResourceAccessCommands.RevokeGrant(meta(key), scope, resource, grant.id(), root().aclVersion(), grant.version()));
    }

    private ArticleWritingService writingService() throws Exception {
        String ddl = Files.readString(Path.of("../arte-article/scripts/arte-article-ac0-ddl-mysql.sql"));
        ddl = articleDdlForTestDatabase(ddl);
        // H2 2.4 的 IN CHECK 保留创建会话。保持其打开，同时使用独立连接验证事务竞争。
        articleSchemaSession = source.getConnection();
        ScriptUtils.executeSqlScript(articleSchemaSession, new ByteArrayResource(ddl.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var store = new ArticleJdbcStore(new ArticlePersistenceContext(source, tx));
        store.verifySchema();
        var access = new ArticleResourceAccess(store, tx);
        services = graph(stores.audit(), List.of(access), List.of(access));
        return new ArticleWritingService(store, new ArticleDocumentCodec(ArticleContentLimits.defaults()), access,
                services.authorization(), services.writeGuard(), services.resources(), tx, identity, stores.receipts(),
                stores.outbox(), stores.audit(), () -> UUID.randomUUID().toString(), clock);
    }

    private ArticleWritingService reconnectArticleWriter() {
        var connection = new DriverManagerDataSource(source.getUrl(), source.getUsername(), source.getPassword());
        var runner = new JdbcPublicTransactionRunner(connection, new DataSourceTransactionManager(connection), 15);
        var persistence = new PlatformServiceTestFactory(connection, runner, new PlatformJson(), null);
        var articles = new ArticleJdbcStore(new ArticlePersistenceContext(connection, runner));
        articles.verifySchema();
        var access = new ArticleResourceAccess(articles, runner);
        IdentityProvider identities = new IdentityProvider() {
            public Optional<Principal> resolveAuthenticatedName(String name) {
                return findBySubjectId(name);
            }

            public Optional<Principal> findBySubjectId(String subject) {
                return Optional.ofNullable(principals.get(subject));
            }

            public Optional<Principal> findCurrentBySubjectId(String subject) {
                runner.requireActive();
                return findBySubjectId(subject);
            }
        };
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var workspace = new DefaultWorkspaceServices(identities, runner, persistence.tenants(), persistence.workspaces(),
                persistence.tenantMembers(), persistence.workspaceMembers(), persistence.policies(), persistence.preferences(),
                persistence.receipts(), persistence.outbox(), persistence.audit(), ids, clock,
                new DefaultWorkspacePolicies(persistence.templates()), persistence.facts(), List.of(),
                WorkspaceBrowseBudget.defaults(), System::nanoTime, persistence.grants(), List.of(access), List.of(access));
        return new ArticleWritingService(articles, new ArticleDocumentCodec(ArticleContentLimits.defaults()), access,
                workspace.authorization(), workspace.writeGuard(), workspace.resources(), runner, identities, persistence.receipts(),
                persistence.outbox(), persistence.audit(), ids, clock);
    }

    private record OrganizationFixture(ArticleWritingService writing, ArticleCollectionService collections,
                                       ArticleOrganizationService organization, ArticleSharingService sharing,
                                       ArticleOrganizationStore store) {
    }

    private OrganizationFixture organizationFixture() throws Exception {
        writingService();
        String ddl = Files.readString(Path.of("../arte-article/scripts/arte-article-ac2-ddl-mysql.sql"));
        ddl = articleDdlForTestDatabase(ddl);
        ScriptUtils.executeSqlScript(articleSchemaSession, new ByteArrayResource(ddl.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        ArticlePersistenceContext context = new ArticlePersistenceContext(source, tx);
        ArticleJdbcStore articles = new ArticleJdbcStore(context);
        ArticleOrganizationStore org = new ArticleOrganizationStore(context);
        org.verifySchema();
        ArticleSharingStore shareStore = new ArticleSharingStore(context);
        ArticleResourceAccess access = new ArticleResourceAccess(articles, tx, org, shareStore, clock);
        services = graph(stores.audit(), List.of(access), List.of(access));
        ArticleOrganizationCommands commands = new ArticleOrganizationCommands(services.authorization(),
                services.writeGuard(), tx, identity, stores.receipts(), stores.outbox(), stores.audit(),
                () -> UUID.randomUUID().toString(), clock);
        ArticleSharingService sharing = new ArticleSharingService(org, shareStore, articles, services.authorization(),
                services.resources(), identity, commands, tx);
        ArticleDocumentCodec codec = new ArticleDocumentCodec(ArticleContentLimits.defaults());
        ArticleWritingService writing = new ArticleWritingService(articles, codec, access, services.authorization(),
                services.writeGuard(), services.resources(), tx, identity, stores.receipts(), stores.outbox(), stores.audit(),
                () -> UUID.randomUUID().toString(), clock, sharing);
        return new OrganizationFixture(writing, new ArticleCollectionService(org, services.authorization(),
                services.resources(), access, commands, tx, sharing),
                new ArticleOrganizationService(org, articles, access, services.authorization(), services.resources(),
                        services.resources(), services.resources(), stores.workspaceMembers(), sharing, commands, tx, codec, stores.outbox()),
                sharing, org);
    }

    private String articleDdlForTestDatabase(String ddl) {
        if (mysql != null) {
            return ddl;
        }
        return ddl.replace(" character set ascii collate ascii_bin", "")
                .replaceAll("(?im)^\\h*engine\\h*=.*\\R", "")
                .replace("json_valid(canonical_json)", "canonical_json is json");
    }

    private AnnotationConfigApplicationContext governanceContext() throws Exception {
        return governanceContext(false);
    }

    private AnnotationConfigApplicationContext governanceContext(boolean collaboration) throws Exception {
        String ddl = Files.readString(Path.of("../arte-article/scripts/arte-article-ac9-ddl-mysql.sql"));
        ScriptUtils.executeSqlScript(articleSchemaSession, new ByteArrayResource(articleDdlForTestDatabase(ddl).getBytes(StandardCharsets.UTF_8)));
        return articleContext(Map.of("arte.article.writing.enabled", "true", "arte.article.organization.enabled", "true",
                "arte.article.governance.enabled", "true", "arte.article.collaboration.enabled", Boolean.toString(collaboration)));
    }

    @Test
    void articleGovernancePinsTemplatesLinksAndReviewsWhileRecheckingAccess() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        String sourceId = createArticle(fixture, "模板初稿").resourceId();
        String originId = createArticle(fixture, "引用文章").resourceId();
        ArticleWriting.Target source = new ArticleWriting.Target(scope, sourceId);
        ArticleWriting.Target origin = new ArticleWriting.Target(scope, originId);
        ArticleGovernance.Fixed fixedSource = new ArticleGovernance.Fixed(source, 1, null);
        resource = new ResourceRef(scope.tenantId(), ARTICLE, sourceId);
        var reviewerGrants = give("source-reviewer", "bob", Set.of(ARTICLE_READ, ARTICLE_COMMENT)).value().grants();
        give("replacement-reviewer", "carol", Set.of(ARTICLE_READ, ARTICLE_COMMENT));
        try (var context = governanceContext()) {
            var governance = context.getBean(ArticleGovernanceService.class);
            var mvc = MockMvcBuilders.standaloneSetup(context.getBean(ArticleCapabilitiesController.class)).build();
            mvc.perform(get("/arte/article/capabilities").contextPath("/arte")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.implementationStage").value("AC9"))
                    .andExpect(jsonPath("$.data.capabilities.governance").value(true));
            var template = governance.registerTemplate(alice, new ArticleGovernance.CreateTemplate(fixedSource, "写作模板"),
                    meta("create-fixed-template")).value();
            var review = governance.requestReview(alice, new ArticleGovernance.RequestReview(fixedSource, "bob", "验证内容"),
                    meta("review-fixed-source")).value();
            assertEquals(1, governance.inbox(bob, scope).size());
            governance.link(alice, new ArticleGovernance.CreateLink(new ArticleGovernance.Fixed(origin, 1, "p1"),
                    new ArticleGovernance.Fixed(source, 1, "p1")), meta("link-fixed-anchor"));
            assertTrue(governance.links(bob, source).incoming().isEmpty());
            assertEquals(1, governance.links(alice, source).incoming().size());
            fixture.writing().save(alice, new ArticleContracts.Save(meta("advance-template-source"), scope, sourceId, 1,
                    ArticleContracts.SaveReason.MANUAL_SAVE, "模板新版", articleDocument("不同正文")));
            assertEquals(ArticleGovernance.LinkState.SOURCE_UPDATED, governance.links(alice, origin).outgoing().getFirst().state());
            var use = new ArticleGovernance.UseTemplate(scope, template.id(), template.version(), "私有副本");
            var cloned = governance.useTemplate(alice, use, meta("use-template")).value();
            assertEquals(cloned, governance.useTemplate(alice, use, meta("use-template")).value());
            assertEquals(1, count("arte_article_copy_decision"));
            ArticleWriting.Target destination = new ArticleWriting.Target(scope, cloned.articleId());
            assertTrue(fixture.writing().get(alice, destination).document().canonicalJson().contains("模板初稿"));
            assertEquals(ArticleErrorCode.NOT_FOUND,
                    assertThrows(ArticleFailure.class, () -> fixture.writing().get(bob, destination)).code());
            var ordinaryCopy = context.getBean(ArticleOrganizationService.class).copy(alice, source, meta("ordinary-approved-copy"),
                    1, null, "普通副本", null).value();
            assertNotEquals(cloned.articleId(), ordinaryCopy.articleId());
            assertEquals(2, count("arte_article_copy_decision"));
            var approve = new ArticleGovernance.UpdateReview(source, review.id(), review.version(),
                    ArticleGovernance.ReviewAction.APPROVE, null, "批准固定版本");
            assertThrows(ArticleFailure.class, () -> governance.updateReview(alice, approve, meta("unauthorized-approval")));
            governance.updateReview(bob, approve, meta("approve-fixed-revision"));
            var approved = governance.reviews(alice, source).getFirst();
            assertEquals(ArticleGovernance.ReviewState.APPROVED, approved.review().state());
            assertEquals(1, approved.review().fixed().revisionNo());
            assertFalse(approved.currentRevision());
            assertEquals("批准固定版本", approved.notes().getFirst().body());
            var pending = governance.requestReview(alice, new ArticleGovernance.RequestReview(
                    new ArticleGovernance.Fixed(source, 2, null), "bob", "复核新正文"), meta("review-new-source")).value();
            for (var grant : reviewerGrants) {
                revoke(grant, "revoke-reviewer-" + grant.id());
            }
            assertTrue(governance.inbox(bob, scope).isEmpty());
            assertTrue(governance.templates(bob, scope).isEmpty());
            var reassigned = governance.updateReview(alice, new ArticleGovernance.UpdateReview(source, pending.id(), pending.version(),
                    ArticleGovernance.ReviewAction.REASSIGN, "carol", "接替失权的审阅人"), meta("reassign-review")).value();
            assertEquals(ArticleGovernance.NoticeKind.REVIEW_REASSIGNED, governance.inbox(carol, scope).getFirst().kind());
            governance.updateReview(alice, new ArticleGovernance.UpdateReview(source, reassigned.id(), reassigned.version(),
                    ArticleGovernance.ReviewAction.CANCEL, null, ""), meta("cancel-reassigned-review"));
            assertEquals(ArticleGovernance.ReviewState.CANCELLED, governance.reviews(carol, source).stream()
                    .filter(value -> value.review().id().equals(pending.id())).findFirst().orElseThrow().review().state());
            resource = new ResourceRef(scope.tenantId(), ARTICLE, originId);
            give("origin-reader", "bob", Set.of(ARTICLE_READ));
            var unavailable = governance.links(bob, origin).outgoing().getFirst();
            assertEquals(ArticleGovernance.LinkState.UNAVAILABLE, unavailable.state());
            assertNull(unavailable.source());
            assertNull(unavailable.otherTitle());
        }
    }

    @Test
    void articleGovernanceRemindersAreDeduplicatedAndWritingPreferencesRequireOptIn() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        String id = createArticle(fixture, "定期维护").resourceId();
        String sourceId = createArticle(fixture, "维护资料").resourceId();
        ArticleWriting.Target target = new ArticleWriting.Target(scope, id);
        ArticleWriting.Target source = new ArticleWriting.Target(scope, sourceId);
        try (var context = governanceContext()) {
            var governance = context.getBean(ArticleGovernanceService.class);
            governance.link(alice, new ArticleGovernance.CreateLink(new ArticleGovernance.Fixed(target, 1, null),
                    new ArticleGovernance.Fixed(source, 1, null)), meta("maintenance-source"));
            governance.maintain(alice, new ArticleGovernance.ChangeMaintenance(target, 0, "alice", "仅内部",
                    Instant.parse("2000-01-01T00:00:00Z"), 1L), meta("set-maintenance"));
            assertEquals(ArticleGovernance.MaintenanceState.EXPIRED, governance.maintenance(alice, target).state());
            governance.processMaintenanceReminders();
            assertEquals(1, count("arte_article_inbox"));
            var first = governance.inbox(alice, scope).getFirst();
            assertEquals(ArticleGovernance.NoticeKind.MAINTENANCE_DUE, first.kind());
            assertEquals(List.of(first), governance.inbox(alice, scope));
            governance.readNotice(alice, new ArticleGovernance.MarkRead(scope, first.id()));
            assertNotNull(governance.inbox(alice, scope).getFirst().readAt());
            var writing = context.getBean(ArticleWritingService.class);
            for (int version = 1; version <= 2; version++) {
                writing.save(alice, new ArticleContracts.Save(meta("maintenance-change-" + version), scope, sourceId, version,
                        ArticleContracts.SaveReason.AUTO_SAVE, "资料变更", articleDocument("变更 " + version)));
                assertTrue(governance.maintenance(alice, target).sourceChanged());
                assertEquals(1, governance.inbox(alice, scope).stream()
                        .filter(notice -> notice.kind() == ArticleGovernance.NoticeKind.SOURCE_CHANGED).count());
            }
            var profile = new ArticleGovernance.Profile(true, "审慎表达", "中文", "", "", "", false);
            var terms = new ArticleGovernance.WorkspaceTerms(true, "空间统一术语", "保留数字", "处理前核对敏感信息", false);
            governance.saveProfile(alice, new ArticleGovernance.ChangeProfile(scope, 0, profile), meta("save-personal-profile"));
            governance.saveTerms(alice, new ArticleGovernance.ChangeTerms(scope, 0, terms), meta("save-workspace-terms"));
            assertFalse(governance.guidance(alice, scope, false).contains("审慎表达"));
            assertTrue(governance.guidance(alice, scope, true).contains("审慎表达"));
            assertTrue(governance.guidance(bob, scope, true).contains("空间统一术语"));
            assertFalse(governance.guidance(bob, scope, true).contains("审慎表达"));
            assertThrows(PlatformException.class, () -> governance.saveTerms(bob,
                    new ArticleGovernance.ChangeTerms(scope, 1, terms), meta("unauthorized-terms")));
        }
    }

    @Test
    void articleGovernancePublicationPolicyRequiresApprovalOfTheExactRevision() throws Exception {
        CollaborationFixture fixture = collaborationFixture();
        allowArticleFiles();
        LinkRules links = new LinkRules(Duration.ofHours(2), false, true);
        fixture.deliveries().changePolicy(alice, scope, meta("governance-tenant-delivery"), true, 0, true, true, links, Set.of());
        fixture.deliveries().changePolicy(alice, scope, meta("governance-space-delivery"), false, 0, true, true, links, Set.of());
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("governance-publish-article"), scope, null,
                "第一版", articleDocument("已审正文"))).value().articleId();
        resource = new ResourceRef(scope.tenantId(), ARTICLE, id);
        give("publication-reviewer", "bob", Set.of(ARTICLE_READ, ARTICLE_COMMENT));
        ArticleWriting.Target target = new ArticleWriting.Target(scope, id);
        Container source = new Container(scope, resource);
        List<ItemSelection> first = List.of(new ItemSelection(id, 1, null));
        try (var context = governanceContext(true)) {
            var governance = context.getBean(ArticleGovernanceService.class);
            var delivery = context.getBean(ArticleDeliveryService.class);
            var rules = new ArticleGovernance.WorkspaceTerms(false, "", "", "", true);
            governance.saveTerms(alice, new ArticleGovernance.ChangeTerms(scope, 0, rules), meta("require-public-review"));
            assertEquals(ArticleErrorCode.REVIEW_REQUIRED, assertThrows(ArticleFailure.class,
                    () -> delivery.preview(alice, source, DeliveryKind.PUBLICATION, DeliveryMode.FIXED, null, first)).code());
            var request = governance.requestReview(alice, new ArticleGovernance.RequestReview(new ArticleGovernance.Fixed(target, 1, null),
                    "bob", ""), meta("publication-review-request")).value();
            governance.updateReview(bob, new ArticleGovernance.UpdateReview(target, request.id(), request.version(),
                    ArticleGovernance.ReviewAction.APPROVE, null, ""), meta("publication-approval"));
            var published = delivery.create(alice, meta("publish-approved"), source, DeliveryKind.PUBLICATION,
                    DeliveryMode.FIXED, null, "", first).receipt().value();
            fixture.writing().save(alice, new ArticleContracts.Save(meta("new-unreviewed-content"), scope, id, 1,
                    ArticleContracts.SaveReason.MANUAL_SAVE, "第二版", articleDocument("未经审阅的正文")));
            assertEquals(ArticleErrorCode.REVIEW_REQUIRED, assertThrows(ArticleFailure.class, () -> delivery.change(alice,
                    meta("publish-unreviewed"), source, DeliveryKind.PUBLICATION, published.id(), published.version(), "update",
                    DeliveryMode.FIXED, List.of(new ItemSelection(id, 2, null)), null)).code());
            assertEquals(1, delivery.content(DeliveryKind.PUBLICATION, published.id(), null).items().getFirst().revisionNo());
        }
    }

    @Test
    void articleAutomationDraftRequiresConfirmedResultAndUsesTheExistingPrivateBranch() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        String id = createArticle(fixture, "自动化正文").resourceId();
        ArticleWriting.Target target = new ArticleWriting.Target(scope, id);
        var initial = fixture.writing().get(alice, target);
        var persistence = new ArticlePersistenceContext(source, tx);
        var articles = new ArticleJdbcStore(persistence);
        var sourceAdapter = new ArticleAiContextAdapter(articles, services.authorization(), services.writeGuard(), identity, tx, clock);
        var drafts = new ArticleAutomationDrafts(fixture.writing(), sourceAdapter, articles, services.writeGuard(), tx);
        var fixed = new ResourceVersionRef(ARTICLE.value(), id, "1", null, null, ContentDigests.sha256(initial.document().canonicalJson()));
        var budget = new Money(BigDecimal.ONE, Currency.getInstance("CNY"));
        var intent = new Automation.Start(Automation.Kind.DRAFTING, null, fixed, List.of(),
                new DefinitionRef("capability", "text", "1"), new DefinitionRef("binding", "model", "1"), "budget", budget,
                100, 50, 3, 4, 180, "起草", "");
        var run = new Automation.Run("a".repeat(64), "b".repeat(64), 4, intent, now.get().plusSeconds(180),
                Automation.State.COMPLETED, List.of(), null, null, budget, new DefinitionRef("rate", "rate", "1"),
                null, null, new DefinitionRef("workflow", "article-drafting", "1"), null);
        var context = new ExecutionContext("execution", "trace", new ExecutionAuthorization(
                new ExecutionPrincipal("alice", "alice", ExecutionPrincipal.Kind.USER), scope.tenantId(), scope.workspaceId(),
                Set.of("ai:read"), "grant"), now.get().plusSeconds(30), null, null, null, null);
        var output = new Automation.Output("invoke", "result", "c".repeat(64), "待审追加文字", List.of(fixed));
        assertEquals(ArticleErrorCode.SOURCE_CHANGED, assertThrows(ArticleFailure.class, () -> drafts.save(alice, target,
                initial.article().articleVersion(), run, output, "d".repeat(64), context)).code());
        var saved = drafts.save(alice, target, initial.article().articleVersion(), run, output, output.digest(), context);
        assertEquals(saved.operationId(), drafts.save(alice, target, initial.article().articleVersion(), run, output, output.digest(), context).operationId());
        assertEquals(1, count("arte_article_draft"));
        assertEquals(initial.document(), fixture.writing().get(alice, target).document());
        assertTrue(fixture.writing().draft(alice, target, saved.value().draftId()).document().canonicalJson().contains("待审追加文字"));
    }

    private record CollaborationFixture(ArticleWritingService writing, ArticleCollaborationService collaboration,
                                        ArticleAttachmentService attachments, ArticleDeliveryService deliveries,
                                        ArticleFileExchangeService files, ArticleSearchService search,
                                        ArticleProjectionService projection, ArticleSearchStore searchStore) {
    }

    private void collaborationSchema() throws Exception {
        String ddl = Files.readString(Path.of("../arte-article/scripts/arte-article-ac3-ddl-mysql.sql"));
        ddl = articleDdlForTestDatabase(ddl);
        ScriptUtils.executeSqlScript(articleSchemaSession, new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8)));
    }

    private CollaborationFixture collaborationFixture() throws Exception {
        return collaborationFixture(null);
    }

    private CollaborationFixture collaborationFixture(ArticlePrivateObjectStore objects) throws Exception {
        return collaborationFixture(objects, null);
    }

    private CollaborationFixture collaborationFixture(ArticlePrivateObjectStore objects, ArticleSearchIndex index) throws Exception {
        organizationFixture();
        collaborationSchema();
        ArticlePersistenceContext context = new ArticlePersistenceContext(source, tx);
        ArticleSearchStore searchStore = null;
        if (index != null) {
            String sql = Files.readString(Path.of("../arte-article/scripts/arte-article-ac4-ddl-mysql.sql"));
            ScriptUtils.executeSqlScript(articleSchemaSession, new ByteArrayResource(articleDdlForTestDatabase(sql).getBytes(StandardCharsets.UTF_8)));
            searchStore = new ArticleSearchStore(context);
            searchStore.verifySchema();
        }
        ArticleJdbcStore articles = new ArticleJdbcStore(context, searchStore);
        ArticleOrganizationStore organization = new ArticleOrganizationStore(context);
        ArticleSharingStore shareStore = new ArticleSharingStore(context);
        ArticleCollaborationStore collaboration = new ArticleCollaborationStore(context, searchStore);
        collaboration.verifySchema();
        ArticleDeliveryStore deliveryStore = new ArticleDeliveryStore(context, searchStore);
        ArticleAttachmentStore attachmentStore = new ArticleAttachmentStore(context);
        ArticleResourceAccess access = new ArticleResourceAccess(articles, tx, organization, shareStore, clock, attachmentStore);
        services = graph(stores.audit(), List.of(access), List.of(access));
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        ArticleOrganizationCommands commands = new ArticleOrganizationCommands(services.authorization(), services.writeGuard(), tx,
                identity, stores.receipts(), stores.outbox(), stores.audit(), ids, clock);
        ArticleSharingService sharing = new ArticleSharingService(organization, shareStore, articles, services.authorization(),
                services.resources(), identity, commands, tx);
        ArticleDocumentCodec codec = new ArticleDocumentCodec(ArticleContentLimits.defaults(), true);
        ArticleAttachmentService attachments = new ArticleAttachmentService(attachmentStore, articles, commands, access, services.resources(), tx, objects);
        ArticleDeliveryService deliveries = new ArticleDeliveryService(deliveryStore, articles, organization, attachments, commands,
                tx, stores.workspaces(), stores.tenants(), services.writeGuard(), services.resources(), identity);
        ArticleWritingService writing = new ArticleWritingService(articles, codec, access, services.authorization(), services.writeGuard(),
                services.resources(), tx, identity, stores.receipts(), stores.outbox(), stores.audit(), ids, clock, sharing, attachments, deliveryStore);
        ArticleOrganizationService organizationService = new ArticleOrganizationService(organization, articles,
                access, services.authorization(), services.resources(), services.resources(), services.resources(),
                stores.workspaceMembers(), sharing, commands, tx, codec, stores.outbox(), attachments, deliveryStore);
        var locks = new WorkspaceGovernanceLocks(tx, stores.tenants(), stores.workspaces(), stores.tenantMembers(),
                stores.workspaceMembers(), stores.preferences());
        return new CollaborationFixture(writing, new ArticleCollaborationService(collaboration, articles, organization, deliveryStore,
                commands, services.resources(), tx), attachments, deliveries, new ArticleFileExchangeService(new ArticleExportStore(context),
                articles, writing, attachments, codec, commands, tx, services.writeGuard(), identity, organizationService, deliveries, locks),
                new ArticleSearchService(articles, deliveryStore, deliveries, searchStore, services.authorization(), tx, index),
                new ArticleProjectionService(searchStore, articles, deliveryStore, commands, tx, stores.workspaces(), index), searchStore);
    }

    private static final class TestArticleIndex implements ArticleSearchIndex {
        private final Map<List<Object>, Projection> documents = new HashMap<>();
        private boolean unavailable;

        @Override
        public void put(String generation, Projection projection) {
            documents.merge(List.of(generation, projection.kind(), projection.id()), projection,
                    (old, next) -> old.sourceVersion() > next.sourceVersion() ? old : next);
        }

        @Override
        public Set<Ref> match(String generation, ArticleSearch.Kind kind, Scope scope, List<String> ids, String keyword) {
            if (unavailable) {
                throw new IllegalStateException();
            }
            Set<Ref> matches = new HashSet<>();
            for (String id : ids) {
                Projection found = documents.get(List.of(generation, kind, id));
                if (found != null && found.scope().equals(scope) && found.items().stream()
                        .anyMatch(text -> text.title().contains(keyword) || text.body().contains(keyword))) {
                    matches.add(new Ref(id, found.contentVersion()));
                }
            }
            return matches;
        }

        @Override
        public void refresh(String generation) {
            assertTrue(documents.keySet().stream().anyMatch(key -> key.getFirst().equals(generation)));
        }
    }

    @Test
    void articleSearchAndNoticesCheckCurrentScopeAclAndPublicGeneration() throws Exception {
        TestArticleIndex index = new TestArticleIndex();
        CollaborationFixture fixture = collaborationFixture(null, index);
        allowArticleFiles();
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("search-doc"), scope, null,
                "标题", articleDocument("带有检索词的段落"))).value().articleId();
        String hidden = fixture.writing().create(alice, new ArticleContracts.Create(meta("hidden-search-doc"), scope, null,
                "私密检索词", articleDocument("私密检索词"))).value().articleId();
        ArticleWriting.Target target = new ArticleWriting.Target(scope, id);
        resource = new ResourceRef(scope.tenantId(), ARTICLE, id);
        ArticleSearch.Query sql = new ArticleSearch.Query(List.of(), "检索词", null, 20, ArticleSearch.Mode.SQL, null, null);
        ArticleSearch.Query indexed = new ArticleSearch.Query(List.of(), "检索词", null, 20, ArticleSearch.Mode.INDEXED, null, null);
        var authorLookup = new ArticleSearch.AuthorsQuery(List.of(scope), null, null, "alice", null, 1);
        assertTrue(fixture.search().query(bob, sql).items().isEmpty());
        assertTrue(fixture.search().authors(bob, authorLookup, Optional::of).items().isEmpty());
        assertThrows(ArticleFailure.class, () -> fixture.search().notices(bob, target, 0L));
        var grant = give("search-doc-read", "bob", Set.of(ARTICLE_READ)).value().grants().getFirst();
        assertEquals("alice", fixture.search().authors(bob, authorLookup, Optional::of).items().getFirst().value());
        ArticleSearch.Match match = fixture.search().query(bob, sql).items().getFirst();
        assertEquals(id, match.article().articleId());
        assertNotEquals(hidden, match.article().articleId());
        assertNotNull(match.nodeId());
        assertTrue(match.excerpt().contains("检索词"));
        long notice = fixture.search().notices(bob, target, null).next();
        fixture.projection().poll();
        assertEquals(1, fixture.search().query(bob, indexed).items().size());
        index.unavailable = true;
        assertEquals(ArticleSearch.Mode.SQL, fixture.search().query(bob, indexed).mode());
        index.unavailable = false;
        fixture.deliveries().changePolicy(alice, scope, meta("search-tenant"), true, 0, true, false, null, Set.of());
        fixture.deliveries().changePolicy(alice, scope, meta("search-space"), false, 0, true, false, null, Set.of());
        Container container = new Container(scope, resource);
        Delivery published = fixture.deliveries().create(alice, meta("search-publish"), container, DeliveryKind.PUBLICATION,
                DeliveryMode.FIXED, null, "", List.of(new ItemSelection(id, 1, null))).receipt().value();
        now.set(now.get().plusSeconds(1));
        var secondSource = new Container(scope, new ResourceRef(scope.tenantId(), ARTICLE, hidden));
        Delivery later = fixture.deliveries().create(alice, meta("search-publish-later"), secondSource, DeliveryKind.PUBLICATION,
                DeliveryMode.FIXED, null, "", List.of(new ItemSelection(hidden, 1, null))).receipt().value();
        var recent = fixture.search().recentPublications(null, 1);
        assertEquals(later.id(), recent.items().getFirst().publicationId());
        assertEquals(published.id(), fixture.search().recentPublications(recent.nextCursor(), 1).items().getFirst().publicationId());
        fixture.deliveries().change(alice, meta("revoke-later"), secondSource, DeliveryKind.PUBLICATION,
                later.id(), later.version(), "revoke", null, List.of(), null);
        fixture.projection().poll();
        assertEquals(published.id(), fixture.search().publicQuery("检索词", null, 20, true).items().getFirst().publicationId());
        fixture.writing().save(alice, new ArticleContracts.Save(meta("replace-search"), scope, id, 1,
                ArticleContracts.SaveReason.MANUAL_SAVE, "新标题", articleDocument("替换正文")));
        assertTrue(fixture.search().query(bob, indexed).items().isEmpty());
        assertEquals("REVISION", fixture.search().notices(bob, target, notice).items().getFirst().kind());
        assertEquals(1, fixture.search().publicQuery("检索词", null, 20, true).items().size());
        assertEquals("标题", fixture.search().recentPublications(null, 20).items().getFirst().title());
        fixture.deliveries().change(alice, meta("remove-from-search"), container, DeliveryKind.PUBLICATION,
                published.id(), published.version(), "revoke", null, List.of(), null);
        assertTrue(fixture.search().publicQuery("检索词", null, 20, true).items().isEmpty());
        assertTrue(fixture.search().recentPublications(null, 20).items().isEmpty());
        revoke(grant, "revoke-search-doc");
        assertTrue(fixture.search().authors(bob, authorLookup, Optional::of).items().isEmpty());
        assertThrows(ArticleFailure.class, () -> fixture.search().notices(bob, target, notice));
        assertTrue(fixture.search().query(bob, new ArticleSearch.Query(List.of(scope), "替换正文", null, 20,
                ArticleSearch.Mode.SQL, null, null)).items().isEmpty());
        fixture.collaboration().trash(alice, scope, meta("trash-search-doc"),
                List.of(new ArticleCollaborationService.TrashItem(id, 2)));
        fixture.projection().poll();
        assertTrue(index.documents.get(List.of("initial", ArticleSearch.Kind.PRIVATE, id)).tombstone());
        assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM arte_article_revision WHERE article_id=?", Long.class, id));
        fixture.collaboration().restore(alice, target, meta("restore-search-doc"), 3, null);
        fixture.projection().poll();
        assertFalse(index.documents.get(List.of("initial", ArticleSearch.Kind.PRIVATE, id)).tombstone());
    }

    @Test
    void articleProjectionFencesExpiredWorkAndSwitchesOnlyAfterRebuildVerification() throws Exception {
        TestArticleIndex index = new TestArticleIndex();
        CollaborationFixture fixture = collaborationFixture(null, index);
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("rebuild-doc"), scope, null,
                "索引重建", articleDocument("待重建正文"))).value().articleId();
        ArticleSearchStore store = fixture.searchStore();
        var candidate = tx.readOnly(() -> store.due(now.get())).getFirst();
        var first = tx.required(() -> store.claim(candidate, now.get())).orElseThrow();
        now.set(now.get().plusSeconds(46));
        var reclaim = tx.readOnly(() -> store.due(now.get())).getFirst();
        var second = tx.required(() -> store.claim(reclaim, now.get())).orElseThrow();
        assertTrue(second.fence() > first.fence());
        tx.required(() -> {
            store.finish(first, first.sourceVersion(), now.get());
            return null;
        });
        assertEquals(1, fixture.projection().status(alice, scope).pending());
        now.set(now.get().plusSeconds(46));
        fixture.projection().poll();
        assertEquals(0, fixture.projection().status(alice, scope).pending());
        assertThrows(PlatformException.class, () -> fixture.projection().manage(bob, scope, meta("unauthorized-rebuild"), "start", 0));
        var started = fixture.projection().manage(alice, scope, meta("start-rebuild"), "start", 0).value();
        assertEquals("initial", started.activeGeneration());
        var paused = fixture.projection().manage(alice, scope, meta("pause-rebuild"), "pause", started.version()).value();
        fixture.projection().poll();
        assertEquals("PAUSED", fixture.projection().status(alice, scope).rebuild().state());
        fixture.projection().manage(alice, scope, meta("resume-rebuild"), "resume", paused.version());
        fixture.projection().poll();
        assertEquals("initial", fixture.projection().status(alice, scope).rebuild().activeGeneration());
        fixture.projection().poll();
        now.set(now.get().plusSeconds(6));
        fixture.projection().poll();
        var rebuilt = fixture.projection().status(alice, scope).rebuild();
        assertEquals(started.buildGeneration(), rebuilt.activeGeneration());
        assertEquals("READY", rebuilt.state());
        assertEquals(id, fixture.search().query(alice, new ArticleSearch.Query(List.of(scope), "待重建", null, 20,
                ArticleSearch.Mode.INDEXED, null, null)).items().getFirst().article().articleId());
    }

    @Test
    void articleClosureChecksStorageWithoutMutatingRetainedRecordsAndFailsOnMissingTables() throws Exception {
        CollaborationFixture fixture = collaborationFixture(null, new TestArticleIndex());
        allowArticleFiles();
        fixture.writing().create(alice, new ArticleContracts.Create(meta("retained-doc"), scope, null,
                "保留", articleDocument("保留正文")));
        fixture.projection().poll();
        ArticleWorkspaceClosureInspector inspector = new ArticleWorkspaceClosureInspector(new ArticlePersistenceContext(source, tx));
        var ready = inspector.inspect(scope);
        assertEquals(1L, ready.retainedResources().get("revisions"));
        assertTrue(ready.blockers().isEmpty());
        fixture.attachments().ticket(alice, scope, meta("unfinished-ticket"), "a.png", "image/png", 10, "0".repeat(64));
        var blocked = inspector.inspect(scope);
        assertTrue(blocked.blockers().stream().anyMatch(blocker -> blocker.code().equals("UPLOAD_IN_PROGRESS") && blocker.retryable()));
        assertEquals(1, count("arte_article_revision"));
        jdbc.execute("DROP TABLE arte_article_notice");
        assertTrue(inspector.inspect(scope).blockers().stream()
                .anyMatch(blocker -> blocker.code().equals("ARTICLE_AUTHORITY_UNAVAILABLE") && !blocker.retryable()));
    }

    @Test
    void articleSearchAssemblesSqlHttpAndNoticesWithoutElasticsearch() throws Exception {
        CollaborationFixture fixture = collaborationFixture(null, new TestArticleIndex());
        allowFolderCreation();
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("search-http-doc"), scope, null,
                "搜索装配", articleDocument("搜索 HTTP 正文"))).value().articleId();
        try (AnnotationConfigApplicationContext context = articleContext(Map.of(
                "arte.article.writing.enabled", "true", "arte.article.organization.enabled", "true",
                "arte.article.collaboration.enabled", "true", "arte.article.search.enabled", "true"))) {
            assertTrue(context.getBeansOfType(ArticleWorkspaceClosureInspector.class).isEmpty());
            var mvc = MockMvcBuilders.standaloneSetup(context.getBean(ArticleSearchController.class),
                            context.getBean(ArticleCapabilitiesController.class), context.getBean(ArticlePublicSearchController.class))
                    .setControllerAdvice(new ArticleWritingErrors()).build();
            mvc.perform(get("/arte/article/capabilities").contextPath("/arte")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.implementationStage").value("AC4"))
                    .andExpect(jsonPath("$.data.capabilities.keywordSearch").value(true))
                    .andExpect(jsonPath("$.data.capabilities.esProjection").value(false));
            mvc.perform(asyncDispatch(mvc.perform(get("/arte/article-public/recent").contextPath("/arte")).andReturn()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
            var queries = context.getBean(ArticleWritingQueries.class);
            org.mockito.Mockito.when(queries.searchSql(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() -> context.getBean(ArticleSearchService.class)
                            .query(alice, call.getArgument(1))));
            var keywordSearch = mvc.perform(post("/arte/article/search/query").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"workspaceFilters":[],"keyword":"搜索","limit":20,"mode":"SQL"}
                                    """)).andReturn();
            mvc.perform(asyncDispatch(keywordSearch)).andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].article.articleId").value(id));
            var titleSearch = mvc.perform(post("/arte/article/search/query").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"workspaceFilters":[],"keyword":"HTTP","limit":20,"titleOnly":true}
                                    """)).andReturn();
            mvc.perform(asyncDispatch(titleSearch)).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
            var authorSearch = mvc.perform(post("/arte/article/search/query").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"workspaceFilters":[],"keyword":"","limit":20,"filters":{"author":"alice","minCharacterCount":1}}
                                    """)).andReturn();
            mvc.perform(asyncDispatch(authorSearch)).andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].article.articleId").value(id));
            Folder folder = context.getBean(ArticleOrganizationService.class)
                    .createFolder(alice, scope, meta("search-folder"), "检索目录", null, 0).value();
            String inFolder = context.getBean(ArticleWritingService.class).create(alice,
                            new ArticleContracts.Create(meta("search-in-folder"), scope, folder.id(), "目录内文章", articleDocument("正文")))
                    .value().articleId();
            var catalogSearch = mvc.perform(post("/arte/article/search/query").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"workspaceFilters":[],"keyword":"","limit":20,"filters":{"catalogId":"%s","maxCharacterCount":2}}
                                    """.formatted(folder.id()))).andReturn();
            mvc.perform(asyncDispatch(catalogSearch)).andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
                    .andExpect(jsonPath("$.data.items[0].article.articleId").value(inFolder));
            org.mockito.Mockito.when(queries.searchAuthors(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() -> context.getBean(ArticleSearchService.class)
                            .authors(alice, call.getArgument(1), Optional::of)));
            var authors = mvc.perform(post("/arte/article/search/authors").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"workspaceFilters":[],"limit":50}
                                    """)).andReturn();
            mvc.perform(asyncDispatch(authors)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].value").value(alice.principal().subjectId()));
            var searchAuthors = mvc.perform(post("/arte/article/search/authors").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"workspaceFilters":[],"catalogId":"%s","keyword":"LIC","limit":1}
                                    """.formatted(folder.id()))).andReturn();
            mvc.perform(asyncDispatch(searchAuthors)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].value").value(alice.principal().subjectId()));
            var unavailableAuthor = mvc.perform(post("/arte/article/search/authors").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"workspaceFilters":[],"catalogId":"%s","author":"bob","limit":1}
                                    """.formatted(folder.id()))).andReturn();
            mvc.perform(asyncDispatch(unavailableAuthor)).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
            var unavailableScope = mvc.perform(post("/arte/article/search/authors").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"workspaceFilters":[{"tenantId":"%s","workspaceId":"other"}],"catalogId":"%s","limit":50}
                                    """.formatted(scope.tenantId(), folder.id()))).andReturn();
            mvc.perform(asyncDispatch(unavailableScope)).andExpect(status().isNotFound());
            org.mockito.Mockito.when(queries.notices(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.nullable(Long.class))).thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() ->
                    fixture.search().notices(alice, call.getArgument(1), call.getArgument(2))));
            var events = mvc.perform(get("/arte/article/events").contextPath("/arte").param("tenantId", scope.tenantId())
                            .param("workspaceId", scope.workspaceId()).param("articleId", id).param("after", "0")).andReturn();
            mvc.perform(asyncDispatch(events)).andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].kind").value("REVISION"));
            org.mockito.Mockito.when(queries.projectionStatus(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(scope),
                    org.mockito.ArgumentMatchers.eq(false))).thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() ->
                    context.getBean(ArticleProjectionService.class).status(alice, scope)));
            var statusRequest = mvc.perform(post("/arte/article/search/status").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                    .content(SerializerFactory.buildJsonMapperWithoutTypeProperty().writeValueAsString(scope))).andReturn();
            mvc.perform(asyncDispatch(statusRequest)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rebuild.activeGeneration").value("initial"))
                    .andExpect(jsonPath("$.data.indexAvailable").value(false));
            mvc.perform(asyncDispatch(mvc.perform(get("/arte/article-public/search").contextPath("/arte").param("keyword", "搜索")).andReturn()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        }
    }

    private AnnotationConfigApplicationContext articleContext(Map<String, Object> switches) {
        return articleContext(switches, null);
    }

    private AnnotationConfigApplicationContext articleContext(Map<String, Object> switches, ArticleSearchIndex index) {
        return articleContext(switches, index, () -> alice);
    }

    private AnnotationConfigApplicationContext articleContext(Map<String, Object> switches, ArticleSearchIndex index,
                                                              java.util.function.Supplier<TrustedActor> actor) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("article-fixture", switches));
        context.registerBean(ArticlePersistenceContext.class, () -> new ArticlePersistenceContext(source, tx));
        registerLegacyArticleReads(context);
        registerLegacyArticleWrites(context);
        if (context.getEnvironment().getProperty("arte.article.organization.enabled", Boolean.class, false)) {
            registerLegacyArticleOrganization(context);
        }
        if (context.getEnvironment().getProperty("arte.article.collaboration.enabled", Boolean.class, false)) {
            context.registerBean(ArticleDeliveryService.class, () -> new ArticleDeliveryService(
                    context.getBean(ArticleDeliveryStore.class), context.getBean(ArticleJdbcStore.class),
                    context.getBean(ArticleOrganizationStore.class), context.getBean(ArticleAttachmentService.class),
                    context.getBean(ArticleOrganizationCommands.class), tx, stores.workspaces(), stores.tenants(),
                    services.writeGuard(), services.resources(), identity, context.getBeanProvider(ArticleGovernanceService.class).getIfAvailable()));
            if (context.getEnvironment().getProperty("arte.article.search.enabled", Boolean.class, false)) {
                context.registerBean(ArticleSearchService.class, () -> new ArticleSearchService(
                        context.getBean(ArticleJdbcStore.class), context.getBean(ArticleDeliveryStore.class),
                        context.getBean(ArticleDeliveryService.class), context.getBean(ArticleSearchStore.class), services.authorization(),
                        tx, index, context.getEnvironment().getProperty("arte.article.search.cursor-key", ""),
                        context.getBeanProvider(ArticleSemanticSearchService.class).getIfAvailable()));
            }
            context.registerBean(ArticleReadSessionExchange.class, () -> (id, secret) -> reactor.core.publisher.Mono.fromCallable(
                    () -> context.getBean(ArticleDeliveryService.class).exchange(id, secret)));
            context.registerBean(ArticlePublicDeliveryQueries.class, () -> publicReads(context.getBean(ArticleDeliveryService.class),
                    () -> context.getBean(ArticleSearchService.class)));
        }
        context.registerBean(ArticleWritingSettingsCommands.class, () -> org.mockito.Mockito.mock(ArticleWritingSettingsCommands.class));
        context.registerBean(ArticleWritingQueries.class, () -> org.mockito.Mockito.mock(ArticleWritingQueries.class));
        context.registerBean(ArticleRevisionCommands.class, () -> org.mockito.Mockito.mock(ArticleRevisionCommands.class));
        context.registerBean("platformAuthorizationService", AuthorizationService.class, services::authorization);
        context.registerBean(DefaultResourceAccessService.class, services::resources);
        context.registerBean(WorkspaceWriteGuard.class, services::writeGuard);
        context.getBeanFactory().registerSingleton("tenantMembershipStore", stores.tenantMembers());
        context.getBeanFactory().registerSingleton("preferenceStore", stores.preferences());
        context.getBeanFactory().registerSingleton("workspaceMembershipStore", stores.workspaceMembers());
        context.getBeanFactory().registerSingleton("workspaceStore", stores.workspaces());
        context.getBeanFactory().registerSingleton("tenantStore", stores.tenants());
        context.getBeanFactory().registerSingleton("policyStore", stores.policies());
        context.registerBean(IdentityProvider.class, () -> identity);
        context.registerBean(ArticleActorResolver.class, () -> authentication -> Mono.fromSupplier(actor));
        context.registerBean(PlatformIdGenerator.class, () -> () -> UUID.randomUUID().toString());
        context.getBeanFactory().registerSingleton("commandReceiptStore", stores.receipts());
        context.getBeanFactory().registerSingleton("publicOutboxStore", stores.outbox());
        context.getBeanFactory().registerSingleton("auditSink", stores.audit());
        if (java.util.stream.Stream.of("arte.platform.identity.enabled", "arte.platform.persistence.enabled",
                "arte.platform.workspace.enabled").allMatch(key -> context.getEnvironment().getProperty(key, Boolean.class, false))) {
            context.registerBean("appDataSource", javax.sql.DataSource.class, () -> source);
            context.registerBean("platformTransactionRunner", JdbcTransactionRunner.class, () -> tx);
            context.registerBean("platformWorkspaceClock", Clock.class, () -> clock);
            context.registerBean(com.arte.core.spi.tag.TagDictionaryListener.class, () -> event -> {
                if ("tag:tree:rename".equals(event.eventType())) context.getBean(ArticleJdbcStore.class).refreshTagDictionary(event);
            });
            context.register(com.arte.app.platform.tag.JdbcResourceTagFixtureConfiguration.class);
        }
        if (index != null) context.registerBean(ArticleSearchIndex.class, () -> index);
        context.register(ArticleModuleConfiguration.class);
        context.refresh();
        var queries = context.getBean(ArticleWritingQueries.class);
        org.mockito.Mockito.when(queries.feed(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() -> context.getBean(ArticleWritingService.class)
                        .list(actor.get(), call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4))));
        return context;
    }

    private void registerLegacyArticleOrganization(AnnotationConfigApplicationContext context) {
        context.registerBean(ArticleSharingService.class, () -> new ArticleSharingService(context.getBean(ArticleOrganizationStore.class),
                context.getBean(ArticleSharingStore.class), context.getBean(ArticleJdbcStore.class), services.authorization(),
                services.resources(), identity, context.getBean(ArticleOrganizationCommands.class), tx));
        if (context.getEnvironment().getProperty("arte.article.governance.enabled", Boolean.class, false)) {
            context.registerBean(ArticleGovernanceStore.class, () -> new ArticleGovernanceStore(context.getBean(ArticlePersistenceContext.class)));
            context.registerBean(ArticleGovernanceService.class, () -> new ArticleGovernanceService(
                    context.getBean(ArticleGovernanceStore.class), context.getBean(ArticleJdbcStore.class),
                    context.getBean(ArticleWritingService.class), context.getBean(ArticleDocumentCodec.class),
                    context.getBean(ArticleOrganizationCommands.class), services.authorization(), services.writeGuard(),
                    tx, identity, stores.workspaceMembers(), services.resources()));
        }
        context.registerBean(ArticleCollectionService.class, () -> new ArticleCollectionService(
                context.getBean(ArticleOrganizationStore.class), services.authorization(), services.resources(), context.getBean(ArticleResourceAccess.class),
                context.getBean(ArticleOrganizationCommands.class), tx, context.getBean(ArticleSharingService.class)));
        context.registerBean(ArticleOrganizationService.class, () -> new ArticleOrganizationService(
                context.getBean(ArticleOrganizationStore.class), context.getBean(ArticleJdbcStore.class),
                context.getBean(ArticleResourceAccess.class), services.authorization(), services.resources(), services.resources(),
                services.resources(), stores.workspaceMembers(), context.getBean(ArticleSharingService.class),
                context.getBean(ArticleOrganizationCommands.class), tx, context.getBean(ArticleDocumentCodec.class), stores.outbox(),
                context.getBeanProvider(ArticleAttachmentService.class).getIfAvailable(),
                context.getBeanProvider(ArticleDeliveryStore.class).getIfAvailable(), context.getBeanProvider(ArticleGovernanceStore.class).getIfAvailable()));
    }

    private void registerLegacyArticleWrites(AnnotationConfigApplicationContext context) {
        if (!context.getEnvironment().getProperty("arte.article.writing.enabled", Boolean.class, false)) return;
        context.registerBean(ArticleCanvasStore.class, () -> {
            var canvases = new ArticleCanvasStore(context.getBean(ArticlePersistenceContext.class));
            if (context.getEnvironment().getProperty("arte.article.canvas.enabled", Boolean.class, false)) canvases.verifySchema();
            return canvases;
        });
        if (context.getEnvironment().getProperty("arte.article.organization.enabled", Boolean.class, false)
                && context.getEnvironment().getProperty("arte.article.collaboration.enabled", Boolean.class, false)) {
            context.registerBean(ArticleAttachmentService.class, () -> new ArticleAttachmentService(context.getBean(ArticleAttachmentStore.class),
                    context.getBean(ArticleJdbcStore.class), context.getBean(ArticleOrganizationCommands.class),
                    context.getBean(ArticleResourceAccess.class), services.resources(), tx,
                    context.getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class).getIfAvailable()));
        }
        context.registerBean(ArticleWritingService.class, () -> new ArticleWritingService(context.getBean(ArticleJdbcStore.class),
                context.getBean(ArticleDocumentCodec.class), context.getBean(ArticleResourceAccess.class), services.authorization(),
                services.writeGuard(), services.resources(), tx, identity, stores.receipts(), stores.outbox(), stores.audit(),
                () -> UUID.randomUUID().toString(), Clock.systemUTC(), context.getBeanProvider(ArticleSharingService.class).getIfAvailable(),
                context.getBeanProvider(ArticleAttachmentService.class).getIfAvailable(), context.getBeanProvider(ArticleDeliveryStore.class).getIfAvailable(),
                context.getBean(ArticleCanvasStore.class)));
    }

    private void registerLegacyArticleReads(AnnotationConfigApplicationContext context) {
        var environment = context.getEnvironment();
        if (!environment.getProperty("arte.article.writing.enabled", Boolean.class, false)) return;
        boolean organized = environment.getProperty("arte.article.organization.enabled", Boolean.class, false);
        boolean collaborative = organized && environment.getProperty("arte.article.collaboration.enabled", Boolean.class, false);
        boolean search = collaborative && environment.getProperty("arte.article.search.enabled", Boolean.class, false);
        boolean tags = com.arte.article.configuration.ArticleTagConfiguration.enabled(environment);
        context.registerBean(ArticleJdbcStore.class, () -> {
            var articles = new ArticleJdbcStore(context.getBean(ArticlePersistenceContext.class),
                    context.getBeanProvider(ArticleSearchStore.class).getIfAvailable(), tags);
            articles.verifySchema();
            return articles;
        });
        context.registerBean(ArticleResourceAccess.class, () -> new ArticleResourceAccess(context.getBean(ArticleJdbcStore.class), tx,
                context.getBeanProvider(ArticleOrganizationStore.class).getIfAvailable(),
                context.getBeanProvider(ArticleSharingStore.class).getIfAvailable(), clock,
                context.getBeanProvider(ArticleAttachmentStore.class).getIfAvailable()));
        if (tags) context.registerBean(ArticleTagAdapter.class,
                () -> new ArticleTagAdapter(context.getBean(ArticleResourceAccess.class), context.getBean(ArticleJdbcStore.class), tx, clock));
        if (organized) registerLegacyArticleReadStores(context);
        if (collaborative) {
            context.registerBean(ArticleAttachmentStore.class, () -> new ArticleAttachmentStore(context.getBean(ArticlePersistenceContext.class)));
            context.registerBean(ArticleDeliveryStore.class, () -> new ArticleDeliveryStore(context.getBean(ArticlePersistenceContext.class),
                    context.getBeanProvider(ArticleSearchStore.class).getIfAvailable()));
        }
        if (search) {
            context.registerBean(ArticleSearchStore.class, () -> new ArticleSearchStore(context.getBean(ArticlePersistenceContext.class)));
            context.registerBean(ArticleProjectionService.class, () -> new ArticleProjectionService(context.getBean(ArticleSearchStore.class),
                    context.getBean(ArticleJdbcStore.class), context.getBean(ArticleDeliveryStore.class),
                    context.getBean(ArticleOrganizationCommands.class), tx, stores.workspaces(),
                    context.getBeanProvider(ArticleSearchIndex.class).getIfAvailable()));
        }
    }

    private void registerLegacyArticleReadStores(AnnotationConfigApplicationContext context) {
        context.registerBean(ArticleOrganizationStore.class, () -> {
            var store = new ArticleOrganizationStore(context.getBean(ArticlePersistenceContext.class));
            store.verifySchema();
            return store;
        });
        context.registerBean(ArticleSharingStore.class, () -> new ArticleSharingStore(context.getBean(ArticlePersistenceContext.class)));
        context.registerBean(ArticleOrganizationCommands.class, () -> new ArticleOrganizationCommands(services.authorization(), services.writeGuard(),
                tx, identity, stores.receipts(), stores.outbox(), stores.audit(), () -> UUID.randomUUID().toString(), Clock.systemUTC()));
    }

    private void allowArticleFiles() {
        allowArticleFiles(alice, scope);
    }

    private void allowArticleFiles(TrustedActor actor, Scope scope) {
        WorkspacePolicyViews.TenantPolicyView tenant = services.policies().getTenantPolicyView(actor, scope.tenantId());
        PolicyRules original = tenant.policy().rules();
        Set<ResourceType> types = new HashSet<>(original.allowedCreationTypes());
        types.add(ARTICLE_ATTACHMENT);
        Set<ResourceType> exports = new HashSet<>(original.exportTypes());
        exports.add(ARTICLE);
        PolicyRules rules = new PolicyRules(types, original.extraCreationRoles(), original.guestAiAllowed(),
                original.personalCredentialsAllowed(), original.allowedProtocols(), original.allowedProviders(),
                original.allowedDestinations(), exports, original.egressTypes(), original.shareTargetKinds());
        TenantPolicy updated = services.policies().updateTenantPolicy(actor, new TenantCommands.UpdateTenantPolicy(meta("files-tenant-policy"),
                scope.tenantId(), tenant.tenantVersion(), tenant.policy().version(), rules, tenant.policy().membersMayCreateWorkspace())).value();
        WorkspacePolicyViews.WorkspacePolicyView workspace = services.policies().getWorkspacePolicyView(actor, scope);
        services.policies().updateWorkspacePolicy(actor, new WorkspaceCommands.UpdateWorkspacePolicy(meta("files-workspace-policy"),
                scope, workspace.workspaceVersion(), workspace.policy().version(), rules, updated.version()));
    }

    @Test
    void articleCommentsUseExactUnicodeAnchorAndNeverGrantEdit() throws Exception {
        CollaborationFixture fixture = collaborationFixture();
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("comment-document"), scope, null,
                "批注", articleDocument("甲🌱乙"))).value().articleId();
        resource = new ResourceRef(scope.tenantId(), ARTICLE, id);
        give("comment-guest", "bob", Set.of(ARTICLE_READ, ARTICLE_COMMENT));
        ArticleWriting.Target target = new ArticleWriting.Target(scope, id);
        String canonical = fixture.writing().get(alice, target).document().canonicalJson();
        String node = tools.jackson.databind.json.JsonMapper.builder().build().readTree(canonical)
                .path("content").get(0).path("attrs").path("nodeId").asString();
        Anchor anchor = new Anchor(1, node, 1, 3, sha("🌱".getBytes(StandardCharsets.UTF_8)));
        var command = fixture.collaboration().create(bob, target, meta("anchor"), anchor, "选中的字");
        assertEquals(command.operationId(), fixture.collaboration().create(bob, target, meta("anchor"), anchor, "选中的字").operationId());
        assertEquals(1, count("arte_article_comment"));
        assertThrows(PlatformException.class, () -> fixture.writing().save(bob, new ArticleContracts.Save(meta("comment-write"),
                scope, id, 1, ArticleContracts.SaveReason.MANUAL_SAVE, "越权", articleDocument("不能改"))));
        assertThrows(ArticleFailure.class, () -> fixture.collaboration().create(bob, target, meta("wrong-anchor"),
                new Anchor(1, node, 1, 2, anchor.selectedTextDigest()), "越界"));
        fixture.writing().save(alice, new ArticleContracts.Save(meta("advance-anchor"), scope, id, 1,
                ArticleContracts.SaveReason.MANUAL_SAVE, "批注", articleDocument("甲乙")));
        var discussion = fixture.collaboration().threads(bob, target, new PageQuery(1, 20)).getFirst();
        assertTrue(discussion.thread().anchorNeedsConfirmation());
        assertEquals(2, discussion.checkedRevisionNo());
        assertEquals("选中的字", discussion.comments().getFirst().body());
    }

    @Test
    void articleCommentCreateAcceptsBrowserPayloadWithoutExpectedVersion() throws Exception {
        CollaborationFixture fixture = collaborationFixture();
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("http-comment-document"), scope, null,
                "文章批注", articleDocument("甲🌱乙"))).value().articleId();
        ArticleWriting.Target target = new ArticleWriting.Target(scope, id);
        var mapper = SerializerFactory.buildJsonMapperWithoutTypeProperty();
        String canonical = fixture.writing().get(alice, target).document().canonicalJson();
        String node = mapper.readTree(canonical).path("content").get(0).path("attrs").path("nodeId").asString();
        Anchor anchor = new Anchor(1, node, 1, 3, sha("🌱".getBytes(StandardCharsets.UTF_8)));
        String json = mapper.writeValueAsString(Map.of("target", target, "anchor", anchor, "body", "选区批注"));
        try (var context = articleContext(Map.of("arte.article.writing.enabled", "true",
                "arte.article.organization.enabled", "true", "arte.article.collaboration.enabled", "true"))) {
            var mvc = MockMvcBuilders.standaloneSetup(context.getBean(ArticleCollaborationController.class))
                    .setMessageConverters(new JacksonJsonHttpMessageConverter(mapper))
                    .setControllerAdvice(new ArticleWritingErrors()).build();
            var revisions = context.getBean(ArticleRevisionCommands.class);
            org.mockito.Mockito.when(revisions.createThread(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() -> tx.required(() ->
                            fixture.collaboration().create(alice, call.getArgument(2), call.getArgument(1), call.getArgument(3), call.getArgument(4)))));
            var request = mvc.perform(post("/arte/article/comments/createThread").contextPath("/arte")
                            .header("Idempotency-Key", "http-comment-create").contentType(MediaType.APPLICATION_JSON).content(json)).andReturn();
            mvc.perform(asyncDispatch(request)).andExpect(status().isOk()).andExpect(jsonPath("$.data.value.anchor.nodeId").value(node));
        }
        assertEquals("选区批注", fixture.collaboration().threads(alice, target, new PageQuery(1, 20))
                .getFirst().comments().getFirst().body());
    }

    @Test
    void articleCommentThreadDeletionChecksPermissionAndVersionAndHidesReplies() throws Exception {
        CollaborationFixture fixture = collaborationFixture();
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("thread-document"), scope, null,
                "批注线程", articleDocument("正文"))).value().articleId();
        resource = new ResourceRef(scope.tenantId(), ARTICLE, id);
        give("thread-commenter", "bob", Set.of(ARTICLE_READ, ARTICLE_COMMENT));
        give("thread-reader", "carol", Set.of(ARTICLE_READ));
        ArticleWriting.Target target = new ArticleWriting.Target(scope, id);
        var collaboration = fixture.collaboration();
        String canonical = fixture.writing().get(alice, target).document().canonicalJson();
        String node = tools.jackson.databind.json.JsonMapper.builder().build().readTree(canonical)
                .path("content").get(0).path("attrs").path("nodeId").asString();
        Anchor anchor = new Anchor(1, node, 0, 2, sha("正文".getBytes(StandardCharsets.UTF_8)));
        var create = meta("thread-create");
        String thread = collaboration.create(bob, target, create, anchor, "初始批注").value().id();
        var reply = meta("thread-reply");
        var comment = collaboration.reply(alice, target, reply, thread, 0, "回复").value();
        assertEquals(2, collaboration.replies(carol, target, thread, new PageQuery(1, 20)).size());
        assertEquals(thread, collaboration.threads(carol, target, new PageQuery(1, 20), thread).getFirst().thread().id());
        assertThrows(PlatformException.class, () ->
                collaboration.transition(carol, target, meta("thread-reader-delete"), thread, 1, "deleteThread", null));
        assertThrows(ArticleFailure.class, () ->
                collaboration.transition(bob, target, meta("thread-stale-delete"), thread, 0, "deleteThread", null));

        var delete = meta("thread-delete");
        var removed = collaboration.transition(alice, target, delete, thread, 1, "deleteThread", null);
        assertEquals("DELETED", removed.value().state());
        assertEquals(removed.operationId(),
                collaboration.transition(alice, target, delete, thread, 1, "deleteThread", null).operationId());
        assertTrue(collaboration.threads(carol, target, new PageQuery(1, 20)).isEmpty());
        assertThrows(ArticleFailure.class, () -> collaboration.threads(carol, target, new PageQuery(1, 20), thread));
        assertThrows(ArticleFailure.class, () -> collaboration.replies(carol, target, thread, new PageQuery(1, 20)));
        assertThrows(ArticleFailure.class, () -> collaboration.create(bob, target, create, anchor, "初始批注"));
        assertThrows(ArticleFailure.class, () -> collaboration.reply(alice, target, reply, thread, 0, "回复"));
        assertThrows(ArticleFailure.class, () -> collaboration.edit(alice, target, meta("thread-edit-reply"),
                thread, comment.id(), 0, "修改", false));
        assertThrows(ArticleFailure.class, () -> collaboration.transition(bob, target, meta("thread-reopen"), thread, 2, "reopen", null));
        assertEquals(1, fixture.writing().get(alice, target).article().revisionNo());
    }

    @Test
    void articleFixedAndFollowingDeliveryUseIndependentGenerationsAndNeverReviveOnRestore() throws Exception {
        CollaborationFixture fixture = collaborationFixture();
        allowArticleFiles();
        LinkRules links = new LinkRules(Duration.ofHours(2), false, true);
        fixture.deliveries().changePolicy(alice, scope, meta("delivery-tenant"), true, 0, true, true, links, Set.of());
        fixture.deliveries().changePolicy(alice, scope, meta("delivery-workspace"), false, 0, true, true, links, Set.of());
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("delivery-doc"), scope, null,
                "第一版", articleDocument("正文一"))).value().articleId();
        ArticleWriting.Target target = new ArticleWriting.Target(scope, id);
        Container source = new Container(scope, new ResourceRef(scope.tenantId(), ARTICLE, id));
        List<ItemSelection> first = List.of(new ItemSelection(id, 1, null));
        var published = fixture.deliveries().create(alice, meta("fixed"), source, DeliveryKind.PUBLICATION,
                DeliveryMode.FIXED, null, "", first).receipt().value();
        Instant expires = now.get().plus(Duration.ofHours(1));
        var linked = fixture.deliveries().create(alice, meta("follow"), source, DeliveryKind.LINK,
                DeliveryMode.FOLLOW, expires, "", first);
        String link = linked.receipt().value().id();
        assertNotNull(linked.secret());
        assertNull(fixture.deliveries().create(alice, meta("follow"), source, DeliveryKind.LINK,
                DeliveryMode.FOLLOW, expires, "", first).secret());
        String token = fixture.deliveries().exchange(link, linked.secret()).value();
        assertThrows(ArticleFailure.class, () -> fixture.deliveries().content(DeliveryKind.LINK, link, null));
        var draft = fixture.writing().createDraft(alice, meta("delivery-draft"), target, "delivery-editor", 1, 1,
                articleDocument("正文二")).value();
        fixture.deliveries().processCandidates();
        assertEquals(1, fixture.deliveries().content(DeliveryKind.LINK, link, token).items().getFirst().revisionNo());
        var committed = fixture.writing().commitDraft(alice, meta("second"), target, draft.draftId(), draft.draftRevision(), 1);
        assertEquals(2, committed.value().revisionNo());
        assertEquals(committed.operationId(), fixture.writing().commitDraft(alice, meta("second"), target, draft.draftId(),
                draft.draftRevision(), 1).operationId());
        fixture.deliveries().processCandidates();
        assertEquals(2, fixture.deliveries().content(DeliveryKind.LINK, link, token).items().getFirst().revisionNo());
        assertEquals(1, fixture.deliveries().content(DeliveryKind.PUBLICATION, published.id(), null).items().getFirst().revisionNo());
        fixture.deliveries().change(alice, meta("publish-second"), source, DeliveryKind.PUBLICATION, published.id(),
                published.version(), "update", null, List.of(new ItemSelection(id, 2, null)), null);
        assertEquals(2, fixture.deliveries().content(DeliveryKind.PUBLICATION, published.id(), null).items().getFirst().revisionNo());
        Delivery current = fixture.deliveries().list(alice, source, DeliveryKind.LINK).getFirst();
        var rotated = fixture.deliveries().change(alice, meta("rotate"), source, DeliveryKind.LINK, link,
                current.version(), "rotate", null, List.of(), null);
        assertThrows(ArticleFailure.class, () -> fixture.deliveries().content(DeliveryKind.LINK, link, token));
        assertThrows(ArticleFailure.class, () -> fixture.deliveries().exchange(link, linked.secret()));
        String replacement = fixture.deliveries().exchange(link, rotated.secret()).value();
        resource = source.resource();
        give("editor-without-egress", "bob", Set.of(ARTICLE_READ, ARTICLE_EDIT));
        var stale = fixture.writing().createDraft(alice, meta("stale-delivery-draft"), target, "stale-editor", 2, 2,
                articleDocument("应保留的私稿")).value();
        fixture.writing().save(bob, new ArticleContracts.Save(meta("editor-third"), scope, id, 2,
                ArticleContracts.SaveReason.MANUAL_SAVE, "第三版", articleDocument("未经外链授权的编辑")));
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () -> fixture.writing().commitDraft(
                alice, meta("stale-submit"), target, stale.draftId(), stale.draftRevision(), stale.baseArticleVersion())).code());
        assertTrue(fixture.writing().draft(alice, target, stale.draftId()).document().canonicalJson().contains("应保留的私稿"));
        assertTrue(fixture.writing().get(alice, target).document().canonicalJson().contains("未经外链授权的编辑"));
        fixture.deliveries().processCandidates();
        assertEquals(2, fixture.deliveries().content(DeliveryKind.LINK, link, replacement).items().getFirst().revisionNo());
        assertEquals("NEEDS_CONFIRMATION", fixture.deliveries().list(alice, source, DeliveryKind.LINK).getFirst().updateState());
        fixture.writing().save(alice, new ArticleContracts.Save(meta("owner-fourth"), scope, id, 3,
                ArticleContracts.SaveReason.MANUAL_SAVE, "第四版", articleDocument("作者继续编辑")));
        fixture.deliveries().processCandidates();
        assertEquals(2, fixture.deliveries().content(DeliveryKind.LINK, link, replacement).items().getFirst().revisionNo());
        Delivery pending = fixture.deliveries().list(alice, source, DeliveryKind.LINK).getFirst();
        fixture.deliveries().change(alice, meta("approve-fourth"), source, DeliveryKind.LINK, link, pending.version(),
                "update", null, List.of(new ItemSelection(id, 4, null)), null);
        assertEquals(4, fixture.deliveries().content(DeliveryKind.LINK, link, replacement).items().getFirst().revisionNo());
        fixture.collaboration().trash(alice, scope, meta("trash-published"),
                List.of(new ArticleCollaborationService.TrashItem(id, 4)));
        fixture.collaboration().restore(alice, target, meta("restore-published"), 5, null);
        assertEquals(4, fixture.writing().get(alice, target).article().revisionNo());
        assertThrows(ArticleFailure.class, () -> fixture.deliveries().content(DeliveryKind.PUBLICATION, published.id(), null));
        assertThrows(ArticleFailure.class, () -> fixture.deliveries().content(DeliveryKind.LINK, link, replacement));
    }

    @Test
    void articleAttachmentReferencesAndZipRoundTripRecheckCurrentAccess() throws Exception {
        CollaborationFixture fixture = collaborationFixture();
        allowArticleFiles();
        byte[] png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jH1sAAAAASUVORK5CYII=");
        String attachment = fixture.attachments().ticket(alice, scope, meta("upload"), "tiny.png", "image/png", png.length, sha(png)).value().id();
        fixture.attachments().complete(alice, scope, meta("complete"), attachment, png);
        ArticleContracts.DocumentInput document = new ArticleContracts.DocumentInput(ArticleContracts.SCHEMA_VERSION, """
                {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"p-image"}},
                {"type":"image","attrs":{"nodeId":"media-image","attachmentId":"%s"}}]}
                """.formatted(attachment));
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("image-doc"), scope, null, "有图片", document))
                .value().articleId();
        ArticleWriting.Target target = new ArticleWriting.Target(scope, id);
        resource = new ResourceRef(scope.tenantId(), ARTICLE, id);
        var read = give("image-reader", "bob", Set.of(ARTICLE_READ)).value().grants().getFirst();
        assertArrayEquals(png, fixture.attachments().referenced(bob, target, attachment, 1, null).bytes());
        assertThrows(ArticleFailure.class, () -> fixture.attachments().independent(bob, scope, attachment));
        revoke(read, "remove-reader");
        assertThrows(ArticleFailure.class, () -> fixture.attachments().referenced(bob, target, attachment, 1, null));
        fixture.deliveries().changePolicy(alice, scope, meta("asset-tenant-delivery"), true, 0, true, false, null, Set.of());
        fixture.deliveries().changePolicy(alice, scope, meta("asset-space-delivery"), false, 0, true, false, null, Set.of());
        Container source = new Container(scope, resource);
        Delivery published = fixture.deliveries().create(alice, meta("asset-publish"), source, DeliveryKind.PUBLICATION,
                DeliveryMode.FIXED, null, "", List.of(new ItemSelection(id, 1, null))).receipt().value();
        String assetUrl = "/arte/article-public/publications/" + published.id() + "/attachments/1/" + id + "/" + attachment;
        var mvc = MockMvcBuilders.standaloneSetup(publicArticles(fixture.deliveries())).build();
        var rangeRequest = mvc.perform(get(assetUrl).contextPath("/arte").header("Range", "bytes=0-7")).andReturn();
        mvc.perform(asyncDispatch(rangeRequest))
                .andExpect(status().isPartialContent())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "private, no-store"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().bytes(Arrays.copyOf(png, 8)));
        fixture.writing().save(alice, new ArticleContracts.Save(meta("remove-from-head"), scope, id, 1,
                ArticleContracts.SaveReason.MANUAL_SAVE, "只保留历史图片", articleDocument("没有新图片")));
        assertArrayEquals(png, fixture.attachments().referenced(alice, target, attachment, 1, null).bytes());
        fixture.deliveries().change(alice, meta("asset-public-update"), source, DeliveryKind.PUBLICATION, published.id(),
                published.version(), "update", null, List.of(new ItemSelection(id, 2, null)), null);
        mvc.perform(asyncDispatch(mvc.perform(get(assetUrl).contextPath("/arte")).andReturn())).andExpect(status().isConflict());
        Export job = fixture.files().create(alice, target, meta("export-zip"), 1, ExportFormat.ZIP).value();
        fixture.files().process();
        assertEquals("READY", fixture.files().status(alice, scope, job.id()).state());
        byte[] zip = fixture.files().download(alice, scope, job.id()).bytes();
        var preview = fixture.files().preview(alice, scope, ExportFormat.ZIP, zip);
        assertEquals(1, preview.attachmentCount());
        String imported = fixture.files().commit(alice, scope, meta("import-zip"), ExportFormat.ZIP, zip, preview.digest(),
                "重新导入", null, null).value().articleId();
        assertFalse(fixture.writing().get(alice, new ArticleWriting.Target(scope, imported)).document().canonicalJson().contains(attachment));
        assertEquals(2, count("arte_article_attachment_link"));
        ResourceGrant exportGrant = grants.findGrants(resource, new PageQuery(1, 30)).records().stream()
                .filter(grant -> grant.action().equals(ARTICLE_EXPORT)).findFirst().orElseThrow();
        services.resources().revoke(alice, new ResourceAccessCommands.RevokeGrant(meta("revoke-archive-export"), scope, resource,
                exportGrant.id(), root().aclVersion(), exportGrant.version()));
        assertThrows(ArticleFailure.class, () -> fixture.files().download(alice, scope, job.id()));
        try (var data = new java.io.ByteArrayOutputStream(); var bad = new java.util.zip.ZipOutputStream(data)) {
            bad.putNextEntry(new java.util.zip.ZipEntry("../article.json"));
            bad.write("{}".getBytes(StandardCharsets.UTF_8));
            bad.finish();
            assertThrows(ArticleFailure.class, () -> fixture.files().preview(alice, scope, ExportFormat.ZIP, data.toByteArray()));
        }
    }

    @Test
    void publicArticleCopyRequiresCurrentOptInAndCopiesOnlyTheDeliveredRevision() throws Exception {
        CollaborationFixture fixture = collaborationFixture();
        allowArticleFiles();
        Scope destination = services.personal().initialize(bob, meta("bob-space")).value().workspace().scope();
        allowArticleFiles(bob, destination);
        byte[] image = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jH1sAAAAASUVORK5CYII=");
        String attachment = fixture.attachments().ticket(alice, scope, meta("copy-upload"), "photo.png",
                "image/png", image.length, sha(image)).value().id();
        fixture.attachments().complete(alice, scope, meta("copy-upload-bytes"), attachment, image);
        var input = new ArticleContracts.DocumentInput(ArticleContracts.SCHEMA_VERSION, """
                {"type":"doc","content":[{"type":"image","attrs":{"nodeId":"image","attachmentId":"%s"}}]}
                """.formatted(attachment));
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("copy-source"), scope, null,
                "公开标题", input)).value().articleId();
        var target = new ArticleWriting.Target(scope, id);
        var container = new Container(scope, new ResourceRef(scope.tenantId(), ARTICLE, id));
        fixture.deliveries().changePolicy(alice, scope, meta("copy-tenant"), true, 0, true, false, null, Set.of());
        fixture.deliveries().changePolicy(alice, scope, meta("copy-workspace"), false, 0, true, false, null, Set.of());
        Delivery publication = fixture.deliveries().create(alice, meta("copy-publish"), container,
                DeliveryKind.PUBLICATION, DeliveryMode.FIXED, null, "", List.of(new ItemSelection(id, 1, null))).receipt().value();
        assertFalse(fixture.deliveries().content(DeliveryKind.PUBLICATION, publication.id(), null).allowCopy());
        assertThrows(ArticleFailure.class, () -> tx.required(() ->
                fixture.files().copyPublication(bob, destination, meta("copy-denied"), publication.id(), 1, id)));
        Delivery allowed = fixture.deliveries().change(alice, meta("copy-allow"), container, DeliveryKind.PUBLICATION,
                publication.id(), publication.version(), "setCopy", null, List.of(), null, true).receipt().value();
        assertTrue(fixture.deliveries().content(DeliveryKind.PUBLICATION, publication.id(), null).allowCopy());
        assertThrows(ArticleFailure.class, () -> fixture.writing().get(bob, target));
        fixture.writing().save(alice, new ArticleContracts.Save(meta("copy-private-head"), scope, id, 1,
                ArticleContracts.SaveReason.MANUAL_SAVE, "未公开标题", articleDocument("未公开正文")));

        final String copiedId;
        final String operationId;
        try (var context = articleContext(Map.of("arte.article.writing.enabled", "true",
                "arte.article.organization.enabled", "true", "arte.article.collaboration.enabled", "true"), null, () -> bob)) {
            var revisions = context.getBean(ArticleRevisionCommands.class);
            org.mockito.Mockito.when(revisions.copyPublication(org.mockito.ArgumentMatchers.isNull(),
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(destination),
                            org.mockito.ArgumentMatchers.eq(publication.id()), org.mockito.ArgumentMatchers.eq(1L),
                            org.mockito.ArgumentMatchers.eq(id)))
                    .thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() -> tx.required(() ->
                            fixture.files().copyPublication(bob, destination, call.getArgument(1), publication.id(), 1, id))));
            var mvc = MockMvcBuilders.standaloneSetup(context.getBean(ArticleCollaborationController.class))
                    .setControllerAdvice(new ArticleWritingErrors()).build();
            var request = new ArticleCollaborationController.PublicationCopy(destination, publication.id(), 1, id);
            var copyRequest = mvc.perform(post("/arte/article/publication/copy").contextPath("/arte")
                            .header("Idempotency-Key", "copy-public").contentType(MediaType.APPLICATION_JSON)
                            .content(new PlatformJson().write(request))).andReturn();
            var response = mvc.perform(asyncDispatch(copyRequest)).andExpect(status().isOk()).andReturn().getResponse();
            var payload = tools.jackson.databind.json.JsonMapper.builder().build().readTree(response.getContentAsByteArray());
            copiedId = payload.path("data").path("value").path("articleId").asString();
            operationId = payload.path("data").path("operationId").asString();
        }
        var newTarget = new ArticleWriting.Target(destination, copiedId);
        var copy = fixture.writing().get(bob, newTarget);
        assertEquals("公开标题", copy.article().title());
        assertFalse(copy.document().canonicalJson().contains(attachment));
        var json = tools.jackson.databind.json.JsonMapper.builder().build().readTree(copy.document().canonicalJson());
        String copiedAsset = json.path("content").get(0).path("attrs").path("attachmentId").asString();
        assertEquals("image/png", fixture.attachments().referenced(bob, newTarget, copiedAsset, 1, null).mediaType());
        assertThrows(ArticleFailure.class, () -> fixture.writing().get(alice, newTarget));
        assertEquals(1, count("arte_article_public_copy_source"));

        Delivery disabled = fixture.deliveries().change(alice, meta("copy-disable"), container, DeliveryKind.PUBLICATION,
                publication.id(), allowed.version(), "setCopy", null, List.of(), null, false).receipt().value();
        assertThrows(ArticleFailure.class, () -> tx.required(() ->
                fixture.files().copyPublication(bob, destination, meta("copy-after-disable"), publication.id(), 1, id)));
        var replay = tx.required(() -> fixture.files().copyPublication(bob, destination, meta("copy-public"),
                publication.id(), 1, id));
        assertEquals(operationId, replay.operationId());
        assertEquals(1, count("arte_article_public_copy_source"));
        Delivery reenabled = fixture.deliveries().change(alice, meta("copy-reenable"), container, DeliveryKind.PUBLICATION,
                publication.id(), disabled.version(), "setCopy", null, List.of(), null, true).receipt().value();
        fixture.deliveries().change(alice, meta("copy-new-generation"), container, DeliveryKind.PUBLICATION,
                publication.id(), reenabled.version(), "update", null, List.of(new ItemSelection(id, 2, null)), null);
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () -> tx.required(() ->
                fixture.files().copyPublication(bob, destination, meta("copy-stale"), publication.id(), 1, id))).code());
    }

    @Test
    void markdownArchiveAndBatchExportPreserveOrderAndProtectPrivateFiles() throws Exception {
        CollaborationFixture fixture = collaborationFixture();
        allowArticleFiles();
        byte[] attachment = "<html>仅作为文件下载</html>".getBytes(StandardCharsets.UTF_8);
        byte[] archive = archive(Map.of(
                "project/a.md", "# 标题\n\n**重点** *[附件](../files/notes.html)*".getBytes(StandardCharsets.UTF_8),
                "project/sub/b.markdown", "- 第二篇\n- 另一个条目".getBytes(StandardCharsets.UTF_8),
                "files/notes.html", attachment));
        assertThrows(ArticleFailure.class, () -> fixture.files().previewMarkdownArchive(alice, scope, archive));
        allowFolderCreation();
        var preview = fixture.files().previewMarkdownArchive(alice, scope, archive);
        assertEquals(List.of("project/a.md", "project/sub/b.markdown"), preview.paths());
        assertEquals(1, preview.attachmentCount());
        var imported = fixture.files().importMarkdownArchive(alice, scope, meta("batch-import"), archive, preview.digest());
        assertEquals(imported.operationId(), fixture.files().importMarkdownArchive(alice, scope,
                meta("batch-import"), archive, preview.digest()).operationId());
        assertEquals(2, count("arte_article_folder"));
        assertEquals(2, count("arte_article_document"));
        var first = new ArticleWriting.Target(scope, imported.value().articles().getFirst().articleId());
        var second = new ArticleWriting.Target(scope, imported.value().articles().getLast().articleId());
        var canonical = fixture.writing().get(alice, first).document().canonicalJson();
        assertTrue(canonical.contains("fileAttachment"));
        String file = jdbc.queryForObject("SELECT id FROM arte_article_attachment", String.class);
        assertArrayEquals(attachment, fixture.attachments().referenced(alice, first, file, 1, null).bytes());
        assertThrows(ArticleFailure.class, () -> fixture.attachments().referenced(bob, first, file, 1, null));
        var selection = List.of(new ArticleFileExchangeService.ExportSelection(second.articleId(), 1),
                new ArticleFileExchangeService.ExportSelection(first.articleId(), 1));
        var result = tx.required(() -> fixture.files().exportMarkdownBatch(alice, scope, selection));
        String markdown = new String(result.bytes(), StandardCharsets.UTF_8);
        assertTrue(markdown.indexOf("# b") == 0 && markdown.indexOf("# a") > markdown.indexOf("第二篇"));
        assertTrue(markdown.contains("**重点**") && markdown.contains("notes.html"));
        assertThrows(PlatformException.class, () -> tx.required(() -> fixture.files().exportMarkdownBatch(bob, scope, selection)));
        assertThrows(ArticleFailure.class, () -> fixture.files().previewMarkdownArchive(alice, scope,
                archive(Map.of("../outside.md", "越界".getBytes(StandardCharsets.UTF_8)))));
    }

    static byte[] archive(Map<String, byte[]> files) throws Exception {
        var data = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(data)) {
            for (var file : files.entrySet()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(file.getKey()));
                zip.write(file.getValue());
                zip.closeEntry();
            }
        }
        return data.toByteArray();
    }

    @Test
    void articleCollaborationAssemblesWithAnonymousCookieAndExpiry() throws Exception {
        CollaborationFixture fixture = collaborationFixture();
        allowArticleFiles();
        LinkRules rules = new LinkRules(Duration.ofHours(2), false, true);
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("http-ac3-article"), scope, null, "公开文章",
                articleDocument("公开正文"))).value().articleId();
        Container container = new Container(scope, new ResourceRef(scope.tenantId(), ARTICLE, id));
        String scopeJson = new PlatformJson().write(scope);
        try (AnnotationConfigApplicationContext context = articleContext(Map.of(
                "arte.article.writing.enabled", "true", "arte.article.organization.enabled", "true", "arte.article.collaboration.enabled", "true"))) {
            var queries = context.getBean(ArticleWritingQueries.class);
            org.mockito.Mockito.when(queries.deliveryPolicy(null, scope)).thenAnswer(ignored ->
                    reactor.core.publisher.Mono.fromCallable(() -> fixture.deliveries().policy(alice, scope)));
            var revisions = context.getBean(ArticleRevisionCommands.class);
            org.mockito.Mockito.when(revisions.changeDeliveryPolicy(org.mockito.ArgumentMatchers.isNull(),
                            org.mockito.ArgumentMatchers.any(CommandMeta.class), org.mockito.ArgumentMatchers.eq(scope),
                            org.mockito.ArgumentMatchers.eq(false), org.mockito.ArgumentMatchers.eq(0L),
                            org.mockito.ArgumentMatchers.eq(true), org.mockito.ArgumentMatchers.eq(false),
                            org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(Set.of())))
                    .thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() -> fixture.deliveries().changePolicy(
                            alice, scope, call.getArgument(1), false, 0, true, false, null, Set.of())));
            org.mockito.Mockito.when(revisions.changeDeliverySettings(org.mockito.ArgumentMatchers.isNull(),
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.eq("setMode"),
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.isNull(),
                            org.mockito.ArgumentMatchers.isNull()))
                    .thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() -> fixture.deliveries().change(alice,
                            call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4), call.getArgument(5),
                            call.getArgument(6), call.getArgument(7), call.getArgument(8), null, null)));
            var mvc = MockMvcBuilders.standaloneSetup(context.getBean(ArticleCollaborationController.class),
                            context.getBean(ArticleCapabilitiesController.class), publicArticles(fixture.deliveries()))
                    .setControllerAdvice(new ArticleWritingErrors()).build();
            mvc.perform(get("/arte/article/capabilities").contextPath("/arte"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.implementationStage").value("AC3"));
            String workspacePolicyJson = """
                    {"scope":%s,"tenant":false,"expectedVersion":0,"publicPublication":true,
                     "publicFollowLatest":false,"shareLinks":null,"remoteImageHosts":[]}
                    """.formatted(scopeJson);
            var noTenantPolicy = mvc.perform(post("/arte/article/delivery/policy/update").contextPath("/arte")
                            .header("Idempotency-Key", "http-space-before-tenant").contentType(MediaType.APPLICATION_JSON)
                            .content(workspacePolicyJson)).andReturn();
            mvc.perform(asyncDispatch(noTenantPolicy))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("TENANT_DELIVERY_POLICY_REQUIRED"))
                    .andExpect(jsonPath("$.desc").value("先切换到租户上限，进行租户政策设置"));
            fixture.deliveries().changePolicy(alice, scope, meta("http-tenant-disabled"), true, 0, false, false, null, Set.of());
            var overTenantLimit = mvc.perform(post("/arte/article/delivery/policy/update").contextPath("/arte")
                            .header("Idempotency-Key", "http-space-over-tenant-limit").contentType(MediaType.APPLICATION_JSON)
                            .content(workspacePolicyJson)).andReturn();
            mvc.perform(asyncDispatch(overTenantLimit))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("DELIVERY_POLICY_EXCEEDS_TENANT"));
            fixture.deliveries().changePolicy(alice, scope, meta("http-tenant-delivery"), true, 1, true, true, rules, Set.of());
            fixture.deliveries().changePolicy(alice, scope, meta("http-space-delivery"), false, 0, true, true, rules, Set.of());
            var policyRequest = mvc.perform(post("/arte/article/delivery/policy/get").contextPath("/arte")
                    .contentType(MediaType.APPLICATION_JSON).content(scopeJson)).andReturn();
            mvc.perform(asyncDispatch(policyRequest)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.effective.publicPublication").value(true));
            Delivery publication = fixture.deliveries().create(alice, meta("http-publication"), container,
                            DeliveryKind.PUBLICATION, DeliveryMode.FOLLOW, null, "", List.of(new ItemSelection(id, 1, null)))
                    .receipt().value();
            String sourceJson = new PlatformJson().write(container);
            String modeChangeJson = """
                    {"source":%s,"id":"%s","expectedVersion":%d,"mode":"%s"}
                    """;
            var fixedRequest = mvc.perform(post("/arte/article/publication/setMode").contextPath("/arte")
                            .header("Idempotency-Key", "http-publication-set-fixed").contentType(MediaType.APPLICATION_JSON)
                            .content(modeChangeJson.formatted(sourceJson, publication.id(), publication.version(), "FIXED"))).andReturn();
            mvc.perform(asyncDispatch(fixedRequest)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.receipt.value.mode").value("FIXED"))
                    .andExpect(jsonPath("$.data.receipt.value.id").value(publication.id()));
            var followRequest = mvc.perform(post("/arte/article/publication/setMode").contextPath("/arte")
                            .header("Idempotency-Key", "http-publication-set-follow").contentType(MediaType.APPLICATION_JSON)
                            .content(modeChangeJson.formatted(sourceJson, publication.id(), publication.version() + 1, "FOLLOW"))).andReturn();
            mvc.perform(asyncDispatch(followRequest)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.receipt.value.mode").value("FOLLOW"))
                    .andExpect(jsonPath("$.data.receipt.value.id").value(publication.id()));
            var publishedRequest = mvc.perform(get("/arte/article-public/publications/" + publication.id() + "/content").contextPath("/arte")).andReturn();
            mvc.perform(asyncDispatch(publishedRequest))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].revisionNo").value(1));
            var linked = fixture.deliveries().create(alice, meta("http-link"), container, DeliveryKind.LINK, DeliveryMode.FIXED,
                    now.get().plus(Duration.ofMinutes(2)), "", List.of(new ItemSelection(id, 1, null)));
            String path = "/arte/article-public/links/" + linked.receipt().value().id();
            mvc.perform(asyncDispatch(mvc.perform(get(path + "/content").contextPath("/arte")).andReturn())).andExpect(status().isNotFound());
            var sessionRequest = mvc.perform(post(path + "/session").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"secret\":\"" + linked.secret() + "\"}")).andReturn();
            var session = mvc.perform(asyncDispatch(sessionRequest)).andExpect(status().isNoContent()).andReturn().getResponse();
            String cookie = session.getHeader("Set-Cookie");
            assertNotNull(cookie);
            assertTrue(cookie.contains("Secure") && cookie.contains("HttpOnly") && cookie.contains("SameSite=Strict")
                    && cookie.contains("Path=" + path + "/"));
            String token = cookie.substring(cookie.indexOf('=') + 1, cookie.indexOf(';'));
            var readRequest = get(path + "/content").contextPath("/arte").cookie(new jakarta.servlet.http.Cookie("arte_article_read", token));
            mvc.perform(asyncDispatch(mvc.perform(readRequest).andReturn()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].revisionNo").value(1));
            now.set(now.get().plus(Duration.ofMinutes(3)));
            mvc.perform(asyncDispatch(mvc.perform(readRequest).andReturn()))
                    .andExpect(status().isNotFound());
            var expired = mvc.perform(post(path + "/session").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"secret\":\"" + linked.secret() + "\"}")).andReturn();
            mvc.perform(asyncDispatch(expired)).andExpect(status().isNotFound());
        }
    }

    private static ArticlePublicController publicArticles(ArticleDeliveryService deliveries) {
        return new ArticlePublicController(publicReads(deliveries, () -> { throw new AssertionError("Search is not enabled"); }),
                (id, secret) -> reactor.core.publisher.Mono.fromCallable(
                () -> deliveries.exchange(id, secret)));
    }

    private static ArticlePublicDeliveryQueries publicReads(ArticleDeliveryService deliveries,
                                                           java.util.function.Supplier<ArticleSearchService> search) {
        return new ArticlePublicDeliveryQueries() {
            @Override
            public reactor.core.publisher.Mono<ArticleSearch.PublicResults> searchPublic(String keyword, String cursor, int limit) {
                return reactor.core.publisher.Mono.fromCallable(() -> search.get().publicQuery(keyword, cursor, limit, false));
            }

            @Override
            public reactor.core.publisher.Mono<ArticleSearch.PublicResults> recentPublic(String cursor, int limit) {
                return reactor.core.publisher.Mono.fromCallable(() -> search.get().recentPublications(cursor, limit));
            }

            @Override
            public reactor.core.publisher.Mono<DeliveryContent> content(DeliveryKind kind, String id, String token) {
                return reactor.core.publisher.Mono.fromCallable(() -> deliveries.content(kind, id, token));
            }

            @Override
            public reactor.core.publisher.Mono<Binary> publicAttachment(DeliveryKind kind, String id, String token, long generation,
                                                                       String articleId, String attachmentId) {
                return reactor.core.publisher.Mono.fromCallable(() -> deliveries.publicAttachment(kind, id, token, generation, articleId, attachmentId));
            }
        };
    }

    @Test
    void articlePrivateStorageReadsExternalBytesAndQueuesRetiredObjectDeletion() throws Exception {
        Map<String, byte[]> data = new HashMap<>();
        ArticlePrivateObjectStore objects = new ArticlePrivateObjectStore() {
            public void write(String key, byte[] bytes) {
                data.put(key, bytes.clone());
            }

            public byte[] read(String key, long expectedSize) {
                return data.get(key);
            }

            public void delete(String key) {
                data.remove(key);
            }
        };
        CollaborationFixture fixture = collaborationFixture(objects);
        allowArticleFiles();
        byte[] png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jH1sAAAAASUVORK5CYII=");
        String id = fixture.attachments().ticket(alice, scope, meta("object-ticket"), "tiny.png", "image/png", png.length, sha(png)).value().id();
        fixture.attachments().complete(alice, scope, meta("object-complete"), id, png);
        assertArrayEquals(png, fixture.attachments().independent(alice, scope, id).bytes());
        data.put(ArticleAttachmentService.objectKey(id), png);
        jdbc.update("UPDATE arte_article_attachment SET storage_state='EXTERNAL', payload=NULL WHERE id=?", id);
        assertArrayEquals(png, fixture.attachments().independent(alice, scope, id).bytes());
        fixture.attachments().retire(alice, scope, meta("retire-object"), id, 1);
        assertThrows(ArticleFailure.class, () -> fixture.attachments().independent(alice, scope, id));
        assertEquals("DELETE_PENDING", jdbc.queryForObject(
                "SELECT storage_state FROM arte_article_attachment WHERE id=?", String.class, id));
    }

    @Test
    void articleExportGrantUpgradeIsIdempotentAndDoesNotReviveRevokedGrant() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mysql != null);
        CollaborationFixture fixture = collaborationFixture();
        allowArticleFiles();
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("pre-ac3-article"), scope, null,
                "已有文章", articleDocument("正文"))).value().articleId();
        resource = new ResourceRef(scope.tenantId(), ARTICLE, id);
        String sql = Files.readString(Path.of("../arte-article/scripts/arte-article-ac3-existing-export-grants-mysql.sql"));
        String key = jdbc.queryForObject("SELECT resource_key FROM arte_platform_resource_access WHERE resource_id=?", String.class, id);
        assertEquals(1, jdbc.update("""
                DELETE FROM arte_platform_resource_grant
                WHERE resource_key=? AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.action'))='article:export'
                """, key));
        long before = root().aclVersion();
        assertFalse(services.authorization().check(alice, new AccessRequest(scope, resource, ARTICLE_EXPORT, "ac3-test")).allowed());
        ByteArrayResource migration = new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8));
        ScriptUtils.executeSqlScript(articleSchemaSession, migration);
        ScriptUtils.executeSqlScript(articleSchemaSession, migration);
        assertEquals(before + 1, root().aclVersion());
        assertTrue(services.authorization().check(alice, new AccessRequest(scope, resource, ARTICLE_EXPORT, "ac3-test")).allowed());
        var export = grants.findGrants(resource, new PageQuery(1, 30)).records().stream().filter(grant -> grant.action().equals(ARTICLE_EXPORT)).findFirst().orElseThrow();
        services.resources().revoke(alice, new ResourceAccessCommands.RevokeGrant(meta("revoke-export"), scope, resource,
                export.id(), root().aclVersion(), export.version()));
        ScriptUtils.executeSqlScript(articleSchemaSession, migration);
        assertEquals(before + 2, root().aclVersion());
        assertFalse(services.authorization().check(alice, new AccessRequest(scope, resource, ARTICLE_EXPORT, "ac3-test")).allowed());
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void articleCollectionAppliesCoreMemberContractAndVisibleTotals() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        ResourceCollection collection = fixture.collections().create(alice, scope, meta("create-collection"), "资料", "", null)
                .value().collection();
        ResourceRef one = createArticle(fixture, "一");
        ResourceRef two = createArticle(fixture, "二");
        ResourceRef three = createArticle(fixture, "三");
        List<ResourceRef> all = List.of(one, two, three);
        CollectionMemberChange append = memberChange(collection, "append", 0, CollectionMemberOperation.ADD, all);
        CommandReceipt<ResourceCollection> added = fixture.collections().changeMembers(alice, append);
        assertEquals(1, added.resultVersion());
        assertEquals(added.operationId(), fixture.collections().changeMembers(alice, append).operationId());
        assertEquals(1, fixture.collections().changeMembers(alice,
                memberChange(collection, "empty", 1, CollectionMemberOperation.ADD, List.of())).resultVersion());
        assertEquals(1, fixture.collections().changeMembers(alice,
                memberChange(collection, "duplicate", 1, CollectionMemberOperation.ADD, List.of(two))).resultVersion());
        resource = collection.resource();
        give("collection-reader", "bob", Set.of(COLLECTION_READ));
        assertEquals(0, fixture.collections().listMembers(bob, scope, resource, new PageQuery(1, 30)).members().total());
        for (ResourceRef article : List.of(one, three)) {
            resource = article;
            give("read-" + article.resourceId(), "bob", Set.of(ARTICLE_READ));
        }
        assertEquals(2, fixture.collections().listMembers(bob, scope, collection.resource(), new PageQuery(1, 1)).members().total());
        fixture.collections().changeMembers(alice,
                memberChange(collection, "sort", 1, CollectionMemberOperation.REORDER, List.of(three, one)));
        assertEquals(List.of(three, two, one), fixture.collections().listMembers(alice, scope, collection.resource(),
                new PageQuery(1, 30)).members().records());
        assertEquals(List.of(three, one), fixture.collections().listMembers(bob, scope, collection.resource(),
                new PageQuery(1, 30)).members().records());
        assertThrows(PlatformException.class, () -> fixture.collections().changeMembers(alice,
                memberChange(collection, "stale", 1, CollectionMemberOperation.REMOVE, List.of(two))));
        fixture.collections().changeMembers(alice, memberChange(collection, "remove", 2, CollectionMemberOperation.REMOVE, List.of(two)));
        fixture.collections().changeMembers(alice, memberChange(collection, "restore", 3, CollectionMemberOperation.ADD, List.of(two)));
        assertEquals(2, fixture.store().members(scope, collection.resource().resourceId(), List.of(two.resourceId()), false, 1, 0)
                .getFirst().generation());
        Scope other = services.workspaces().create(alice, new WorkspaceCommands.CreateWorkspace(meta("article-other"),
                scope.tenantId(), "其他空间", "")).value().scope();
        String outsider = fixture.writing().create(alice, new ArticleContracts.Create(meta("article-outsider"), other,
                null, "其他空间的文章", articleDocument("跨空间"))).value().articleId();
        assertThrows(PlatformException.class, () -> fixture.collections().changeMembers(alice,
                memberChange(collection, "cross-scope", 4, CollectionMemberOperation.ADD,
                        List.of(new ResourceRef(scope.tenantId(), ARTICLE, outsider)))));
        ResourceRef four = createArticle(fixture, "四");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Boolean>> outcomes = pool.invokeAll(List.of(
                    () -> changeWins(fixture, memberChange(collection, "race-add", 4, CollectionMemberOperation.ADD, List.of(four))),
                    () -> changeWins(fixture, memberChange(collection, "race-remove", 4, CollectionMemberOperation.REMOVE, List.of(one)))));
            assertNotEquals(outcomes.get(0).get(10, TimeUnit.SECONDS), outcomes.get(1).get(10, TimeUnit.SECONDS));
            assertEquals(5, fixture.collections().get(alice, scope, collection.resource()).membershipVersion());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void automaticSharingRechecksRulesAndRelationshipsWithoutRevokingIndependentSources() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        ResourceCollection collection = fixture.collections().create(alice, scope, meta("create-share-collection"), "共享", "", null)
                .value().collection();
        Container container = new Container(scope, collection.resource());
        ShareRule rule = fixture.sharing().create(alice, meta("auto-share"), container, new Recipient(RecipientKind.SUBJECT, "bob"),
                ShareMode.AUTOMATIC, null, 0, List.of(), List.of()).value().rule();
        ResourceRef first = createArticle(fixture, "甲");
        ResourceRef second = createArticle(fixture, "乙");
        String confirmation = fixture.sharing().joinPreview(alice, container).confirmation();
        fixture.collections().changeMembers(alice, memberChange(collection, "share-join", 0, CollectionMemberOperation.ADD,
                List.of(first, second)), confirmation);
        fixture.sharing().processPending();
        ArticleWriting.Target firstTarget = new ArticleWriting.Target(scope, first.resourceId());
        ArticleWriting.Target secondTarget = new ArticleWriting.Target(scope, second.resourceId());
        assertEquals(first.resourceId(), fixture.writing().get(bob, firstTarget).article().articleId());
        assertEquals(second.resourceId(), fixture.writing().get(bob, secondTarget).article().articleId());
        resource = first;
        give("independent-read", "bob", Set.of(ARTICLE_READ));
        fixture.collections().changeMembers(alice, memberChange(collection, "unjoin", 1, CollectionMemberOperation.REMOVE,
                List.of(first, second)));
        assertNotNull(fixture.writing().get(bob, firstTarget));
        assertThrows(ArticleFailure.class, () -> fixture.writing().get(bob, secondTarget));
        fixture.collections().changeMembers(alice, memberChange(collection, "rejoin", 2, CollectionMemberOperation.ADD,
                List.of(second)), confirmation);
        fixture.sharing().update(alice, meta("revoke-rule"), container, rule.id(), rule.version(), ShareMode.REVOKED, null);
        fixture.sharing().processPending();
        assertThrows(ArticleFailure.class, () -> fixture.writing().get(bob, secondTarget));
        assertNotNull(fixture.writing().get(bob, firstTarget));

        ShareItem item = fixture.sharing().preview(alice, container, 1).items().getFirst();
        assertFalse(fixture.sharing().preview(alice, container, 1,
                new Recipient(RecipientKind.SUBJECT, "bob"), null).items().getFirst().alreadyReadable());
        ShareRule secondRule = fixture.sharing().create(alice, meta("another-rule"), container,
                new Recipient(RecipientKind.SUBJECT, "bob"), ShareMode.AUTOMATIC, null, 3,
                List.of(new ArticleSharingService.Selection(item.articleId(), item.generation(), item.articleVersion(),
                        item.aclVersion())), List.of()).value().rule();
        fixture.sharing().update(alice, meta("freeze"), container, secondRule.id(), 0, ShareMode.FIXED, null);
        assertTrue(fixture.sharing().preview(alice, container, 1,
                new Recipient(RecipientKind.SUBJECT, "bob"), null).items().getFirst().alreadyReadable());
        fixture.collections().changeMembers(alice, memberChange(collection, "remove-fixed", 3,
                CollectionMemberOperation.REMOVE, List.of(second)));
        assertNotNull(fixture.writing().get(bob, secondTarget));
        tx.required(() -> {
            WorkspaceGovernanceLocks locks = new WorkspaceGovernanceLocks(tx, stores.tenants(), stores.workspaces(),
                    stores.tenantMembers(), stores.workspaceMembers(), stores.preferences());
            locks.scopes(alice.principal().subjectId(), List.of(scope));
            Workspace active = stores.workspaces().lock(scope).orElseThrow();
            assertTrue(stores.workspaces().replace(new Workspace(scope, active.name(), active.description(),
                    WorkspaceStateEnum.ARCHIVED, active.createdBy(), active.version() + 1, active.authEpoch() + 1,
                    active.createdAt(), active.updatedAt()), active.version()));
            return null;
        });
        assertThrows(PlatformException.class, () -> fixture.sharing().create(alice, meta("archive-denies-share"), container,
                new Recipient(RecipientKind.SUBJECT, "bob"), ShareMode.AUTOMATIC, null, 4, List.of(), List.of()));
        fixture.sharing().update(alice, meta("revoke-fixed"), container, secondRule.id(), 1, ShareMode.REVOKED, null);
        assertThrows(ArticleFailure.class, () -> fixture.writing().get(bob, secondTarget));
    }

    @Test
    void folderMovesAreScopedRejectCyclesAndCopyCreatesNewPrivateIdentity() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        allowFolderCreation();
        Folder parent = fixture.organization().createFolder(alice, scope, meta("parent"), "父目录", null, 0).value();
        Folder child = fixture.organization().createFolder(alice, scope, meta("child"), "子目录", parent.id(), 0).value();
        assertThrows(IllegalArgumentException.class, () -> fixture.organization().changeFolder(alice, scope, meta("cycle"),
                parent.id(), parent.version(), "move", null, child.id(), null));
        ResourceRef one = createArticle(fixture, "批量一");
        ResourceRef two = createArticle(fixture, "批量二");
        ArticleWriting.Target first = new ArticleWriting.Target(scope, one.resourceId());
        ArticleWriting.Target second = new ArticleWriting.Target(scope, two.resourceId());
        assertThrows(ArticleFailure.class, () -> fixture.organization().moveBatch(alice, scope, meta("stale-batch"),
                List.of(new ArticleOrganizationService.MoveItem(one.resourceId(), 1, 0),
                        new ArticleOrganizationService.MoveItem(two.resourceId(), 2, 0)), child.id(), null));
        assertNull(fixture.organization().position(alice, first).folderId());
        CommandMeta key = meta("move-batch");
        List<ArticleOrganizationService.MoveItem> items = List.of(new ArticleOrganizationService.MoveItem(one.resourceId(), 1, 0),
                new ArticleOrganizationService.MoveItem(two.resourceId(), 1, 0));
        CommandReceipt<Positions> moved = fixture.organization().moveBatch(alice, scope, key, items, child.id(), null);
        assertEquals(moved.operationId(), fixture.organization().moveBatch(alice, scope, key, items, child.id(), null).operationId());
        assertEquals(child.id(), fixture.organization().position(alice, second).folderId());
        resource = one;
        give("read-in-hidden-folder", "bob", Set.of(ARTICLE_READ));
        assertNull(fixture.organization().position(bob, first).folderId());
        assertNotNull(fixture.writing().get(bob, first));
        ArticleContracts.SaveReceipt copied = fixture.organization().copy(alice, first, meta("copy-article"),
                1, null, "副本", null).value();
        ArticleWriting.Target copy = new ArticleWriting.Target(scope, copied.articleId());
        assertNotEquals(one.resourceId(), copy.articleId());
        assertNotEquals(fixture.writing().get(alice, first).document().canonicalJson(),
                fixture.writing().get(alice, copy).document().canonicalJson());
        assertThrows(ArticleFailure.class, () -> fixture.writing().get(bob, copy));
        Folder currentChild = fixture.organization().folder(alice, scope, child.id());
        Folder copiedFolder = fixture.organization().copyFolder(alice, scope, meta("copy-folder"), child.id(),
                        currentChild.version(), null, "目录副本", List.of(new ArticleOrganizationService.CopyArticle(one.resourceId(), 1)))
                .value();
        assertEquals(1, fixture.organization().folderContents(alice, scope, copiedFolder.id(), new PageQuery(1, 30))
                .articles().size());
    }

    @Test
    void articleCatalogDropUsesActualSiblingOrderAndRejectsInvalidDestinations() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        allowFolderCreation();
        Folder first = fixture.organization().createFolder(alice, scope, meta("drag-first"), "目录一", null, 0).value();
        Folder second = fixture.organization().createFolder(alice, scope, meta("drag-second"), "目录二", null, 0).value();
        Folder nested = fixture.organization().createFolder(alice, scope, meta("drag-nested"), "子目录", first.id(), 0).value();
        var foreign = new Scope(scope.tenantId(), "other-workspace");
        assertThrows(IllegalArgumentException.class, () -> fixture.organization().changeFolder(alice, scope, meta("drag-cross"),
                second.id(), second.version(), "move", null, null, null,
                new DropPlacement(foreign, DropSide.INSIDE, null)));

        Folder liveFirst = fixture.organization().folder(alice, scope, first.id());
        assertThrows(IllegalArgumentException.class, () -> fixture.organization().changeFolder(alice, scope, meta("drag-cycle"),
                first.id(), liveFirst.version(), "move", null, nested.id(), null, new DropPlacement(scope, DropSide.INSIDE, null)));
        var root = fixture.organization().folderContents(alice, scope, null, new PageQuery(1, 20)).folders();
        Folder leading = root.getFirst();
        Folder trailing = root.getLast();
        fixture.organization().changeFolder(alice, scope, meta("drag-reorder"), trailing.id(), trailing.version(), "reorder", null,
                null, null, new DropPlacement(scope, DropSide.BEFORE, leading.id()));
        assertEquals(List.of(trailing.id(), leading.id()), fixture.organization().folderContents(alice, scope, null, new PageQuery(1, 20))
                .folders().stream().map(Folder::id).toList());

        var one = new ArticleWriting.Target(scope, createArticle(fixture, "文章一").resourceId());
        var two = new ArticleWriting.Target(scope, createArticle(fixture, "文章二").resourceId());
        var moved = fixture.organization().move(alice, one, meta("drag-article-in"), 1, 0, first.id(), 0, false,
                null, new DropPlacement(scope, DropSide.INSIDE, null)).value();
        assertEquals(first.id(), moved.folderId());
        assertThrows(ArticleFailure.class, () -> fixture.organization().move(alice, two, meta("drag-stale-anchor"), 1, 0,
                null, 0, true, null, new DropPlacement(scope, DropSide.BEFORE, one.articleId())));
        assertNull(fixture.organization().position(alice, two).folderId());
        fixture.organization().move(alice, two, meta("drag-article-before"), 1, 0, first.id(), 0, false,
                null, new DropPlacement(scope, DropSide.BEFORE, one.articleId()));
        assertEquals(List.of(two.articleId(), one.articleId()), fixture.organization()
                .folderContents(alice, scope, first.id(), new PageQuery(1, 20)).articles().stream().map(ArticleWriting.Summary::articleId).toList());
    }

    @Test
    void detachedCatalogListsOnlyReadableRootsAndRedactsTheirParents() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        allowFolderCreation();
        Folder hidden = fixture.organization().createFolder(alice, scope, meta("hidden"), "隐藏目录", null, 0).value();
        Folder shared = fixture.organization().createFolder(alice, scope, meta("shared"), "单独授权目录", hidden.id(), 0).value();
        Folder child = fixture.organization().createFolder(alice, scope, meta("shared-child"), "可读子目录", shared.id(), 0).value();
        ResourceRef loose = createArticle(fixture, "上级不可见的文章");
        ResourceRef inside = createArticle(fixture, "可从单独授权目录打开的文章");
        ResourceRef normal = createArticle(fixture, "空间根目录文章");
        fixture.organization().moveBatch(alice, scope, meta("move-loose"),
                List.of(new ArticleOrganizationService.MoveItem(loose.resourceId(), 1, 0)), hidden.id(), null);
        fixture.organization().moveBatch(alice, scope, meta("move-inside"),
                List.of(new ArticleOrganizationService.MoveItem(inside.resourceId(), 1, 0)), child.id(), null);

        resource = new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, shared.id());
        give("shared-folder", "bob", Set.of(ARTICLE_FOLDER_READ));
        resource = new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, child.id());
        give("shared-child-folder", "bob", Set.of(ARTICLE_FOLDER_READ));
        for (ResourceRef readable : List.of(loose, inside, normal)) {
            resource = readable;
            give("shared-article-" + readable.resourceId(), "bob", Set.of(ARTICLE_READ));
        }

        DetachedCatalogPage first = fixture.organization().detachedCatalog(bob, null, 1);
        assertEquals(List.of(shared.id()), first.folders().stream().map(Folder::id).toList());
        assertNull(first.folders().getFirst().parentId());
        assertTrue(first.articles().isEmpty());
        assertNotNull(first.nextCursor());
        assertThrows(IllegalArgumentException.class, () -> fixture.organization().detachedCatalog(alice, first.nextCursor(), 1));
        DetachedCatalogPage second = fixture.organization().detachedCatalog(bob, first.nextCursor(), 30);
        assertTrue(second.folders().isEmpty());
        assertEquals(List.of(loose.resourceId()), second.articles().stream().map(ArticleWriting.Summary::articleId).toList());
        assertNull(second.nextCursor());
        assertEquals(List.of(inside.resourceId()), fixture.organization().folderContents(bob, scope, child.id(), new PageQuery(1, 30))
                .articles().stream().map(ArticleWriting.Summary::articleId).toList());

        resource = new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, hidden.id());
        give("shared-formerly-hidden-folder", "bob", Set.of(ARTICLE_FOLDER_READ));
        DetachedCatalogPage reachable = fixture.organization().detachedCatalog(bob, null, 30);
        assertTrue(reachable.folders().isEmpty());
        assertTrue(reachable.articles().isEmpty());
    }

    @Test
    void articleOrganizationCapabilityAssemblesAndUsesTheHttpMemberContract() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        ResourceRef member = createArticle(fixture, "接口文章");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("ac2-fixture",
                    Map.of("arte.article.writing.enabled", "true", "arte.article.organization.enabled", "true")));
            context.registerBean(ArticlePersistenceContext.class, () -> new ArticlePersistenceContext(source, tx));
            registerLegacyArticleReads(context);
            registerLegacyArticleWrites(context);
            registerLegacyArticleOrganization(context);
            context.registerBean(ArticleRevisionCommands.class, () -> {
                var revisions = org.mockito.Mockito.mock(ArticleRevisionCommands.class);
                org.mockito.Mockito.when(revisions.createCollection(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any())).thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() ->
                        context.getBean(ArticleCollectionService.class).create(alice, call.getArgument(2), call.getArgument(1),
                                call.getArgument(3), call.getArgument(4), call.getArgument(5))));
                org.mockito.Mockito.when(revisions.changeCollectionMembers(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any())).thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() ->
                        context.getBean(ArticleCollectionService.class).changeMembers(alice, call.getArgument(1), call.getArgument(2))));
                return revisions;
            });
            context.registerBean(ArticleWritingQueries.class, () -> org.mockito.Mockito.mock(ArticleWritingQueries.class));
            context.registerBean("platformAuthorizationService", AuthorizationService.class, services::authorization);
            context.registerBean(DefaultResourceAccessService.class, services::resources);
            context.registerBean(WorkspaceWriteGuard.class, services::writeGuard);
            context.getBeanFactory().registerSingleton("workspaceMembershipStore", stores.workspaceMembers());
            context.registerBean(IdentityProvider.class, () -> identity);
            context.registerBean(ArticleActorResolver.class, () -> authentication -> Mono.just(alice));
            context.registerBean(PlatformIdGenerator.class, () -> () -> UUID.randomUUID().toString());
            context.getBeanFactory().registerSingleton("commandReceiptStore", stores.receipts());
            context.getBeanFactory().registerSingleton("publicOutboxStore", stores.outbox());
            context.getBeanFactory().registerSingleton("auditSink", stores.audit());
            context.register(ArticleModuleConfiguration.class);
            context.refresh();
            assertInstanceOf(ArticleCollectionService.class, context.getBean(ResourceCollectionService.class));
            var mvc = MockMvcBuilders.standaloneSetup(context.getBean(ArticleOrganizationController.class),
                    context.getBean(ArticleCapabilitiesController.class)).setControllerAdvice(new ArticleWritingErrors()).build();
            mvc.perform(get("/arte/article/capabilities").contextPath("/arte"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.implementationStage").value("AC2"));
            var queries = context.getBean(ArticleWritingQueries.class);
            org.mockito.Mockito.when(queries.detachedCatalog(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.isNull(),
                    org.mockito.ArgumentMatchers.eq(30))).thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() ->
                            context.getBean(ArticleOrganizationService.class).detachedCatalog(alice, call.getArgument(1), call.getArgument(2))));
            mvc.perform(asyncDispatch(mvc.perform(post("/arte/article/folders/detached").contextPath("/arte")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"limit\":30}")).andReturn()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.folders").isEmpty())
                    .andExpect(jsonPath("$.data.articles").isEmpty());
            String scopeJson = new PlatformJson().write(scope);
            var collectionRequest = mvc.perform(post("/arte/article/collections/create").contextPath("/arte")
                            .header("Idempotency-Key", "http-collection").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope\":" + scopeJson + ",\"name\":\"HTTP 集合\"}")).andReturn();
            String created = mvc.perform(asyncDispatch(collectionRequest))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            String id = tools.jackson.databind.json.JsonMapper.builder().build().readTree(created)
                    .path("data").path("value").path("collection").path("resource").path("resourceId").asString();
            String target = new PlatformJson().write(new Container(scope, new ResourceRef(scope.tenantId(), COLLECTION, id)));
            var addRequest = mvc.perform(post("/arte/article/collections/addItems").contextPath("/arte")
                            .header("Idempotency-Key", "http-members").contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"target":%s,"expectedMembershipVersion":0,"articleIds":["%s"]}
                                    """.formatted(target, member.resourceId()))).andReturn();
            mvc.perform(asyncDispatch(addRequest))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.value.membershipVersion").value(1));
        }
    }

    private void allowFolderCreation() {
        WorkspacePolicyViews.TenantPolicyView tenant = services.policies().getTenantPolicyView(alice, scope.tenantId());
        PolicyRules original = tenant.policy().rules();
        Set<ResourceType> types = new HashSet<>(original.allowedCreationTypes());
        types.add(ARTICLE_FOLDER);
        PolicyRules rules = new PolicyRules(types, original.extraCreationRoles(), original.guestAiAllowed(),
                original.personalCredentialsAllowed(), original.allowedProtocols(), original.allowedProviders(),
                original.allowedDestinations(), original.exportTypes(), original.egressTypes(), original.shareTargetKinds());
        TenantPolicy updated = services.policies().updateTenantPolicy(alice, new TenantCommands.UpdateTenantPolicy(meta("folder-tenant-policy"),
                scope.tenantId(), tenant.tenantVersion(), tenant.policy().version(), rules, tenant.policy().membersMayCreateWorkspace())).value();
        WorkspacePolicyViews.WorkspacePolicyView workspace = services.policies().getWorkspacePolicyView(alice, scope);
        services.policies().updateWorkspacePolicy(alice, new WorkspaceCommands.UpdateWorkspacePolicy(meta("folder-workspace-policy"),
                scope, workspace.workspaceVersion(), workspace.policy().version(), rules, updated.version()));
    }

    private boolean changeWins(OrganizationFixture fixture, CollectionMemberChange command) {
        try {
            fixture.collections().changeMembers(alice, command);
            return true;
        } catch (PlatformException conflict) {
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, conflict.getCode());
            return false;
        }
    }

    @Test
    void articleTagHttpWritesCheckVersionAndUpdateTheAuthorizedHomeFilter() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        resource = createArticle(fixture, "有标签的文章");
        createArticle(fixture, "未加标签的文章");
        String id = resource.resourceId();
        ArticleWriting.Target target = new ArticleWriting.Target(scope, id);
        give("tag-reader", "bob", Set.of(ARTICLE_READ));
        var mapper = SerializerFactory.buildJsonMapperWithoutTypeProperty();
        String targetJson = mapper.writeValueAsString(target);
        String first = mapper.writeValueAsString(Map.of("target", target, "expectedVersion", 1, "names", List.of("ＡＲＴＥ")));
        String clear = mapper.writeValueAsString(Map.of("target", target, "expectedVersion", 2, "names", List.of()));
        String filter = mapper.writeValueAsString(Map.of("workspaceFilters", List.of(scope), "view", "ALL", "tag", "arte"));
        try (var context = articleContext(Map.of("arte.article.writing.enabled", "true", "arte.article.organization.enabled", "true"))) {
            var revisions = context.getBean(ArticleRevisionCommands.class);
            org.mockito.Mockito.when(revisions.setTags(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyList()))
                    .thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() -> fixture.organization().setTags(alice,
                            call.getArgument(2), call.getArgument(1), call.getArgument(3), call.getArgument(4))));
            var queries = context.getBean(ArticleWritingQueries.class);
            org.mockito.Mockito.when(queries.tags(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() -> fixture.organization().tags(alice, call.getArgument(1))));
            var mvc = MockMvcBuilders.standaloneSetup(context.getBean(ArticleOrganizationController.class))
                    .setMessageConverters(new JacksonJsonHttpMessageConverter(mapper))
                    .setControllerAdvice(new ArticleWritingErrors()).build();
            var tagsPath = "/arte/article/tags/set";
            mvc.perform(asyncDispatch(mvc.perform(post(tagsPath).contextPath("/arte").header("Idempotency-Key", "tag-http-add")
                            .contentType(MediaType.APPLICATION_JSON).content(first)).andReturn()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.value.articleVersion").value(2));
            mvc.perform(asyncDispatch(mvc.perform(post("/arte/article/tags/get").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                            .content(targetJson)).andReturn()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.names[0]").value("ＡＲＴＥ"));
            assertEquals(List.of("ＡＲＴＥ"), fixture.organization().tags(bob, target).names());
            assertThrows(PlatformException.class, () -> fixture.organization().setTags(bob, target, meta("tag-reader-edit"), 2, List.of()));
            assertThrows(ArticleFailure.class, () -> fixture.organization().tags(carol, target));
            mvc.perform(asyncDispatch(mvc.perform(post("/arte/article/articles/organized").contextPath("/arte")
                    .contentType(MediaType.APPLICATION_JSON).content(filter)).andReturn()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
                    .andExpect(jsonPath("$.data.items[0].articleId").value(id));
            mvc.perform(asyncDispatch(mvc.perform(post(tagsPath).contextPath("/arte").header("Idempotency-Key", "tag-http-stale")
                            .contentType(MediaType.APPLICATION_JSON).content(first)).andReturn()))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
            mvc.perform(asyncDispatch(mvc.perform(post(tagsPath).contextPath("/arte").header("Idempotency-Key", "tag-http-clear")
                            .contentType(MediaType.APPLICATION_JSON).content(clear)).andReturn()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.value.names").isEmpty())
                    .andExpect(jsonPath("$.data.value.articleVersion").value(3));
            mvc.perform(asyncDispatch(mvc.perform(post("/arte/article/articles/organized").contextPath("/arte")
                    .contentType(MediaType.APPLICATION_JSON).content(filter)).andReturn()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        }
        assertEquals(1, fixture.writing().get(alice, target).article().revisionNo());
    }

    AnnotationConfigApplicationContext publicTagContext(ArticleSearchIndex index,
                                                        java.util.function.Supplier<TrustedActor> actor) throws Exception {
        collaborationFixture(null, index);
        String ddl = Files.readString(Path.of("scripts/arte-platform-tag-ddl-mysql.sql"));
        if (mysql == null) ddl = ddl.replaceAll("(?i)CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+", "")
                .replaceAll("(?i)ENGINE=InnoDB", "").replace("resource_id(192)", "resource_id");
        ScriptUtils.executeSqlScript(articleSchemaSession, new ByteArrayResource(ddl.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var switches = Map.<String, Object>of("arte.article.writing.enabled", "true", "arte.article.organization.enabled", "true",
                "arte.article.collaboration.enabled", "true", "arte.article.search.enabled", "true",
                "arte.platform.identity.enabled", "true",
                "arte.platform.persistence.enabled", "true", "arte.platform.workspace.enabled", "true");
        return articleContext(switches, index, actor);
    }

    @Test
    void publicArticleTagsShareAuthorityWithListsSearchAndProjection() throws Exception {
        var index = new TestArticleIndex();
        try (var context = publicTagContext(index, () -> alice)) {
            var tags = context.getBean(com.arte.core.api.tag.ResourceTagService.class);
            var writing = context.getBean(ArticleWritingService.class);
            var organization = context.getBean(ArticleOrganizationService.class);
            var search = context.getBean(ArticleSearchService.class);
            var projection = context.getBean(ArticleProjectionService.class);
            assertTrue(context.getBean(ArticleCapabilitiesController.class).capabilities().block(java.time.Duration.ofSeconds(5)).getData().capabilities().get("publicTags"));
            String articleId = writing.create(alice, new ArticleContracts.Create(meta("public-tag-create-article"),
                    scope, null, "测试公共标签", articleDocument("公共标签检索正文"))).value().articleId();
            resource = new ResourceRef(scope.tenantId(), ARTICLE, articleId);
            give("public-tag-reader", "bob", Set.of(ARTICLE_READ));
            var article = new ArticleWriting.Target(scope, articleId);
            var target = new com.arte.core.pojo.tag.ResourceTags.Target(scope, resource);
            var parent = tags.create(carol, scope, null, "技术", meta("public-tag-root")).value();
            var child = tags.create(carol, scope, parent.id(), "Ｊａｖａ", meta("public-tag-child")).value();
            assertThrows(PlatformException.class, () -> tags.getBindings(carol, target));
            assertThrows(PlatformException.class, () -> tags.setBindings(bob, target, List.of(child.id()), 1, meta("public-tag-reader-write")));
            var applied = tags.setBindings(alice, target, List.of(child.id()), 1, meta("public-tag-bind"));
            assertEquals(2, applied.resultVersion());
            assertEquals(1, writing.get(alice, article).article().revisionNo());
            assertEquals(2, writing.get(alice, article).article().articleVersion());
            assertEquals(List.of(child.id()), tags.getBindings(bob, target).tags().stream().map(node -> node.id()).toList());
            assertEquals(CommandDeliveryEnum.REPLAYED, tags.setBindings(alice, target, List.of(child.id()), 1, meta("public-tag-bind")).delivery());
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, assertThrows(PlatformException.class,
                    () -> tags.setBindings(alice, target, List.of(), 1, meta("public-tag-stale"))).getCode());
            assertThrows(ArticleFailure.class, () -> organization.setTags(alice, article, meta("old-article-tag"), 2, List.of("旧入口")));

            var home = new ArticleContracts.HomeQuery(List.of(scope), null, 20);
            var selection = new ArticleSearch.TagSelection(scope, child.id());
            assertEquals(articleId, writing.list(bob, home, FeedView.ALL, null, selection).items().getFirst().articleId());
            assertTrue(writing.list(carol, home, FeedView.ALL, null, selection).items().isEmpty());
            assertTrue(writing.list(bob, home, FeedView.ALL, null, new ArticleSearch.TagSelection(scope, parent.id())).items().isEmpty());
            assertEquals(1, writing.list(bob, home, FeedView.ALL, "java", null).items().size());
            var mapper = SerializerFactory.buildJsonMapperWithoutTypeProperty();
            var mvc = MockMvcBuilders.standaloneSetup(context.getBean(ArticleOrganizationController.class),
                            context.getBean(ArticleSearchController.class)).setControllerAdvice(new ArticleWritingErrors())
                    .setMessageConverters(new JacksonJsonHttpMessageConverter(mapper)).build();
            var selected = Map.of("workspaceFilters", List.of(scope), "limit", 20, "tagSelection", selection);
            mvc.perform(asyncDispatch(mvc.perform(post("/arte/article/articles/organized").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(selected))).andReturn())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].articleId").value(articleId));
            var missing = Map.of("workspaceFilters", List.of(scope), "limit", 20,
                    "tagSelection", new ArticleSearch.TagSelection(scope, "missing-tag-id"));
            mvc.perform(asyncDispatch(mvc.perform(post("/arte/article/articles/organized").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsString(missing))).andReturn())).andExpect(status().isNotFound());

            projection.poll();
            var key = List.of(ArticleSearchStore.INITIAL_GENERATION, ArticleSearch.Kind.PRIVATE, articleId);
            assertEquals(List.of("Ｊａｖａ"), index.documents.get(key).facets().tagNames());
            var renamed = tags.rename(carol, scope, child.id(), "JVM", child.version(), meta("public-tag-rename")).value();
            assertTrue(writing.list(bob, home, FeedView.ALL, "java", null).items().isEmpty());
            assertEquals(1, writing.list(bob, home, FeedView.ALL, "jvm", null).items().size());
            projection.poll();
            assertEquals(List.of("JVM"), index.documents.get(key).facets().tagNames());
            assertEquals(2, index.documents.get(key).sourceVersion());

            var indexed = new ArticleSearch.Query(List.of(scope), "测试", null, 20, ArticleSearch.Mode.INDEXED,
                    FeedView.ALL, null, null, false, selection);
            assertEquals(1, search.query(bob, indexed).items().size());
            var queries = context.getBean(ArticleWritingQueries.class);
            org.mockito.Mockito.when(queries.searchIndexed(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(call -> reactor.core.publisher.Mono.fromCallable(() -> search.query(alice, call.getArgument(1))));
            var indexedRequest = mvc.perform(post("/arte/article/search/query").contextPath("/arte").contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsString(indexed))).andReturn();
            mvc.perform(asyncDispatch(indexedRequest)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].article.articleId").value(articleId));
            tags.archive(carol, scope, child.id(), renamed.version(), meta("public-tag-archive"));
            assertEquals(1, search.query(bob, indexed).items().size());
            assertEquals(2, tags.getBindings(bob, target).resourceVersion());
            tags.setBindings(alice, target, List.of(), 2, meta("public-tag-unbind"));
            assertTrue(search.query(bob, indexed).items().isEmpty());
            assertEquals(PlatformErrorCodeEnum.TAG_ARCHIVED, assertThrows(PlatformException.class,
                    () -> tags.setBindings(alice, target, List.of(child.id()), 3, meta("public-tag-archived-rebind"))).getCode());
            assertEquals(1, writing.get(alice, article).article().revisionNo());
        }
    }

    @Test
    void personalListsTagsAndArticleRestrictionKeepContentAuthorization() throws Exception {
        OrganizationFixture fixture = organizationFixture();
        resource = createArticle(fixture, "收藏");
        ArticleWriting.Target target = new ArticleWriting.Target(scope, resource.resourceId());
        give("favorite-reader", "bob", Set.of(ARTICLE_READ));
        fixture.organization().personal(bob, target, meta("read-article"), null);
        fixture.organization().personal(bob, target, meta("favorite-article"), true);
        assertEquals(1, fixture.writing().list(bob, ArticleContracts.HomeQuery.allAccessible(), FeedView.RECENT, null).items().size());
        assertEquals(1, fixture.writing().list(bob, ArticleContracts.HomeQuery.allAccessible(), FeedView.FAVORITES, null).items().size());
        assertEquals(0, fixture.writing().list(alice, ArticleContracts.HomeQuery.allAccessible(), FeedView.FAVORITES, null).items().size());
        assertEquals(List.of("ＡＲＴＥ"), fixture.organization().setTags(alice, target, meta("tags"), 1,
                List.of("ＡＲＴＥ", "arte")).value().names());
        assertEquals(1, fixture.writing().list(bob, ArticleContracts.HomeQuery.allAccessible(), FeedView.SHARED, "arte").items().size());
        Restriction prior = fixture.organization().restriction(alice, target);
        Restriction restricted = fixture.organization().restrict(alice, target, meta("restrict"), RestrictionMode.ALLOW_LIST,
                List.of("alice"), prior.articleVersion(), prior.aclVersion()).value();
        assertEquals(0, fixture.writing().list(bob, ArticleContracts.HomeQuery.allAccessible(), FeedView.RECENT, null).items().size());
        assertThrows(ArticleFailure.class, () -> fixture.organization().tags(bob, target));
        fixture.organization().restrict(alice, target, meta("release-restriction"), RestrictionMode.UNRESTRICTED, List.of(),
                restricted.articleVersion(), restricted.aclVersion());
        assertEquals(1, fixture.writing().list(bob, ArticleContracts.HomeQuery.allAccessible(), FeedView.FAVORITES, null).items().size());
        give("handoff-manager", "bob", Set.of(RESOURCE_ACCESS_MANAGE));
        Restriction open = fixture.organization().restriction(alice, target);
        fixture.organization().restrict(alice, target, meta("keep-other-manager"), RestrictionMode.ALLOW_LIST,
                List.of("bob"), open.articleVersion(), open.aclVersion());
        assertNotNull(fixture.writing().get(bob, target));
        assertThrows(ArticleFailure.class, () -> fixture.writing().get(alice, target));
    }

    private ResourceRef createArticle(OrganizationFixture fixture, String name) {
        String id = fixture.writing().create(alice, new ArticleContracts.Create(meta("article-" + name), scope, null,
                name, articleDocument(name))).value().articleId();
        return new ResourceRef(scope.tenantId(), ARTICLE, id);
    }

    private CollectionMemberChange memberChange(ResourceCollection collection, String key, long version,
                                                CollectionMemberOperation operation, List<ResourceRef> refs) {
        return new CollectionMemberChange(meta(key), scope, collection.resource(), version, operation, refs);
    }

    @Test
    void articleCreateSaveReplayDraftIsolationAndRestoreAreAtomic() throws Exception {
        var writing = writingService();
        var create = new ArticleContracts.Create(meta("article-new"), scope, null, "", articleDocument(""));
        var original = writing.create(alice, create);
        var target = new ArticleWriting.Target(scope, original.value().articleId());
        assertEquals(original.operationId(), writing.create(alice, create).operationId());
        assertEquals(1, count("arte_article_document"));
        assertEquals(1, count("arte_article_revision"));
        assertThrows(ArticleFailure.class, () -> writing.get(carol, target));
        assertEquals(List.of(target.articleId()), writing.list(alice, ArticleContracts.HomeQuery.allAccessible())
                .items().stream().map(ArticleWriting.Summary::articleId).toList());
        assertTrue(writing.list(carol, ArticleContracts.HomeQuery.allAccessible()).items().isEmpty());

        long version = original.value().articleVersion();
        var command = new ArticleContracts.Save(meta("save-once"), scope, target.articleId(), version,
                ArticleContracts.SaveReason.AUTO_SAVE, "短文", articleDocument("甲"));
        long events = count("arte_platform_outbox");
        var saved = writing.save(alice, command);
        assertEquals(saved.operationId(), writing.save(alice, command).operationId());
        assertEquals(saved.operationId(), writing.receipt(alice, scope, "article:save", "save-once").operationId());
        assertEquals(events + 1, count("arte_platform_outbox"));
        assertEquals(2, count("arte_article_revision"));
        assertThrows(ArticleFailure.class, () -> writing.save(alice, new ArticleContracts.Save(meta("stale"), scope,
                target.articleId(), version, ArticleContracts.SaveReason.AUTO_SAVE, "冲突", articleDocument("乙"))));
        var noChange = writing.save(alice, new ArticleContracts.Save(meta("same-content"), scope, target.articleId(),
                saved.value().articleVersion(), ArticleContracts.SaveReason.MANUAL_SAVE, "短文", articleDocument("甲")));
        assertTrue(noChange.value().noChange());
        assertEquals(events + 1, count("arte_platform_outbox"));

        resource = new ResourceRef(scope.tenantId(), ARTICLE, target.articleId());
        give("article-reader", "bob", Set.of(ARTICLE_READ));
        assertTrue(writing.get(bob, target).document().canonicalJson().contains("甲"));
        var checkpoint = writing.checkpoint(alice, meta("checkpoint"), target, saved.value().revisionNo(), "初稿");
        assertEquals(checkpoint.operationId(), writing.checkpoint(alice, meta("checkpoint"), target,
                saved.value().revisionNo(), "初稿").operationId());
        assertEquals(List.of("初稿"), writing.history(bob, target, null).getFirst().checkpointNames());
        assertEquals(saved.value().articleVersion(), writing.get(bob, target).article().articleVersion());
        assertEquals(events + 2, count("arte_platform_outbox"));
        var draft = writing.createDraft(alice, meta("draft-new"), target, "editor-1", saved.value().articleVersion(),
                saved.value().revisionNo(), articleDocument("私有")).value();
        assertThrows(ArticleFailure.class, () -> writing.draft(bob, target, draft.draftId()));
        assertTrue(writing.drafts(bob, target).isEmpty());
        assertEquals(draft.draftId(), writing.drafts(alice, target).getFirst().draft().draftId());
        assertFalse(writing.get(bob, target).document().canonicalJson().contains("私有"));
        var synced = writing.syncDraft(alice, new ArticleContracts.SyncDraft(meta("draft-sync"), scope,
                target.articleId(), draft.draftId(), "editor-1", draft.draftRevision(), draft.baseArticleVersion(),
                draft.baseRevision(), articleDocument("已同步"))).value();
        assertEquals(2, count("arte_article_revision"));
        assertEquals(events + 2, count("arte_platform_outbox"));
        var committed = writing.commitDraft(alice, meta("draft-commit"), target, draft.draftId(),
                synced.draftRevision(), synced.baseArticleVersion()).value();
        assertTrue(writing.get(bob, target).document().canonicalJson().contains("已同步"));
        var conflict = assertThrows(ArticleFailure.class, () -> writing.restore(alice, meta("restore-stale"), target,
                saved.value().articleVersion(), 1));
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, conflict.code());
        assertEquals(committed.revisionNo(), writing.get(bob, target).article().revisionNo());
        assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                assertThrows(PlatformException.class, () -> writing.restore(bob, meta("reader-restore"), target,
                        committed.articleVersion(), 1)).getCode());
        var restored = writing.restore(alice, meta("restore-first"), target, committed.articleVersion(), 1).value();
        assertEquals(4, restored.revisionNo());
        assertEquals(List.of(4L, 3L, 2L, 1L), writing.history(bob, target, null).stream()
                .map(ArticleWriting.RevisionSummary::revisionNo).toList());
        assertFalse(writing.get(bob, target).document().canonicalJson().contains("已同步"));
        var metadata = new ArticleWriting.Metadata("摘要", "https://example.test/cover.jpg", "note");
        writing.updateMetadata(alice, meta("article-metadata"), target, restored.articleVersion(), "", metadata);
        assertEquals(metadata, writing.get(bob, target).metadata());
        assertEquals(metadata.cover(), writing.list(bob, ArticleContracts.HomeQuery.allAccessible())
                .items().getFirst().cover());
        assertTrue(writing.revision(bob, target, 3).document().canonicalJson().contains("已同步"));
    }

    @Test
    void concurrentArticleSavesCannotBothCommitTheSameBase() throws Exception {
        var writing = writingService();
        var otherWriter = reconnectArticleWriter();
        var created = writing.create(alice, new ArticleContracts.Create(meta("article-new"), scope, null,
                "", articleDocument(""))).value();
        var ready = new CountDownLatch(2);
        var begin = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var attempts = new ArrayList<Future<Boolean>>();
            for (var node : List.of(writing, otherWriter)) {
                String value = node == writing ? "第一份" : "第二份";
                attempts.add(executor.submit(() -> {
                    ready.countDown();
                    if (!begin.await(5, TimeUnit.SECONDS)) throw new AssertionError("start timed out");
                    try {
                        node.save(alice, new ArticleContracts.Save(meta(value), scope, created.articleId(),
                                created.articleVersion(), ArticleContracts.SaveReason.AUTO_SAVE, "", articleDocument(value)));
                        return true;
                    } catch (ArticleFailure failure) {
                        assertEquals(ArticleErrorCode.VERSION_CONFLICT, failure.code());
                        return false;
                    }
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            begin.countDown();
            assertNotEquals(attempts.get(0).get(15, TimeUnit.SECONDS), attempts.get(1).get(15, TimeUnit.SECONDS));
            assertEquals(2, count("arte_article_revision"));
        } finally {
            begin.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "platform.acl.test.mysql", matches = ".+")
    void articleReleaseSchemaAndOriginalReceiptsSurviveIndependentReassemblyOnMySql() throws Exception {
        // 正式发布顺序 AC0 → AC2 → AC3 → AC4 → AC6，平台授权表由夹具先安装。
        var fixture = collaborationFixture(null, new TestArticleIndex());
        String ddl = Files.readString(Path.of("../arte-article/scripts/arte-article-ac6-ddl-mysql.sql"));
        ScriptUtils.executeSqlScript(articleSchemaSession, new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8)));
        new ArticleAiStore(new ArticlePersistenceContext(source, tx));
        var first = fixture.writing();
        var created = first.create(alice, new ArticleContracts.Create(meta("restart-create"), scope, null, "复原",
                articleDocument("初始版本"))).value();
        var target = new ArticleWriting.Target(scope, created.articleId());
        var save = new ArticleContracts.Save(meta("restart-save"), scope, target.articleId(), created.articleVersion(),
                ArticleContracts.SaveReason.MANUAL_SAVE, "复原", articleDocument("已确认版本"));
        var committed = first.save(alice, save);
        long events = count("arte_platform_outbox");

        var reassembled = reconnectArticleWriter();
        assertEquals(committed.operationId(), reassembled.receipt(alice, scope, "article:save", "restart-save").operationId());
        assertEquals(committed.operationId(), reassembled.save(alice, save).operationId());
        assertTrue(reassembled.get(alice, target).document().canonicalJson().contains("已确认版本"));
        assertThrows(ArticleFailure.class, () -> reassembled.get(carol, target));
        assertEquals(2, count("arte_article_revision"));
        assertEquals(events, count("arte_platform_outbox"));
    }

    static ArticleContracts.DocumentInput articleDocument(String text) {
        String paragraph = text.isEmpty() ? "" : ",\"content\":[{\"type\":\"text\",\"text\":\"" + text + "\"}]";
        return new ArticleContracts.DocumentInput(ArticleContracts.SCHEMA_VERSION,
                "{\"type\":\"doc\",\"content\":[{\"type\":\"paragraph\",\"attrs\":{\"nodeId\":\"p1\"}" + paragraph + "}]}");
    }

    @Test
    void articleHttpCreatesAndReadsTheScopedDocumentAndRejectsInvalidTrees() throws Exception {
        var writing = writingService();
        var queries = org.mockito.Mockito.mock(ArticleWritingQueries.class);
        org.mockito.Mockito.when(queries.get(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> Mono.fromCallable(() -> writing.get(alice, call.getArgument(1)).withLoginNames("alice-login", "alice-login")));
        org.mockito.Mockito.when(queries.history(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.isNull()))
                .thenAnswer(call -> Mono.fromCallable(() -> writing.history(alice, call.getArgument(1), null).stream()
                        .map(revision -> new ArticleWritingQueries.HistoryEntry(revision, "alice-login")).toList()));
        org.mockito.Mockito.when(queries.folderOptions(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(scope),
                        org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(true)))
                .thenAnswer(call -> Mono.fromCallable(() -> writing.creationFolders(alice, scope, null)));
        var revisions = org.mockito.Mockito.mock(ArticleRevisionCommands.class);
        org.mockito.Mockito.when(revisions.create(org.mockito.ArgumentMatchers.nullable(org.springframework.security.core.Authentication.class),
                        org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> Mono.just(tx.required(() -> writing.create(alice, call.getArgument(1)))));
        var mvc = MockMvcBuilders.standaloneSetup(new ArticleWritingController(revisions, queries))
                .setControllerAdvice(new ArticleWritingErrors()).build();
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        String scopeJson = json.writeValueAsString(scope);
        String input = """
                {"scope":%s,"title":"", "document":{"schemaVersion":"%s","json":%s}}
                """.formatted(scopeJson, ArticleContracts.SCHEMA_VERSION, articleDocument("").canonicalJson());
        var request = mvc.perform(post("/arte/article/articles/create").contextPath("/arte")
                        .header("Idempotency-Key", "http-create").contentType(MediaType.APPLICATION_JSON).content(input)).andReturn();
        String output = mvc.perform(asyncDispatch(request))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.value.revisionNo").value(1))
                .andReturn().getResponse().getContentAsString();
        String id = json.readTree(output).path("data").path("value").path("articleId").asString();
        var detailRequest = mvc.perform(post("/arte/article/articles/get").contextPath("/arte")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"scope":%s,"articleId":"%s"}
                                """.formatted(scopeJson, id))).andReturn();
        mvc.perform(asyncDispatch(detailRequest))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.article.articleId").value(id))
                .andExpect(jsonPath("$.data.authorLoginName").value("alice-login"))
                .andExpect(jsonPath("$.data.updatedByLoginName").value("alice-login"))
                .andExpect(jsonPath("$.data.document.schemaVersion").value(ArticleContracts.SCHEMA_VERSION));
        var historyRequest = mvc.perform(post("/arte/article/revisions/list").contextPath("/arte")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"target":{"scope":%s,"articleId":"%s"}}
                                """.formatted(scopeJson, id)))
                .andReturn();
        mvc.perform(asyncDispatch(historyRequest))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].revisionNo").value(1))
                .andExpect(jsonPath("$.data[0].origin").value("CREATE"))
                .andExpect(jsonPath("$.data[0].createdBy").value(alice.principal().subjectId()))
                .andExpect(jsonPath("$.data[0].createdByLoginName").value("alice-login"))
                .andExpect(jsonPath("$.data[0].checkpointNames").isEmpty());
        mvc.perform(post("/arte/article/articles/create").contextPath("/arte")
                        .header("Idempotency-Key", "http-invalid").contentType(MediaType.APPLICATION_JSON)
                        .content(input.replace("\"paragraph\"", "\"unknownNode\"")))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("INVALID_DOCUMENT"));
        var foldersRequest = mvc.perform(post("/arte/article/folders/creationOptions").contextPath("/arte")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"scope\":" + scopeJson + "}")).andReturn();
        mvc.perform(asyncDispatch(foldersRequest))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        assertEquals(1, count("arte_article_document"));
    }

    @Test
    void registrationCreatesExplicitInitialGrantsAndNoAdministratorOverride() {
        register();
        assertEquals(ResourceVisibilityEnum.EXPLICIT, root().visibility());
        assertTrue(allowed(alice, MODEL_USE));
        assertTrue(allowed(alice, RESOURCE_ACCESS_MANAGE));
        assertFalse(allowed(bob, MODEL_READ));
        assertFalse(allowed(carol, MODEL_READ));
        var decision = services.authorization().check(alice, request(MODEL_USE));
        assertEquals(0L, decision.versions().aclVersion());
        assertEquals(0L, decision.versions().resourceVersion());
        assertEquals(8, services.resources().listGrants(alice, scope, resource, new PageQuery(1, 100)).total());
    }

    @Test
    void articleFolderAndAttachmentCreationRequireExplicitPolicyAtBothLevels() {
        resource = new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, "folder-1");
        assertEquals(PlatformErrorCodeEnum.POLICY_DENIED, assertThrows(PlatformException.class, this::register).getCode());
        assertEquals(0, count("test_model"));
        var tenant = services.policies().getTenantPolicyView(alice, scope.tenantId());
        var original = tenant.policy().rules();
        var types = new HashSet<>(original.allowedCreationTypes());
        types.addAll(Set.of(ARTICLE_FOLDER, ARTICLE_ATTACHMENT));
        var rules = new PolicyRules(types, original.extraCreationRoles(), original.guestAiAllowed(),
                original.personalCredentialsAllowed(), original.allowedProtocols(), original.allowedProviders(),
                original.allowedDestinations(), original.exportTypes(), original.egressTypes(), original.shareTargetKinds());
        var updated = services.policies().updateTenantPolicy(alice, new TenantCommands.UpdateTenantPolicy(meta("ac0-tenant-policy"),
                scope.tenantId(), tenant.tenantVersion(), tenant.policy().version(), rules, tenant.policy().membersMayCreateWorkspace())).value();
        assertEquals(PlatformErrorCodeEnum.POLICY_DENIED, assertThrows(PlatformException.class, this::register).getCode());
        var workspace = services.policies().getWorkspacePolicyView(alice, scope);
        services.policies().updateWorkspacePolicy(alice, new WorkspaceCommands.UpdateWorkspacePolicy(meta("ac0-workspace-policy"),
                scope, workspace.workspaceVersion(), workspace.policy().version(), rules, updated.version()));

        register();
        assertEquals(ResourceVisibilityEnum.EXPLICIT, root().visibility());
        assertTrue(allowed(alice, ARTICLE_FOLDER_READ));
        assertFalse(allowed(carol, ARTICLE_FOLDER_READ));
        assertFalse(allowed(alice, ARTICLE_FOLDER_RESTORE));
        jdbc.update("UPDATE test_model SET state='TRASHED' WHERE id=?", resource.resourceId());
        assertTrue(allowed(alice, ARTICLE_FOLDER_RESTORE));
        assertFalse(allowed(alice, ARTICLE_FOLDER_READ));

        resource = new ResourceRef(scope.tenantId(), ARTICLE_ATTACHMENT, "attachment-1");
        tx.required(() -> {
            jdbc.update("INSERT INTO test_model VALUES(?,?,?,'UPLOADING',0,'alice')", resource.resourceId(), scope.tenantId(), scope.workspaceId());
            return services.resources().registerCreated(alice, descriptor.findCurrent(resource).orElseThrow(), meta("register-attachment"));
        });
        assertFalse(allowed(alice, ARTICLE_ATTACHMENT_READ));
        assertTrue(allowed(alice, ARTICLE_ATTACHMENT_DELETE));
        jdbc.update("UPDATE test_model SET state='READY' WHERE id=?", resource.resourceId());
        assertTrue(allowed(alice, ARTICLE_ATTACHMENT_ATTACH));
        assertFalse(allowed(carol, ARTICLE_ATTACHMENT_READ));
    }

    @Test
    void archivedArticlePermitsExplicitWithdrawalButBlocksWriteRestoreAndNewPublication() {
        resource = new ResourceRef(scope.tenantId(), ARTICLE, "article-1");
        register();
        assertTrue(allowed(alice, ARTICLE_PUBLISH)); // 公共动作资格；实际发布仍须独立交付政策
        assertFalse(allowed(carol, ARTICLE_WITHDRAW));
        assertTrue(allowed(alice, ARTICLE_LINK_CREATE));
        assertFalse(allowed(carol, ARTICLE_LINK_REVOKE));
        var registry = com.arte.core.application.access.DefaultActionRegistry.standard();
        assertFalse(registry.find(ARTICLE_LINK_CREATE).orElseThrow().shareDelegable());
        assertFalse(registry.find(ARTICLE_LINK_REVOKE).orElseThrow().shareDelegable());
        var grant = give("article-read", "bob", Set.of(ARTICLE_READ)).value().grants().getFirst();
        tx.required(() -> {
            new WorkspaceGovernanceLocks(tx, stores.tenants(), stores.workspaces(), stores.tenantMembers(),
                    stores.workspaceMembers(), stores.preferences()).scopes("alice", List.of(scope));
            var current = stores.workspaces().lock(scope).orElseThrow();
            assertTrue(stores.workspaces().replace(new Workspace(scope, current.name(), current.description(),
                    WorkspaceStateEnum.ARCHIVED, current.createdBy(), current.version() + 1, current.authEpoch() + 1,
                    current.createdAt(), current.updatedAt()), current.version()));
            return null;
        });
        assertTrue(allowed(alice, ARTICLE_WITHDRAW));
        assertTrue(allowed(alice, ARTICLE_LINK_REVOKE));
        assertFalse(allowed(alice, ARTICLE_LINK_CREATE));
        assertTrue(allowed(bob, ARTICLE_READ));
        assertFalse(allowed(alice, ARTICLE_PUBLISH));
        assertFalse(allowed(alice, ARTICLE_EDIT));
        assertFalse(allowed(alice, ARTICLE_RESTORE));
        assertFalse(allowed(alice, ARTICLE_EGRESS));
        revoke(grant, "revoke-after-archive");
        assertFalse(allowed(bob, ARTICLE_READ));
    }

    @Test
    void registerRequiresOriginalTransactionAndTrustedDescriptor() {
        var d = new ResourceDescriptor(resource, new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId()), "ACTIVE", 0, "alice");
        assertThrows(IllegalStateException.class, () -> services.resources().registerCreated(alice, d, meta("outside")));
        assertThrows(PlatformException.class, () -> tx.required(() -> {
            jdbc.update("INSERT INTO test_model VALUES(?,?,?,'ACTIVE',1,'alice')", resource.resourceId(), scope.tenantId(), scope.workspaceId());
            return services.resources().registerCreated(alice, d, meta("wrong-version"));
        }));
        assertEquals(0, count("test_model"));
        assertEquals(0, count("arte_platform_resource_access"));
    }

    @Test
    void grantsAreIndependentAndRevokeReceiptsRoundTripVoid() {
        register();
        var first = give("g1", "bob", Set.of(MODEL_USE)).value().grants().getFirst();
        var second = give("g2", "bob", Set.of(MODEL_USE)).value().grants().getFirst();
        revoke(first, "r1");
        assertTrue(allowed(bob, MODEL_USE));
        var command = new ResourceAccessCommands.RevokeGrant(meta("r2"), scope, resource, second.id(), root().aclVersion(), second.version());
        services.resources().revoke(alice, command);
        assertFalse(allowed(bob, MODEL_USE));
        assertEquals(CommandDeliveryEnum.REPLAYED, services.resources().revoke(alice, command).delivery());
        assertEquals(10, count("arte_platform_resource_grant"));
    }

    @Test
    void grantReplayNormalizesActionSetAndRejectsDifferentPayload() {
        register();
        var command = grantCommand("same", 0, "bob", new LinkedHashSet<>(List.of(MODEL_USE, MODEL_READ)));
        var applied = services.resources().grant(alice, command);
        var replay = services.resources().grant(alice, grantCommand("same", 0, "bob", new LinkedHashSet<>(List.of(MODEL_READ, MODEL_USE))));
        assertEquals(CommandDeliveryEnum.REPLAYED, replay.delivery());
        assertEquals(applied.value(), replay.value());
        assertThrows(PlatformException.class, () -> services.resources().grant(alice, grantCommand("same", 0, "bob", Set.of(MODEL_EDIT))));
        assertEquals(1, root().aclVersion());
    }

    @Test
    void subjectGenerationAndMembershipStateOverrideDirectGrant() {
        register();
        give("g", "bob", Set.of(MODEL_USE));
        assertTrue(allowed(bob, MODEL_USE));
        jdbc.update("UPDATE arte_platform_workspace_member SET state=1 WHERE subject_id='bob'");
        assertFalse(allowed(bob, MODEL_USE));
        jdbc.update("UPDATE arte_platform_workspace_member SET state=0,generation=1,version=2 WHERE subject_id='bob'");
        assertFalse(allowed(bob, MODEL_USE));
        give("new-membership", "bob", Set.of(MODEL_USE));
        assertTrue(allowed(bob, MODEL_USE));
    }

    @Test
    void visibilityChangeOnlyRevokesModeManagedSources() {
        register();
        give("direct", "bob", Set.of(MODEL_READ));
        services.resources().changeVisibility(alice, new ResourceAccessCommands.ChangeVisibility(meta("shared"), scope, resource, root().aclVersion(),
                ResourceVisibilityEnum.SPACE_SHARED, List.of(new VisibilityGrant(new GrantRecipient.Space(scope), Set.of(MODEL_USE), null))));
        assertTrue(allowed(bob, MODEL_USE));
        assertTrue(allowed(carol, MODEL_USE));
        services.resources().changeVisibility(alice, new ResourceAccessCommands.ChangeVisibility(meta("private"), scope, resource, root().aclVersion(), ResourceVisibilityEnum.EXPLICIT, List.of()));
        assertFalse(allowed(bob, MODEL_USE));
        assertTrue(allowed(bob, MODEL_READ));
        assertFalse(allowed(carol, MODEL_USE));
    }

    @Test
    void sharingCannotDelegateGovernanceOrActionsNotHeld() {
        register();
        give("share-to-bob", "bob", Set.of(MODEL_USE, MODEL_SHARE));
        assertThrows(PlatformException.class, () -> services.resources().grant(bob, grantCommand("escalate", root().aclVersion(), "carol", Set.of(RESOURCE_ACCESS_MANAGE))));
        assertThrows(PlatformException.class, () -> services.resources().grant(bob, grantCommand("edit", root().aclVersion(), "carol", Set.of(MODEL_EDIT))));
        var shared = services.resources().grant(bob, grantCommand("use", root().aclVersion(), "carol", Set.of(MODEL_USE))).value().grants().getFirst();
        assertTrue(allowed(carol, MODEL_USE));
        services.resources().revoke(bob, new ResourceAccessCommands.RevokeGrant(meta("revoke-own"), scope, resource, shared.id(), root().aclVersion(), shared.version()));
        assertFalse(allowed(carol, MODEL_USE));
    }

    @Test
    void expiryDomainAndArchivedStateAreCheckedAgain() {
        register();
        services.resources().grant(alice, new ResourceAccessCommands.GrantResource(meta("ttl"), scope, resource, 0, new GrantRecipient.Subject("bob"), Set.of(MODEL_USE), now.get().plusSeconds(10)));
        assertTrue(allowed(bob, MODEL_USE));
        now.set(now.get().plusSeconds(10));
        assertFalse(allowed(bob, MODEL_USE));
        give("read", "bob", Set.of(MODEL_READ, MODEL_USE));
        jdbc.update("UPDATE test_model SET state='DRAFT',version=1");
        assertFalse(allowed(bob, MODEL_USE));
        jdbc.update("UPDATE test_model SET state='ACTIVE'");
        jdbc.update("UPDATE arte_platform_workspace SET state=1");
        assertTrue(allowed(bob, MODEL_READ));
        assertFalse(allowed(bob, MODEL_USE));
    }

    @Test
    void policyDenialWinsOverSubjectGrant() {
        register();
        give("use", "bob", Set.of(MODEL_USE));
        jdbc.update("UPDATE arte_platform_workspace_member SET role=3 WHERE subject_id='bob'");
        assertEquals(AccessReasonEnum.POLICY_DENIED, services.authorization().check(bob, request(MODEL_USE)).reason());
    }

    @Test
    void missingOrConflictingProvidersFailClosed() {
        register();
        assertEquals(AccessReasonEnum.AUTHORITY_UNAVAILABLE, graph(stores.audit(), List.of(), List.of(condition)).authorization().check(alice, request(MODEL_READ)).reason());
        assertEquals(AccessReasonEnum.AUTHORITY_UNAVAILABLE, graph(stores.audit(), List.of(descriptor, descriptor), List.of(condition)).authorization().check(alice, request(MODEL_READ)).reason());
        assertEquals(AccessReasonEnum.AUTHORITY_UNAVAILABLE, graph(stores.audit(), List.of(descriptor), List.of()).authorization().check(alice, request(MODEL_READ)).reason());
    }

    @Test
    void staleAclVersionCannotOverwriteAndCrossSpaceAccessFails() {
        register();
        give("first", "bob", Set.of(MODEL_READ));
        assertThrows(PlatformException.class, () -> services.resources().grant(alice, grantCommand("stale", 0, "bob", Set.of(MODEL_EDIT))));
        var other = services.workspaces().create(alice, new WorkspaceCommands.CreateWorkspace(meta("other"), scope.tenantId(), "other", "")).value().scope();
        assertFalse(services.authorization().check(alice, new AccessRequest(other, resource, MODEL_USE, "test")).allowed());
        assertThrows(PlatformException.class, () -> services.resources().grant(alice, new ResourceAccessCommands.GrantResource(meta("cross"), scope, resource, root().aclVersion(), new GrantRecipient.Space(other), Set.of(MODEL_READ), null)));
    }

    @Test
    void finalGuardUsesCurrentGrantsInsteadOfOuterSnapshot() throws Exception {
        register();
        var grant = give("g", "bob", Set.of(MODEL_USE)).value().grants().getFirst();
        var outer = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(source));
        outer.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        outer.execute(status -> {
            assertTrue(grants.findGrants(resource, new PageQuery(1, 100)).records().stream().anyMatch(g -> g.id().equals(grant.id()) && g.state() == GrantStateEnum.ACTIVE));
            try (var executor = Executors.newSingleThreadExecutor()) {
                executor.submit(() -> revoke(grant, "remove")).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            assertThrows(PlatformException.class, () -> services.writeGuard().inCurrentTransaction(bob, List.of(request(MODEL_USE)), () -> {
                fail("revoked write ran");
                return true;
            }));
            return null;
        });
    }

    @Test
    void concurrentCasAllowsOneGrantAndLoserLeavesNoExtraSource() throws Exception {
        register();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var tasks = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 2; i++) {
                final int n = i;
                tasks.add(executor.submit(() -> {
                    start.await();
                    try {
                        services.resources().grant(alice, grantCommand("race-" + n, 0, "bob", Set.of(MODEL_USE)));
                        return true;
                    } catch (PlatformException e) {
                        assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, e.getCode());
                        return false;
                    }
                }));
            }
            start.countDown();
            int winners = 0;
            for (var task : tasks) if (task.get(10, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners);
            assertEquals(9, count("arte_platform_resource_grant"));
        }
    }

    @Test
    void auditFailureRollsBackAclDomainEpochReceiptAndEvents() {
        long events = count("arte_platform_outbox");
        long receipts = count("arte_platform_command");
        long epoch = stores.workspaces().find(scope).orElseThrow().authEpoch();
        var failing = graph(entry -> {
            throw new IllegalStateException("audit unavailable");
        }, List.of(descriptor), List.of(condition));
        assertThrows(IllegalStateException.class, () -> tx.required(() -> {
            jdbc.update("INSERT INTO test_model VALUES(?,?,?,'ACTIVE',0,'alice')", resource.resourceId(), scope.tenantId(), scope.workspaceId());
            return failing.resources().registerCreated(alice, descriptor.findCurrent(resource).orElseThrow(), meta("failure"));
        }));
        assertEquals(0, count("test_model"));
        assertEquals(0, count("arte_platform_resource_access"));
        assertEquals(0, count("arte_platform_resource_grant"));
        assertEquals(events, count("arte_platform_outbox"));
        assertEquals(receipts, count("arte_platform_command"));
        assertEquals(epoch, stores.workspaces().find(scope).orElseThrow().authEpoch());
    }

    @Test
    void corruptedIdentityOrAclOwnershipCannotAuthorize() {
        register();
        jdbc.update("UPDATE arte_platform_resource_access SET resource_id='different'");
        assertEquals(AccessReasonEnum.AUTHORITY_UNAVAILABLE, services.authorization().check(alice, request(MODEL_READ)).reason());
    }

    @Test
    void replayDoesNotRestoreRevokedAuthorityAndBatchUsesSameRules() {
        register();
        var command = grantCommand("g", 0, "bob", Set.of(MODEL_USE));
        services.resources().grant(alice, command);
        var checks = services.authorization().batchCheck(bob, List.of(request(MODEL_USE), request(MODEL_EDIT)));
        assertTrue(checks.get(0).allowed());
        assertFalse(checks.get(1).allowed());
        jdbc.update("UPDATE arte_platform_workspace_member SET state=1 WHERE subject_id='alice'");
        assertThrows(PlatformException.class, () -> services.resources().grant(alice, command));
        assertFalse(allowed(alice, MODEL_USE));
    }

    @Test
    void registrationReplayPreservesInitialGrantCountAndEpoch() {
        var created = register();
        long epoch = stores.workspaces().find(scope).orElseThrow().authEpoch();
        var replay = tx.required(() -> services.resources().registerCreated(alice, descriptor.findCurrent(resource).orElseThrow(), meta("register")));
        assertEquals(created, replay);
        assertEquals(8, count("arte_platform_resource_grant"));
        assertEquals(epoch, stores.workspaces().find(scope).orElseThrow().authEpoch());
    }

    @Test
    void ordinaryReadCanUseReadOnlySnapshotButWriteGateCannot() {
        register();
        assertTrue(tx.readOnly(() -> allowed(alice, MODEL_USE)));
        assertThrows(IllegalStateException.class, () -> tx.readOnly(() -> services.writeGuard().inCurrentTransaction(alice, List.of(request(MODEL_USE)), () -> true)));
    }

    @Test
    void finalGuardUsesCurrentDomainStateWhenOrdinaryDescriptorIsStale() {
        register();
        ResourceDescriptor saved = descriptor.find(resource).orElseThrow();
        var stale = new ResourceDescriptorProvider() {
            public boolean supports(ResourceType type) {
                return type.equals(MODEL);
            }

            public Optional<ResourceDescriptor> find(ResourceRef ref) {
                return Optional.of(saved);
            }

            public Optional<ResourceDescriptor> findCurrent(ResourceRef ref) {
                return descriptor.findCurrent(ref);
            }
        };
        var graph = graph(stores.audit(), List.of(stale), List.of(condition));
        jdbc.update("UPDATE test_model SET state='DRAFT',version=1");
        assertTrue(graph.authorization().check(alice, request(MODEL_USE)).allowed());
        tx.required(() -> {
            assertThrows(PlatformException.class, () -> graph.writeGuard().inCurrentTransaction(alice, List.of(request(MODEL_USE)), () -> {
                fail("stale domain allowed");
                return true;
            }));
            return null;
        });
    }

    @Test
    void reentrantGuardDoesNotCacheAllowAcrossDomainWrites() {
        register();
        tx.required(() -> {
            services.writeGuard().inCurrentTransaction(alice, List.of(request(MODEL_USE)), () -> {
                jdbc.update("UPDATE test_model SET state='DRAFT',version=1");
                return true;
            });
            assertThrows(PlatformException.class, () -> services.writeGuard().inCurrentTransaction(alice, List.of(request(MODEL_USE)), () -> true));
            return null;
        });
    }

    @Test
    void duplicateGrantSourceCannotBeInsertedUnderAnotherId() {
        register();
        tx.required(() -> services.writeGuard().inCurrentTransaction(alice, List.of(request(MODEL_READ)), () -> {
            var existing = grants.findCurrentGrants(resource, new PageQuery(1, 100)).records().getFirst();
            var copy = new ResourceGrant("copy", existing.resource(), existing.target(), existing.action(), existing.state(), existing.expiresAt(),
                    existing.source(), existing.sourceOperationId(), existing.issuedBy(), existing.createdAt(), 0);
            assertFalse(grants.insertGrantIfAbsent(copy));
            return null;
        }));
        assertEquals(8, count("arte_platform_resource_grant"));
    }

    @Test
    void roleSharingAndNewMembershipUseCurrentRoleWithoutImplyingManagement() {
        register();
        services.resources().changeVisibility(alice, new ResourceAccessCommands.ChangeVisibility(meta("role"), scope, resource, 0,
                ResourceVisibilityEnum.SPACE_SHARED, List.of(new VisibilityGrant(new GrantRecipient.SpaceRole(scope, WorkspaceRoleEnum.MEMBER), Set.of(MODEL_READ), null))));
        assertTrue(allowed(bob, MODEL_READ));
        assertFalse(allowed(carol, MODEL_READ));
        assertFalse(allowed(bob, RESOURCE_ACCESS_MANAGE));
        assertThrows(PlatformException.class, () -> services.resources().listGrants(bob, scope, resource, new PageQuery(1, 100)));
        jdbc.update("UPDATE arte_platform_workspace_member SET generation=1 WHERE subject_id='bob'");
        assertTrue(allowed(bob, MODEL_READ));
        jdbc.update("UPDATE arte_platform_workspace_member SET role=1 WHERE subject_id='bob'");
        assertFalse(allowed(bob, MODEL_READ));
    }

    @Test
    void rejectedVisibilityRequestRollsBackItsIntermediateWrites() {
        register();
        var before = root();
        long grantsBefore = count("arte_platform_resource_grant");
        assertThrows(PlatformException.class, () -> services.resources().changeVisibility(alice,
                new ResourceAccessCommands.ChangeVisibility(meta("invalid-share"), scope, resource, 0, ResourceVisibilityEnum.SPACE_SHARED,
                        List.of(new VisibilityGrant(new GrantRecipient.Space(scope), Set.of(MODEL_READ), null),
                                new VisibilityGrant(new GrantRecipient.Space(scope), Set.of(MODEL_PUBLISH), null)))));
        assertEquals(before, root());
        assertEquals(grantsBefore, count("arte_platform_resource_grant"));
        assertFalse(allowed(bob, MODEL_READ));
    }

    @Test
    void workspaceGovernorCanRevokeWithoutGainingPrivateReadOrGrantPower() {
        tx.required(() -> services.writeGuard().inCurrentTransaction(carol,
                List.of(com.arte.core.application.access.DefaultAuthorizationService.workspaceRequest(scope, MODEL_CREATE, "test-create")), () -> {
                    jdbc.update("INSERT INTO test_model VALUES(?,?,?,'ACTIVE',0,'carol')", resource.resourceId(), scope.tenantId(), scope.workspaceId());
                    return services.resources().registerCreated(carol, descriptor.findCurrent(resource).orElseThrow(), meta("carol-model"));
                }));
        assertFalse(allowed(alice, MODEL_READ));
        assertFalse(allowed(alice, RESOURCE_ACCESS_MANAGE));
        assertThrows(PlatformException.class, () -> give("self-escalation", "alice", Set.of(MODEL_READ)));
        var grant = services.resources().listGrants(carol, scope, resource, new PageQuery(1, 100)).records().stream()
                .filter(g -> g.action().equals(MODEL_USE)).findFirst().orElseThrow();
        revoke(grant, "governance-revoke");
        assertFalse(allowed(carol, MODEL_USE));
        assertFalse(allowed(alice, MODEL_READ));
        assertThrows(PlatformException.class, () -> services.resources().listGrants(alice, scope, resource, new PageQuery(1, 100)));
    }

    @Test
    void spaceGrantCannotBypassExplicitModeAndKeepsIndependentHistory() {
        register();
        services.resources().grant(alice, new ResourceAccessCommands.GrantResource(meta("space-grant"), scope, resource, 0,
                new GrantRecipient.Space(scope), Set.of(MODEL_USE), null));
        assertFalse(allowed(bob, MODEL_USE));
        services.resources().changeVisibility(alice, new ResourceAccessCommands.ChangeVisibility(meta("shared"), scope, resource, root().aclVersion(),
                ResourceVisibilityEnum.SPACE_SHARED, List.of(new VisibilityGrant(new GrantRecipient.Space(scope), Set.of(MODEL_READ), null))));
        assertTrue(allowed(bob, MODEL_USE));
        services.resources().changeVisibility(alice, new ResourceAccessCommands.ChangeVisibility(meta("explicit"), scope, resource, root().aclVersion(), ResourceVisibilityEnum.EXPLICIT, List.of()));
        assertFalse(allowed(bob, MODEL_USE));
        assertEquals(GrantStateEnum.ACTIVE, grants.findGrants(resource, new PageQuery(1, 100)).records().stream()
                .filter(g -> g.action().equals(MODEL_USE) && g.target() instanceof GrantTarget.Space).findFirst().orElseThrow().state());
    }

    @Test
    void tenantOwnedResourceUsesTenantGenerationAndCannotBeSelfRegistered() {
        // 模拟后续受信迁移已经登记的租户资源，不通过客户端创建或推算旧模型归属。
        tx.required(() -> {
            var gates = new WorkspaceGovernanceLocks(tx, stores.tenants(), stores.workspaces(), stores.tenantMembers(), stores.workspaceMembers(), stores.preferences());
            gates.tenant("alice", scope.tenantId());
            jdbc.update("INSERT INTO test_model VALUES(?,?,NULL,'ACTIVE',0,'alice')", resource.resourceId(), scope.tenantId());
            assertTrue(grants.insertAccess(new ResourceAccess(resource, new ResourceOwnership(ResourceOwnershipTypeEnum.TENANT, scope.tenantId(), null), ResourceVisibilityEnum.EXPLICIT, 0)));
            for (var action : Set.of(MODEL_USE, RESOURCE_ACCESS_MANAGE))
                assertTrue(grants.insertGrantIfAbsent(new ResourceGrant(UUID.randomUUID().toString(), resource,
                        new GrantTarget.Subject("alice", new CommandScope(scope.tenantId(), null), 0), action, GrantStateEnum.ACTIVE, null,
                        GrantSourceEnum.MANAGEMENT, "trusted-seed", "alice", now.get(), 0)));
            return null;
        });
        give("tenant-use", "bob", Set.of(MODEL_USE));
        assertTrue(allowed(bob, MODEL_USE));
        jdbc.update("UPDATE arte_platform_workspace_member SET generation=1 WHERE subject_id='bob'");
        assertTrue(allowed(bob, MODEL_USE));
        jdbc.update("UPDATE arte_platform_tenant_member SET generation=1 WHERE subject_id='bob'");
        assertFalse(allowed(bob, MODEL_USE));
        var failure = assertThrows(PlatformException.class, () -> tx.required(() -> services.resources().registerCreated(alice, descriptor.findCurrent(resource).orElseThrow(), meta("tenant-register"))));
        assertEquals(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED, failure.getCode());
    }

}
