package com.arte.app.platform.persistence;

import com.arte.app.platform.identity.*;
import com.arte.app.platform.article.R2dbcArticleTagBindings;
import com.arte.app.platform.tag.JdbcResourceTagFixtureConfiguration;
import com.arte.app.platform.tag.R2dbcResourceTagQueries;
import com.arte.app.platform.tag.R2dbcResourceTagCommands;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.web.advice.PlatformExceptionHandler;
import com.arte.app.web.controller.platform.ResourceTagController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.tag.ResourceTagService;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.tag.ResourceTags.*;
import com.arte.core.pojo.workspace.WorkspaceCommands;
import com.arte.core.serialize.SerializerFactory;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.spi.tag.ResourceTagAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.scheduler.Schedulers;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.MODEL;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class ResourceTagIntegrationTest {

    private static final PageQuery PAGE = new PageQuery(1, 20);

    private final ResourceAclIntegrationTest fixture = new ResourceAclIntegrationTest();
    private AnnotationConfigApplicationContext context;
    private java.sql.Connection schemaSession;
    private ResourceTagService tags;
    private ResourceTagAdapter modelAdapter;
    private boolean failAfterVersionUpdate;

    @BeforeEach
    void setup() throws Exception {
        fixture.setup();
        String sql = Files.readString(Path.of("scripts/arte-platform-tag-ddl-mysql.sql"));
        if (fixture.mysql == null) {
            sql = sql.replaceAll("(?i)CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+", "")
                    .replaceAll("(?i)ENGINE=InnoDB", "")
                    .replace("resource_id(192)", "resource_id");
        }
        schemaSession = fixture.source.getConnection();
        ScriptUtils.executeSqlScript(schemaSession, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));

        context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("tags", Map.of(
                "arte.platform.identity.enabled", "true",
                "arte.platform.persistence.enabled", "true", "arte.platform.workspace.enabled", "true")));
        context.registerBean("appDataSource", DataSource.class, () -> fixture.source);
        context.registerBean("platformTransactionRunner", JdbcTransactionRunner.class, () -> fixture.tx);
        context.registerBean("platformAuthorizationService", AuthorizationService.class, fixture.services::authorization);
        context.registerBean("platformWorkspaceClock", Clock.class, () -> fixture.clock);
        context.registerBean(WorkspaceWriteGuard.class, fixture.services::writeGuard);
        context.registerBean(IdentityProvider.class, () -> fixture.identity);
        context.getBeanFactory().registerSingleton("commandReceiptStore", fixture.stores.receipts());
        context.getBeanFactory().registerSingleton("publicOutboxStore", fixture.stores.outbox());
        context.getBeanFactory().registerSingleton("auditSink", fixture.stores.audit());
        context.registerBean(PlatformIdGenerator.class, () -> () -> UUID.randomUUID().toString());
        context.registerBean("modelTagAdapter", ResourceTagAdapter.class, () -> adapter(MODEL, MODEL_READ, MODEL_EDIT));
        context.registerBean("articleTagAdapter", ResourceTagAdapter.class, () -> adapter(ARTICLE, ARTICLE_READ, ARTICLE_EDIT));
        context.register(JdbcResourceTagFixtureConfiguration.class);
        context.refresh();
        tags = context.getBean(ResourceTagService.class);
        modelAdapter = context.getBean("modelTagAdapter", ResourceTagAdapter.class);
    }

    @AfterEach
    void cleanup() throws Exception {
        try {
            if (context != null) context.close();
            if (schemaSession != null) schemaSession.close();
        } finally {
            fixture.cleanup();
        }
    }

    @Test
    void managesHierarchyNamesVersionsAndRecovery() {
        var scope = fixture.scope;
        var owner = fixture.alice;
        assertEquals(0, tags.list(owner, scope, null, PAGE).total());
        Node root = create("文档", null, "root");
        Node other = create("工程", null, "other");
        Node child = create("Java_%", root.id(), "child");
        assertEquals(List.of(new BranchChange(root.id(), root.rank(), root.version(), true)), child.branchChanges());
        assertEquals(List.of(root.id()), tags.get(owner, scope, child.id()).path().stream().map(p -> p.id()).toList());
        assertEquals(1, tags.search(fixture.bob, scope, "_%", false, PAGE).total());
        assertEquals(0, tags.search(fixture.bob, scope, "%x", false, PAGE).total());

        Node renamed = tags.rename(fixture.carol, scope, child.id(), "Java", 0, fixture.meta("rename")).value();
        assertEquals(child.id(), renamed.id());
        assertEquals(1, renamed.version());
        fails(VERSION_CONFLICT, () -> tags.rename(owner, scope, child.id(), "旧提交", 0, fixture.meta("stale-name")));
        fails(TAG_NAME_CONFLICT, () -> create("ＪＡＶＡ", null, "duplicate"));
        fails(ACCESS_DENIED, () -> tags.rename(fixture.bob, scope, child.id(), "无权限", 1, fixture.meta("denied")));
        fails(TAG_HAS_ACTIVE_CHILDREN, () -> tags.archive(owner, scope, root.id(), 0, fixture.meta("archive-parent")));

        Node first = tags.move(owner, scope, new Move(other.id(), 0, null, Placement.BEFORE, root.id(), 0L),
                fixture.meta("first")).value();
        assertEquals(List.of(other.id(), root.id()), tags.list(owner, scope, null, PAGE).records().stream().map(Node::id).toList());
        long changedRoot = tags.get(owner, scope, root.id()).version();
        assertEquals(List.of(new BranchChange(root.id(), 1, changedRoot, true)), first.branchChanges());
        fails(VERSION_CONFLICT, () -> tags.move(owner, scope, new Move(first.id(), first.version(), null,
                Placement.AFTER, root.id(), 0L), fixture.meta("stale-anchor")));
        long eventsBeforeNoop = fixture.count("arte_platform_outbox");
        assertEquals(first.version(), tags.move(owner, scope, new Move(first.id(), first.version(), null,
                Placement.BEFORE, root.id(), changedRoot), fixture.meta("same-position")).value().version());
        assertEquals(eventsBeforeNoop, fixture.count("arte_platform_outbox"));

        Node moved = tags.move(owner, scope, new Move(child.id(), renamed.version(), other.id(),
                Placement.LAST, null, null), fixture.meta("move-child")).value();
        assertEquals(other.id(), moved.parentId());
        assertEquals(child.id(), tags.list(owner, scope, other.id(), PAGE).records().getFirst().id());
        Node archived = tags.archive(owner, scope, child.id(), moved.version(), fixture.meta("archive-child")).value();
        assertEquals(List.of(new BranchChange(other.id(), first.rank(), first.version(), false)), archived.branchChanges());
        tags.archive(owner, scope, other.id(), first.version(), fixture.meta("archive-new-parent"));
        assertEquals(State.ARCHIVED, tags.get(fixture.bob, scope, child.id()).state());
        assertEquals(0, tags.search(fixture.bob, scope, "java", false, PAGE).total());
        assertEquals(1, tags.search(fixture.bob, scope, "java", true, PAGE).total());
        fails(ACCESS_DENIED, () -> tags.listArchived(fixture.bob, scope, null, PAGE));
        assertEquals(2, tags.listArchived(fixture.carol, scope, null, PAGE).total());
        fails(TAG_NAME_CONFLICT, () -> create("java", null, "archived-name"));
        fails(VERSION_CONFLICT, () -> tags.restore(owner, scope, child.id(), other.id(), archived.version(), fixture.meta("inactive-parent")));
        Node restored = tags.restore(owner, scope, child.id(), null, archived.version(), fixture.meta("restore-child")).value();
        assertEquals(State.ACTIVE, restored.state());
        assertNull(restored.archivedAt());
        assertNull(restored.parentId());
        assertEquals(restored.id(), tags.list(owner, scope, null, PAGE).records().getLast().id());
        assertEquals(1, tags.listArchived(owner, scope, null, PAGE).total());
    }

    @Test
    void locksTreeAcrossConcurrentMovesAndRejectsForeignParents() throws Exception {
        var scope = fixture.scope;
        Node a = create("A", null, "a");
        Node b = create("B", null, "b");
        var other = fixture.services.workspaces().create(fixture.alice,
                new WorkspaceCommands.CreateWorkspace(fixture.meta("other"), scope.tenantId(), "其他", "")).value().scope();
        assertNotEquals(a.id(), tags.create(fixture.alice, other, null, "Ａ", fixture.meta("another-a")).value().id());
        fails(NOT_FOUND, () -> tags.create(fixture.alice, other, a.id(), "跨空间", fixture.meta("foreign-parent")));
        var outcomes = race(() -> moveUnder(fixture.alice, a, b, "a-under-b"),
                () -> moveUnder(fixture.carol, b, a, "b-under-a"));
        assertEquals(Set.of("APPLIED", TAG_INVALID_PARENT.name()), Set.copyOf(outcomes));
        assertEquals(1, tags.list(fixture.alice, scope, null, PAGE).total());
    }

    @Test
    void checksBindingsPermissionsVersionsReceiptsAndCleanupAcrossTypes() {
        var scope = fixture.scope;
        var owner = fixture.alice;
        Node label = create("专业", null, "tag");
        Target model = register(MODEL, "test-resource");
        Target article = register(ARTICLE, "same-kind-id");
        fixture.resource = model.resource();
        var grant = fixture.give("read-model", "bob", Set.of(MODEL_READ, MODEL_EDIT)).value();
        var modelTag = tags.setBindings(fixture.bob, model, List.of(label.id()), 0, fixture.meta("bind"));
        var articleTag = tags.setBindings(owner, article, List.of(label.id()), 0, fixture.meta("bind-article"));
        assertEquals(1, modelTag.resultVersion());
        assertEquals(1, articleTag.resultVersion());

        long audit = fixture.count("arte_platform_audit");
        long outbox = fixture.count("arte_platform_outbox");
        var replay = tags.setBindings(fixture.bob, model, List.of(label.id()), 0, fixture.meta("bind"));
        assertEquals(modelTag.operationId(), replay.operationId());
        assertEquals(CommandDeliveryEnum.REPLAYED, replay.delivery());
        assertEquals(audit, fixture.count("arte_platform_audit"));
        assertEquals(outbox, fixture.count("arte_platform_outbox"));
        fails(IDEMPOTENCY_CONFLICT, () -> tags.setBindings(fixture.bob, model, List.of(), 0, fixture.meta("bind")));
        fails(VERSION_CONFLICT, () -> tags.setBindings(owner, model, List.of(), 0, fixture.meta("stale-version")));
        assertEquals(1, tags.setBindings(owner, model, List.of(label.id()), 1, fixture.meta("no-change")).resultVersion());
        assertEquals(audit, fixture.count("arte_platform_audit"));
        assertEquals(outbox, fixture.count("arte_platform_outbox"));
        failsOneOf(Set.of(NOT_FOUND, ACCESS_DENIED), () -> tags.getBindings(fixture.carol, model));

        assertEquals(2, tags.listResources(owner, scope, label.id(), null, PAGE).total());
        assertEquals(1, tags.listResources(fixture.bob, scope, label.id(), null, PAGE).total());
        assertEquals(List.of(model.resource()), tags.listResources(fixture.bob, scope, label.id(), MODEL, PAGE).records());
        assertEquals(0, tags.listResources(fixture.carol, scope, label.id(), null, PAGE).total());
        assertEquals(1, tags.listResources(owner, scope, label.id(), null, new PageQuery(2, 1)).records().size());
        var other = fixture.services.workspaces().create(owner, new WorkspaceCommands.CreateWorkspace(
                fixture.meta("binding-other"), scope.tenantId(), "其他", "")).value().scope();
        failsOneOf(Set.of(NOT_FOUND, ACCESS_DENIED), () -> tags.getBindings(owner, new Target(other, model.resource())));
        var unknown = new Target(scope, new ResourceRef(scope.tenantId(), new ResourceType("unsupported"), "sample"));
        fails(INVALID_ARGUMENT, () -> tags.setBindings(owner, unknown, List.of(), 0, fixture.meta("unknown")));
        assertThrows(IllegalArgumentException.class, () -> new Target(new Scope("other-tenant", scope.workspaceId()), model.resource()));

        fixture.revoke(grant.grants().stream().filter(value -> value.action().equals(MODEL_READ)).findFirst().orElseThrow(), "revoke-read");
        failsOneOf(Set.of(NOT_FOUND, ACCESS_DENIED), () -> tags.setBindings(fixture.bob, model,
                List.of(label.id()), 0, fixture.meta("bind")));
        assertEquals(0, tags.listResources(fixture.bob, scope, label.id(), null, PAGE).total());

        Node renamed = tags.rename(owner, scope, label.id(), "新名称", 0, fixture.meta("rename")).value();
        assertEquals(1, tags.getBindings(owner, model).resourceVersion());
        assertEquals("新名称", tags.getBindings(owner, model).tags().getFirst().name());
        Node archived = tags.archive(owner, scope, renamed.id(), renamed.version(), fixture.meta("archive")).value();
        assertEquals(State.ARCHIVED, tags.getBindings(owner, article).tags().getFirst().state());
        tags.setBindings(owner, article, List.of(), 1, fixture.meta("unbind"));
        fails(TAG_ARCHIVED, () -> tags.setBindings(owner, article, List.of(label.id()), 2, fixture.meta("archived-bind")));
        tags.restore(owner, scope, archived.id(), null, archived.version(), fixture.meta("restore"));
        assertTrue(tags.getBindings(owner, article).tags().isEmpty());

        assertThrows(IllegalStateException.class, () -> fixture.tx.required(() -> {
            tags.purgeBindingsInCurrentTransaction(modelAdapter, model);
            return null;
        }));
        assertEquals(1, tags.listResources(owner, scope, label.id(), null, PAGE).total());
        fixture.tx.required(() -> fixture.services.writeGuard().inCurrentTransaction(owner,
                List.of(new com.arte.core.pojo.access.AccessRequest(scope, model.resource(), MODEL_EDIT, "tag-cleanup-test")), () -> {
                    tags.purgeBindingsInCurrentTransaction(modelAdapter, model);
                    return true;
                }));
        assertEquals(0, tags.listResources(owner, scope, label.id(), null, PAGE).total());
    }

    @Test
    void serializesArchiveAndBindingAndConflictingSetCommands() throws Exception {
        var scope = fixture.scope;
        var owner = fixture.alice;
        Node label = create("归档竞争", null, "label");
        Target target = register(ARTICLE, "race-resource");
        var outcomes = race(() -> outcome(() -> tags.archive(owner, scope, label.id(), 0, fixture.meta("archive"))),
                () -> outcome(() -> tags.setBindings(owner, target, List.of(label.id()), 0, fixture.meta("bind-archive"))));
        assertEquals("APPLIED", outcomes.getFirst());
        var bindings = tags.getBindings(owner, target);
        if (outcomes.getLast().equals("APPLIED")) {
            assertEquals(State.ARCHIVED, bindings.tags().getFirst().state());
        } else {
            assertEquals(TAG_ARCHIVED.name(), outcomes.getLast());
            assertTrue(bindings.tags().isEmpty());
        }

        Node a = create("竞争 A", null, "a");
        Node b = create("竞争 B", null, "b");
        var competing = race(() -> outcome(() -> tags.setBindings(owner, target, List.of(a.id()), bindings.resourceVersion(), fixture.meta("bind-a"))),
                () -> outcome(() -> tags.setBindings(owner, target, List.of(b.id()), bindings.resourceVersion(), fixture.meta("bind-b"))));
        assertEquals(Set.of("APPLIED", VERSION_CONFLICT.name()), Set.copyOf(competing));
        assertEquals(1, tags.getBindings(owner, target).tags().size());
        assertEquals(bindings.resourceVersion() + 1, tags.getBindings(owner, target).resourceVersion());
    }

    @Test
    void rollsBackBindingAndResourceVersionWhenDomainUpdateFails() {
        Node label = create("事务回滚", null, "rollback-label");
        Target target = register(ARTICLE, "rollback-resource");
        long audit = fixture.count("arte_platform_audit");
        long outbox = fixture.count("arte_platform_outbox");
        long receipts = fixture.count("arte_platform_command");
        var meta = fixture.meta("rollback-binding");

        failAfterVersionUpdate = true;
        assertThrows(IllegalStateException.class,
                () -> tags.setBindings(fixture.alice, target, List.of(label.id()), 0, meta));
        var before = tags.getBindings(fixture.alice, target);
        assertEquals(0, before.resourceVersion());
        assertTrue(before.tags().isEmpty());
        assertEquals(audit, fixture.count("arte_platform_audit"));
        assertEquals(outbox, fixture.count("arte_platform_outbox"));
        assertEquals(receipts, fixture.count("arte_platform_command"));

        failAfterVersionUpdate = false;
        assertEquals(1, tags.setBindings(fixture.alice, target, List.of(label.id()), 0, meta).resultVersion());
    }

    @Test
    void acceptsHttpJsonUsingProductionConverterAndRejectsMissingInputs() throws Exception {
        fixture.jdbc.update("""
                UPDATE arte_platform_principal_identity p
                SET external_created_at=(SELECT u.create_time FROM arte_rbac_user u
                WHERE CAST(u.id AS CHAR) = p.external_user_id)
                """);
        var accounts = new RbacAccountReader(fixture.source, new RbacAccountMapperConfiguration().identityUserMapper(fixture.source));
        var identities = new RbacIdentityProvider(accounts, new JdbcPrincipalIdentityStore(fixture.source, accounts),
                new TransactionTemplate(new DataSourceTransactionManager(fixture.source)),
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, fixture.clock);
        try (var scheduler = new TestScheduler(); var webContext = new AnnotationConfigApplicationContext()) {
            var executor = new PlatformAuthenticatedExecutor(identities, new PlatformPersistenceExecutor(scheduler.delegate, fixture.tx));
            webContext.setParent(context);
            webContext.registerBean(PlatformAuthenticatedExecutor.class, () -> executor);
            webContext.registerBean(R2dbcResourceTagQueries.class, () -> queryFixture(executor, tags));
            webContext.registerBean(R2dbcResourceTagCommands.class, () -> commandFixture(executor, tags));
            webContext.registerBean(R2dbcArticleTagBindings.class, () -> bindingFixture(executor, tags));
            webContext.register(ResourceTagController.class);
            webContext.refresh();
            var mapper = SerializerFactory.buildJsonMapperWithoutTypeProperty();
            MockMvc mvc = MockMvcBuilders.standaloneSetup(webContext.getBean(ResourceTagController.class))
                    .setControllerAdvice(new PlatformExceptionHandler())
                    .setMessageConverters(new JacksonJsonHttpMessageConverter(mapper)).build();
            String rootBody = mapper.writeValueAsString(Map.of("scope", fixture.scope, "name", "HTTP 标签"));
            var created = http(mvc, "tree/create", rootBody, "http-create", "alice", 200);
            String id = mapper.readTree(created.getResponse().getContentAsString()).path("data").path("value").path("id").asString();
            assertFalse(id.isBlank());
            String tree = mapper.writeValueAsString(Map.of("scope", fixture.scope));
            http(mvc, "tree/list", tree, null, "bob", 200);
            http(mvc, "tree/list", tree, null, null, 401);
            http(mvc, "tree/create", rootBody, "denied", "bob", 403);
            http(mvc, "tree/create", rootBody, null, "alice", 400);
            String missingVersion = mapper.writeValueAsString(Map.of("scope", fixture.scope, "tagId", id, "name", "改名"));
            http(mvc, "tree/rename", missingVersion, "missing-version", "alice", 400);
            String rename = mapper.writeValueAsString(Map.of("scope", fixture.scope, "tagId", id, "name", "改名", "expectedVersion", 0));
            http(mvc, "tree/rename", rename, "rename", "alice", 200);
            var replay = http(mvc, "tree/create", rootBody, "http-create", "alice", 200);
            assertEquals(id, mapper.readTree(replay.getResponse().getContentAsString()).path("data").path("value").path("id").asString());

            Target target = register(ARTICLE, "http-resource");
            String bind = mapper.writeValueAsString(Map.of("scope", fixture.scope, "resource", target.resource(),
                    "expectedResourceVersion", 0, "tagIds", List.of(id)));
            http(mvc, "bindings/set", bind, "http-bind", "alice", 200);
            http(mvc, "bindings/set", bind, "http-bind", "alice", 200);
            http(mvc, "bindings/get", mapper.writeValueAsString(target), null, "alice", 200);
            var archiveBody = Map.of("scope", fixture.scope, "tagId", id, "expectedVersion", 1);
            http(mvc, "tree/archive", mapper.writeValueAsString(archiveBody), "http-archive", "alice", 200);
            var restoreBody = new java.util.HashMap<String, Object>(Map.of("scope", fixture.scope, "tagId", id, "expectedVersion", 2));
            http(mvc, "tree/restore", mapper.writeValueAsString(restoreBody), "http-missing-parent", "alice", 400);
            restoreBody.put("targetParentId", null);
            http(mvc, "tree/restore", mapper.writeValueAsString(restoreBody), "http-restore", "alice", 200);
        }
    }

    static R2dbcResourceTagQueries queryFixture(PlatformAuthenticatedExecutor executor, ResourceTagService tags) {
        var queries = mock(R2dbcResourceTagQueries.class);
        when(queries.list(any(), any(), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.list(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3))));
        when(queries.search(any(), any(), any(), anyBoolean(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.search(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4))));
        when(queries.get(any(), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.get(actor, call.getArgument(1), call.getArgument(2))));
        when(queries.listArchived(any(), any(), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.listArchived(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3))));
        return queries;
    }

    static R2dbcResourceTagCommands commandFixture(PlatformAuthenticatedExecutor executor, ResourceTagService tags) {
        var commands = mock(R2dbcResourceTagCommands.class);
        when(commands.create(any(), any(), any(), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.create(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4))));
        when(commands.rename(any(), any(), any(), any(), anyLong(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.rename(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4), call.getArgument(5))));
        when(commands.move(any(), any(), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.move(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3))));
        when(commands.archive(any(), any(), any(), anyLong(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.archive(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4))));
        when(commands.restore(any(), any(), any(), any(), anyLong(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.restore(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4), call.getArgument(5))));
        return commands;
    }

    static R2dbcArticleTagBindings bindingFixture(PlatformAuthenticatedExecutor executor, ResourceTagService tags) {
        var bindings = mock(R2dbcArticleTagBindings.class);
        when(bindings.get(any(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor -> tags.getBindings(actor, call.getArgument(1))));
        when(bindings.set(any(), any(), any(), anyLong(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.setBindings(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4))));
        when(bindings.resources(any(), any(), any(), any(), any())).thenAnswer(call -> executor.call(call.getArgument(0), actor ->
                tags.listResources(actor, call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4))));
        return bindings;
    }

    private MvcResult http(MockMvc mvc, String action, String body, String key, String user, int status) throws Exception {
        var request = post("/arte/tags/" + action).contextPath("/arte").contentType(MediaType.APPLICATION_JSON).content(body);
        if (key != null) request.header("Idempotency-Key", key);
        if (user != null) {
            long id = user.equals("alice") ? 1 : 2;
            LocalDateTime created = fixture.jdbc.queryForObject("SELECT create_time FROM arte_rbac_user WHERE id=?",
                    (row, index) -> row.getObject(1, LocalDateTime.class), id);
            var online = new UserOnlineInfo().setId(id).setUserName(user).setAccountCreatedAt(created);
            request.principal(UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(online), null, List.of()));
        }
        var result = mvc.perform(request).andReturn();
        if (result.getRequest().isAsyncStarted()) result = mvc.perform(asyncDispatch(result)).andReturn();
        assertEquals(status, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        return result;
    }

    private Node create(String name, String parent, String key) {
        return tags.create(fixture.alice, fixture.scope, parent, name, fixture.meta(key)).value();
    }

    private String moveUnder(TrustedActor actor, Node node, Node parent, String key) {
        return outcome(() -> tags.move(actor, fixture.scope, new Move(node.id(), node.version(), parent.id(),
                Placement.LAST, null, null), fixture.meta(key)));
    }

    private Target register(ResourceType type, String id) {
        var ref = new ResourceRef(fixture.scope.tenantId(), type, id);
        return fixture.tx.required(() -> {
            fixture.jdbc.update("INSERT INTO test_model VALUES(?,?,?,'ACTIVE',0,'alice')",
                    id, fixture.scope.tenantId(), fixture.scope.workspaceId());
            fixture.services.resources().registerCreated(fixture.alice, fixture.descriptor.findCurrent(ref).orElseThrow(),
                    fixture.meta("register-" + id));
            return new Target(fixture.scope, ref);
        });
    }

    private ResourceTagAdapter adapter(ResourceType type, Action read, Action edit) {
        return new ResourceTagAdapter() {
            public ResourceType resourceType() {
                return type;
            }

            public Action readAction() {
                return read;
            }

            public Action editAction() {
                return edit;
            }

            public Optional<ResourceDescriptor> describe(ResourceRef ref, boolean current) {
                return fixture.readDescriptor(ref, current);
            }

            public long bindingsChanged(TrustedActor actor, Target target, long expected, String operationId) {
                fixture.tx.requireWritable();
                assertEquals(1, fixture.jdbc.update("UPDATE test_model SET version=version+1 WHERE tenant_id=? AND workspace_id=? AND id=? AND version=?",
                        target.scope().tenantId(), target.scope().workspaceId(), target.resource().resourceId(), expected));
                if (failAfterVersionUpdate) throw new IllegalStateException("Domain update failed");
                return expected + 1;
            }
        };
    }

    private static void fails(PlatformErrorCodeEnum code, Runnable work) {
        assertEquals(code, assertThrows(PlatformException.class, work::run).getCode());
    }

    private static void failsOneOf(Set<PlatformErrorCodeEnum> codes, Runnable work) {
        var failure = assertThrows(PlatformException.class, work::run);
        assertTrue(codes.contains(failure.getCode()), () -> failure.getCode().name());
    }

    private static String outcome(Runnable work) {
        try {
            work.run();
            return "APPLIED";
        } catch (PlatformException failure) {
            return failure.getCode().name();
        }
    }

    private static List<String> race(Callable<String> first, Callable<String> second) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                start.await();
                return first.call();
            });
            var b = pool.submit(() -> {
                start.await();
                return second.call();
            });
            start.countDown();
            return List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        }
    }

    private static final class TestScheduler implements AutoCloseable {
        private final reactor.core.scheduler.Scheduler delegate = Schedulers.newBoundedElastic(2, 16, "tags-http");

        public void close() {
            delegate.dispose();
        }
    }
}
