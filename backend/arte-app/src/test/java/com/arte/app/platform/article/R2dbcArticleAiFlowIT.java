package com.arte.app.platform.article;

import com.arte.ai.api.context.ContextService;
import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.api.entry.*;
import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.api.execution.ExecutionEventService;
import com.arte.ai.application.entry.ChatCommandService;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.config.AiProperties;
import com.arte.ai.context.ControlPreparation;
import com.arte.ai.context.ExecutionContextFactory;
import com.arte.ai.context.ReadOperationSnapshot;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.conversation.ConversationPage;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.entry.EntryRequests;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.ModelResult;
import com.arte.ai.spi.adapter.ResourceContextAdapter;
import com.arte.ai.spi.auth.ExecutionPreparationAuthorizationResolver;
import com.arte.ai.spi.auth.ExecutionReadAuthorizationResolver;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcPublicTransactionRunner;
import com.arte.article.application.*;
import com.arte.article.contract.*;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAiStore;
import com.arte.article.infrastructure.ArticleCanvasAiStore;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.core.application.workspace.DefaultWorkspacePolicies;
import com.arte.core.constant.platform.PlatformResourceTypes;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.GrantTarget;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.pojo.value.StructuredValue;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.utils.ContentDigests;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockMakers;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.arte.core.constant.platform.PlatformActions.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class R2dbcArticleAiFlowIT {
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final ContextBudget BUDGET = new ContextBudget(4096, 3500, 256, 0);
    private static final String JSON = """
            {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"paragraph-a"},
            "content":[{"type":"text","text":"开始🙂结束"}]}]}
            """;

    private final Clock clock = Clock.systemUTC();
    private final PlatformJson json = new PlatformJson();
    private final PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
    private final AtomicBoolean receiptFailure = new AtomicBoolean();
    private final String subject = ids.nextId();
    private final String other = ids.nextId();
    private final Scope scope = new Scope(ids.nextId(), ids.nextId());
    private final Scope otherScope = new Scope(scope.tenantId(), ids.nextId());
    private final TrustedActor actor = actor(subject);
    private final Authentication auth = UsernamePasswordAuthenticationToken.authenticated(subject, "", List.of());
    private DatabaseClient db;
    private ConnectionPool pool;
    private R2dbcPublicTransactionRunner transactions;
    private R2dbcRbacIdentityService identity;
    private R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox = event -> Mono.empty();
    private final StaticListableBeanFactory beans = new StaticListableBeanFactory();
    private Target article;
    private String draftId;
    private ArticleDocumentCodec codec;
    private ArticleDocumentCodec.Document document;
    private DocumentInput inputDocument;
    private R2dbcArticleRevisionCommands revisions;
    private R2dbcArticleWritingQueries writing;
    private R2dbcArticleAiOperations operations;
    private R2dbcArticleWritingSettingsCommands settings;
    private R2dbcArticleSourceAuthorization sources;
    private ArticleAiContextAdapter adapter;
    private R2dbcArticleCanvasAiHistory history;
    private final List<String> directoryIds = new ArrayList<>();
    private final Set<String> preparations = new HashSet<>();
    private final Set<String> proposals = new HashSet<>();

    private static <T> T interfaceMock(Class<T> type) {
        return mock(type, withSettings().mockMaker(MockMakers.PROXY));
    }

    @BeforeEach
    void setup() {
        pool = isolatedPool();
        db = DatabaseClient.create(pool);
        transactions = new R2dbcPublicTransactionRunner(new R2dbcTransactionManager(pool), 10);

        identity = mock(R2dbcRbacIdentityService.class);
        when(identity.requireCurrentActor(any())).thenAnswer(call -> Mono.just(current(call.<Authentication>getArgument(0).getName())));
        when(identity.findExecutionActorInSnapshot(any())).thenAnswer(call -> Mono.just(current(call.getArgument(0))));
        when(identity.requireCurrentExecutionActor(any())).thenAnswer(call -> Mono.just(current(call.getArgument(0))));
        when(identity.requireExecutionPrincipalInSnapshot(any())).thenAnswer(call -> Mono.just(actor(call.<ExecutionPrincipal>getArgument(0).subjectId()).principal()));
        when(identity.requireCurrentExecutionPrincipal(any())).thenAnswer(call -> Mono.just(actor(call.<ExecutionPrincipal>getArgument(0).subjectId()).principal()));
        when(identity.displayName(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));

        configureFixture();
    }

    private static ConnectionPool isolatedPool() {
        String url = System.getenv("ARTE_R2_TEST_R2DBC_URL");
        assumeTrue(url != null, "Set ARTE_R2_TEST_R2DBC_URL to the isolated MySQL instance");
        var options = ConnectionFactoryOptions.parse(url);
        assertTrue(Set.of("127.0.0.1", "localhost").contains(options.getRequiredValue(ConnectionFactoryOptions.HOST).toString()));
        assertTrue(Set.of("arte", "arte_verify", "arte_ai_rag_verify").contains(options.getRequiredValue(ConnectionFactoryOptions.DATABASE).toString()));
        var factory = ConnectionFactories.get(options.mutate()
                .option(ConnectionFactoryOptions.USER, System.getenv("ARTE_R2_TEST_MYSQL_USER"))
                .option(ConnectionFactoryOptions.PASSWORD, System.getenv("ARTE_R2_TEST_MYSQL_PASSWORD")).build());
        return new ConnectionPool(ConnectionPoolConfiguration.builder(factory).initialSize(0).maxSize(4).build());
    }

    private void configureFixture() {
        receipts = spy(new R2dbcCommandReceiptStore(db, transactions, json));
        doAnswer(call -> {
            StoredCommandReceipt receipt = call.getArgument(0);
            if (receiptFailure.get() && ArticleAiAdoptionService.COMMAND.equals(receipt.identity().commandType())) {
                return Mono.just(false);
            }
            return call.callRealMethod();
        }).when(receipts).insertIfAbsent(any());
        codec = new ArticleDocumentCodec(ArticleContentLimits.defaults(), true);
        inputDocument = new DocumentInput(ArticleContracts.CANVAS_SCHEMA_VERSION, JSON);
        document = codec.validate(inputDocument);
        revisions = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, ids, outbox, codec, clock,
                true, true, false, false, true, false, false, beans.getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        writing = new R2dbcArticleWritingQueries(db, transactions, identity, receipts, revisions, json, true);
        sources = new R2dbcArticleSourceAuthorization(db, transactions, identity, json, clock, true,
                beans.getBeanProvider(ArticleCanvasAiService.ReactiveHistory.class));
        adapter = new ArticleAiContextAdapter(sources);
        settings = new R2dbcArticleWritingSettingsCommands(db, transactions, identity, receipts, json, ids, clock, false, outbox, codec, revisions);
        beans.addBean("writingSettings", settings);
        operations = new R2dbcArticleAiOperations(db, transactions, identity, json, sources, revisions, receipts, ids, clock, true,
                beans.getBeanProvider(R2dbcArticleWritingSettingsCommands.class));
        history = newCanvasHistory();
        beans.addBean("history", history);
        Flux.just(subject, other).concatMap(member -> db.sql("""
                INSERT INTO arte_platform_principal_identity (subject_id, provider, external_user_id, external_created_at, created_at)
                VALUES (:subject, 'article-ai-fixture', :subject, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """).bind("subject", member).then()).then().block(WAIT);
        seedTenant();
        seedWorkspace(scope);
        seedWorkspace(otherScope);
        article = create(scope);
        draftId = revisions.createDraft(auth, new CommandMeta("create-draft", "trace"), article, "editor-a", 1, 1, inputDocument)
                .block(WAIT).value().draftId();
    }

    private R2dbcArticleCanvasAiHistory newCanvasHistory() {
        var storage = new R2dbcArticleCanvasAiHistory(db, transactions, identity, json, sources, revisions, receipts, ids, outbox, clock, true, true);
        new ArticlePersistenceConfiguration().articleCanvasAiSchemaCheck(pool, storage, true).afterPropertiesSet();
        return storage;
    }

    @AfterEach
    void cleanup() {
        if (pool == null) return;
        try {
            deleteFixtures();
        } finally {
            pool.disposeLater().block(WAIT);
        }
    }

    private void deleteFixtures() {
        if (!directoryIds.isEmpty()) {
            var keys = directoryIds.stream().map(ContentDigests::key).toList();
            db.sql("DELETE FROM arte_ai_chat_command WHERE conversation_key IN (:keys)").bind("keys", keys).then().block(WAIT);
            db.sql("DELETE FROM arte_ai_conversation_metadata WHERE id_key IN (:keys)").bind("keys", keys).then().block(WAIT);
            db.sql("DELETE FROM arte_ai_conversation WHERE id_key IN (:keys)").bind("keys", keys).then().block(WAIT);
        }
        if (!preparations.isEmpty()) {
            db.sql("DELETE FROM arte_article_ai_preparation WHERE id IN (:keys)").bind("keys", preparations).then().block(WAIT);
        }
        if (!proposals.isEmpty()) {
            db.sql("DELETE FROM arte_article_chat_proposal WHERE id IN (:keys)").bind("keys", proposals).then().block(WAIT);
        }
        String tenant = scope.tenantId();
        db.sql("""
                        DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                            (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                        """).bind("tenant", tenant).then()
                .thenMany(Flux.fromIterable(List.of("arte_article_canvas_ai_adoption", "arte_article_canvas_ai_candidate",
                                "arte_article_canvas_ai_turn", "arte_article_canvas_ai_thread", "arte_article_canvas_ai_material",
                                "arte_article_canvas_draft", "arte_article_ai_operation",
                                "arte_article_ai_conversation", "arte_article_writing_profile", "arte_article_collection_item", "arte_article_collection",
                                "arte_article_draft", "arte_article_location", "arte_article_notice", "arte_article_semantic_work",
                                "arte_article_revision", "arte_article_document", "arte_platform_resource_access", "arte_platform_command",
                                "arte_platform_audit", "arte_platform_workspace_member", "arte_platform_workspace_policy", "arte_platform_workspace",
                                "arte_platform_tenant_member", "arte_platform_tenant_policy", "arte_platform_tenant"))
                        .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE " + (table.equals("arte_platform_tenant") ? "id" : "tenant_id")
                                + " = :tenant").bind("tenant", tenant).then()))
                .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id IN (:subjects)")
                        .bind("subjects", List.of(subject, other)).then()).block(WAIT);
    }

    @Test
    void formalBaseChecksStoredDigestAndFallsBackForLegacyRevisions() {
        var base = new ArticleAi.Base(1, 1, null, null);
        var ref = reference(article.articleId(), null, null, document.digest());
        transactions.required(() -> sources.requireCurrentBase(scope, ref, base, subject)).block(WAIT);
        var wrong = reference(article.articleId(), null, null, "0".repeat(64));
        assertEquals(ArticleErrorCode.STALE_ANCHOR, assertThrows(ArticleFailure.class,
                () -> transactions.required(() -> sources.requireCurrentBase(scope, wrong, base, subject)).block(WAIT)).code());

        updateRevisionDigest(ArticleDocumentCodec.DIGEST_VERSION, wrong.contentDigest());
        assertEquals(ArticleErrorCode.STALE_ANCHOR, assertThrows(ArticleFailure.class,
                () -> transactions.required(() -> sources.requireCurrentBase(scope, ref, base, subject)).block(WAIT)).code());
        updateRevisionDigest("legacy-fixture", wrong.contentDigest());
        transactions.required(() -> sources.requireCurrentBase(scope, ref, base, subject)).block(WAIT);
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class,
                () -> transactions.required(() -> sources.requireCurrentBase(scope, ref, new ArticleAi.Base(2, 1, null, null), subject))
                        .block(WAIT)).code());
    }

    private void updateRevisionDigest(String version, String digest) {
        workspaceSql(scope, """
                UPDATE arte_article_revision SET digest_version = :digestVersion, content_digest = :digest
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = 1
                """).bind("article", article.articleId()).bind("digestVersion", version).bind("digest", digest).then().block(WAIT);
    }

    @Test
    void twoAuthorsAdoptingTheSameFormalBaseCommitOnlyOneRevision() {
        grantOtherArticleActions(ARTICLE_READ, ARTICLE_EDIT);
        var otherAuth = UsernamePasswordAuthenticationToken.authenticated(other, "", List.of());
        var fixed = reference(article.articleId(), null, null, document.digest());
        var first = transactions.required(() -> revisions.saveAdoptedBody(auth, new CommandMeta("first", "trace"),
                article, 1, 1, fixed, canonical -> new DocumentInput(ArticleContracts.CANVAS_SCHEMA_VERSION,
                        canonical.replace("结束", "第一份译文"))));
        var second = transactions.required(() -> revisions.saveAdoptedBody(otherAuth, new CommandMeta("second", "trace"),
                article, 1, 1, fixed, canonical -> new DocumentInput(ArticleContracts.CANVAS_SCHEMA_VERSION,
                        canonical.replace("结束", "第二份译文"))));
        var outcomes = Mono.zip(first.materialize(), second.materialize()).block(WAIT);
        assertNotNull(outcomes);
        assertNotEquals(outcomes.getT1().isOnNext(), outcomes.getT2().isOnNext());
        var failure = outcomes.getT1().isOnError() ? outcomes.getT1().getThrowable() : outcomes.getT2().getThrowable();
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertInstanceOf(ArticleFailure.class, failure).code());
        var saved = plainText(revision(2));
        assertNotEquals(saved.contains("第一份译文"), saved.contains("第二份译文"));
        var count = workspaceSql(scope, """
                SELECT COUNT(*) FROM arte_article_revision WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                """).bind("article", article.articleId()).mapValue(Long.class).one().block(WAIT);
        assertEquals(2L, count);
    }

    @Test
    void resolvesFixedVersionAndOwnedDraftWithUtf16RangeAndCurrentAcl() {
        assertThrows(IllegalStateException.class, () -> transactions.readOnly(() -> writing.get(auth, article)).block(WAIT));
        var alice = context(subject, scope);
        var formal = reference(article.articleId(), null, null, document.digest());
        assertEquals(document.json(), adapter.resolve(formal, BUDGET, alice).block(WAIT).text());
        var target = reference(article.articleId(), null, ArticleAiContextAdapter.range("paragraph-a", 2, 4), document.digest());
        assertEquals("🙂", adapter.resolve(target, BUDGET, alice).block(WAIT).text());
        var brokenRange = reference(article.articleId(), null, ArticleAiContextAdapter.range("paragraph-a", 3, 4), document.digest());
        assertThrows(AccessDeniedException.class, () -> adapter.resolve(brokenRange, BUDGET, alice).block(WAIT));
        var draft = new ResourceVersionRef("article", article.articleId(), "1", draftId, null, document.digest(), 0L);
        assertEquals(document.json(), adapter.resolve(draft, BUDGET, alice).block(WAIT).text());
        grantOtherArticleActions(ARTICLE_READ, ARTICLE_EGRESS);
        var reader = context(other, scope);
        assertEquals(document.json(), adapter.resolve(formal, BUDGET, reader).block(WAIT).text());
        assertThrows(AccessDeniedException.class, () -> adapter.resolve(draft, BUDGET, reader).block(WAIT));
        var differentDigest = reference(article.articleId(), draftId, null, "0".repeat(64));
        assertThrows(AccessDeniedException.class, () -> adapter.resolve(differentDigest, BUDGET, alice).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> adapter.resolve(formal, BUDGET, context(subject, otherScope)).block(WAIT));

        allowEgress(false);
        adapter.authorize(List.of(formal), ResourceContextAdapter.Purpose.REPLAY, alice).block(WAIT);
        assertThrows(AccessDeniedException.class, () -> adapter.authorize(List.of(formal),
                ResourceContextAdapter.Purpose.EXTERNAL_SEND, alice).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> transactions.required(() -> adapter.requireInReactiveTransaction(List.of(formal),
                ResourceContextAdapter.Purpose.ADMISSION, alice)).block(WAIT));
        revokeAccess("article", article.articleId());
        assertThrows(AccessDeniedException.class, () -> adapter.authorize(List.of(formal), ResourceContextAdapter.Purpose.REPLAY, alice).block(WAIT));
    }

    @ParameterizedTest
    @CsvSource({"false,false,false", "false,true,false", "true,false,false", "true,true,false",
            "false,false,true", "false,true,true", "true,false,true", "true,true,true"})
    void canvasPreparationAndAdoptionReuseRealTransactionBoundaries(boolean privateBranch, boolean withReference, boolean background) throws Exception {
        var branch = new ArticleCanvas.Branch(privateBranch ? "DRAFT" : "FORMAL", privateBranch ? 0 : 1, privateBranch ? draftId : null);
        var target = new ArticleCanvasAi.TargetRef(scope, article.articleId(), branch);
        var position = writing.canvasDetail(auth, new ArticleCanvas.Location(scope, article.articleId(), branch, "paragraph-a", null))
                .block(WAIT).targetNode();
        String original = "{\"nodeData\":{\"id\":\"root\",\"topic\":\"原图\",\"children\":[]}}";
        String instance = "canvas-editor";
        var draft = revisions.saveCanvasDraft(auth, new CommandMeta("canvas-draft", "trace"),
                new ArticleCanvas.SaveDraft(scope, article.articleId(), branch, position, instance, null, 0,
                        new ArticleCanvas.Source("mindmap", "原画布标题", original, ContentDigests.sha256(original), 1))).block(WAIT).value();
        var draftRef = new ArticleCanvasAi.DraftRef(draft.canvasDraftId(), draft.canvasDraftVersion(), instance, draft.sourceDigest(), position);
        var referenced = withReference ? create(scope) : null;
        var references = referenced == null ? List.<ResourceVersionRef>of()
                : List.of(reference(referenced.articleId(), null, null, document.digest()));
        class SnapshotResolver implements ExecutionReadAuthorizationResolver, ExecutionPreparationAuthorizationResolver {
            @Override
            public Mono<ExecutionAuthorization> resolve(String name, String tenant, String workspace, Set<String> scopes) {
                return Mono.just(new ExecutionAuthorization(new ExecutionPrincipal(name, name, ExecutionPrincipal.Kind.USER), tenant, workspace, scopes, "grant"));
            }

            @Override
            public Mono<Snapshot> readSnapshot(String name, String tenant, String workspace, Set<String> scopes, boolean includeConfiguration) {
                return resolve(name, tenant, workspace, scopes).map(value -> new Snapshot(value, null));
            }

            @Override
            public Mono<Preparation> prepare(String name, String tenant, String workspace, Set<String> scopes) {
                return resolve(name, tenant, workspace, scopes).map(value -> new Preparation(value, mock(ControlConfiguration.class)));
            }
        }
        ExecutionContextFactory factory = new ExecutionContextFactory(new SnapshotResolver(), clock);
        PreparedActionService platform = interfaceMock(PreparedActionService.class);
        when(platform.prepare(any(), any())).thenAnswer(call -> {
            PreparedActionService.Intent intent = call.getArgument(0);
            return outsideTransaction().then(Mono.defer(() -> material(intent.target().rangeRef().substring("canvas-material-".length()))))
                    .map(material -> new PreparedActionService.Preview(UUID.randomUUID().toString(), Instant.now().plusSeconds(20),
                            new ActionConfigurations.Active(ActionConfigurations.Selection.SYSTEM_DEFAULT, new DefinitionRef("action", intent.entryId(), "1"), null, true),
                            "a".repeat(64), List.of(new PreparedActionService.Material(ContextSnapshot.Origin.TARGET,
                            new SourceRef("canvas-material", intent.target(), material.inputDigest()), material.inputJson().length(), material.inputJson())), List.of(), 100,
                            new Money(BigDecimal.ONE, Currency.getInstance("USD"))));
        });
        AtomicBoolean accepted = new AtomicBoolean();
        AtomicBoolean receiptUnavailable = new AtomicBoolean();
        var resultBody = new AtomicReference<>("""
                {"status":"READY","summary":"已生成","data":{"schemaVersion":1,"root":{"id":"root","topic":"新图","children":[]}}}
                """);
        AcceptedExecution acceptedExecution = new AcceptedExecution("canvas-invocation", AcceptedExecution.Kind.INVOCATION, clock.instant());
        when(platform.receipt(anyString(), any())).thenAnswer(call -> Mono.deferContextual(values -> {
            assertTrue(ReadOperationSnapshot.find(values, call.getArgument(1)).isPresent());
            if (receiptUnavailable.get()) return Mono.error(new IllegalStateException("test receipt transport failed"));
            return outsideTransaction().then(accepted.get() ? Mono.just(acceptedExecution) : Mono.empty());
        }));
        when(platform.submitPreparedReactive(anyString(), any(), any())).thenAnswer(call -> {
            return Mono.deferContextual(values -> {
                assertTrue(ReadOperationSnapshot.find(values, call.getArgument(1)).isEmpty(), "首次受理不能携带旧只读快照");
                assertTrue(ControlPreparation.find(values, call.getArgument(1)).isPresent());
                Supplier<Mono<Void>> requireTarget = call.getArgument(2);
                ExecutionContext execution = call.getArgument(1);
                return outsideTransaction().then(transactions.required(() -> preparedMaterial(target, call.getArgument(0))
                                .flatMap(material -> adapter.requireInReactiveTransaction(List.of(material.reference()), ResourceContextAdapter.Purpose.ADMISSION, execution))
                                .then(Mono.defer(requireTarget))))
                        .then(Mono.fromSupplier(() -> {
                            accepted.set(true);
                            return acceptedExecution;
                        }));
            });
        });
        when(platform.result(anyString(), any())).thenAnswer(call -> {
            return outsideTransaction().thenReturn(new PreparedActionService.Result("canvas-invocation", new DefinitionRef("action", "canvas-mindmap-generate", "1"),
                    new DefinitionRef("schema", "article-canvas-tree", "1"), "b".repeat(64), List.of(), PreparedActionService.Status.VALID,
                    new PreparedActionService.StructuredData(JsonMapper.builder().build().readTree(resultBody.get())), null));
        });
        ExecutionControl control = interfaceMock(ExecutionControl.class);
        Invocation invocation = mock(Invocation.class);
        when(invocation.state()).thenReturn(Invocation.State.SUCCEEDED);
        when(control.status(anyString(), any())).thenAnswer(call -> Mono.deferContextual(values -> {
            assertTrue(ReadOperationSnapshot.find(values, call.getArgument(1)).isPresent());
            return outsideTransaction().thenReturn(invocation);
        }));
        when(control.request(any(), any())).thenAnswer(call -> Mono.deferContextual(values -> {
            assertTrue(ReadOperationSnapshot.find(values, call.getArgument(1)).isEmpty());
            assertTrue(ControlPreparation.find(values, call.getArgument(1)).isEmpty());
            when(invocation.state()).thenReturn(Invocation.State.CANCELLED);
            return Mono.just(mock(ControlReceipt.class));
        }));
        try (var service = new ArticleCanvasAiService(history, adapter, new ArticleAiExecutionContext(factory), platform, control,
                new AiProperties(true, "release", null), clock, ids, true, true)) {
            service.close();
            ArticleCanvasAi.Prepare input = new ArticleCanvasAi.Prepare(target, draftRef, "mindmap", "GENERATE", "生成主题图", new ArticleCanvasAi.Basis("EMPTY", null, null),
                    new ArticleCanvasAi.Selection("WHOLE", null, List.of(), null), null, 0, null, new ArticleCanvasAi.History("NONE", null, 0), references,
                    new DefinitionRef("capability", "text", "1"), new DefinitionRef("binding", "model", "1"), "budget", 16000, 4096, 30);
            ArticleCanvasAi.Prepared prepared = service.prepare(actor, auth, input).block(WAIT);
            assertNotNull(prepared);
            assertTrue(prepared.materials().path("history").isEmpty());
            assertEquals(withReference ? 1 : 0, prepared.materials().path("references").size());
            assertEquals(privateBranch ? 0L : null, material(prepared.materialSnapshotId()).block(WAIT).reference().draftRevision());
            ArticleCanvasAi.Submit submit = new ArticleCanvasAi.Submit(target, prepared.prepareId(), prepared.contentDigest(), 0);
            ArticleCanvasAi.Operation queued = service.submit(actor, submit, "canvas-submit").block(WAIT).value();
            PlatformJson receiptJson = new PlatformJson();
            assertEquals(receiptJson.write(queued), receiptJson.write(service.submit(actor, submit, "canvas-submit").block(WAIT).value()));
            assertTrue(hasPendingWork(queued));
            verify(platform, never()).submitPreparedReactive(anyString(), any(), any());
            allowEgress(false);
            ArticleCanvasAi.Operation denied = service.receipt(actor, auth, new ArticleCanvasAi.Query(target, null, "canvas-submit", null, null, null, null)).block(WAIT);
            assertEquals("UNKNOWN", denied.turn().executionState());
            assertEquals("ACCESS_DENIED", denied.turn().failureCode());
            assertFalse(accepted.get(), "文章发送权限撤销后不能受理模型调用");
            allowEgress(true);
            ArticleCanvasAi.Operation done;
            if (background) {
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "tick");
                done = null;
                for (int attempt = 0; attempt < 200; attempt++) {
                    var observed = history.turnForReceipt(actor, new ArticleCanvasAi.Query(target, null, "canvas-submit", null, null, null, null)).block(WAIT);
                    done = history.operation(actor, target, observed.id()).block(WAIT);
                    if ("READY".equals(done.turn().candidateState())) {
                        break;
                    }
                    Thread.sleep(10);
                }
            } else {
                done = service.receipt(actor, auth, new ArticleCanvasAi.Query(target, null, "canvas-submit", null, null, null, null)).block(WAIT);
            }
            assertNotNull(done);
            assertEquals("READY", done.turn().candidateState());
            assertEquals("SUCCEEDED", done.turn().executionState());
            assertFalse(hasPendingWork(done));
            assertEquals(queued.threadVersion() + 1, done.threadVersion());
            assertEquals(done.turn().candidateId(), service.receipt(actor, auth, canvasQuery(target, "canvas-submit")).block(WAIT).turn().candidateId());
            var candidateQuery = new ArticleCanvasAi.Query(target, null, null, done.turn().candidateId(), null, null, null);
            grantOtherArticleActions(ARTICLE_READ);
            var reader = UsernamePasswordAuthenticationToken.authenticated(other, "", List.of());
            assertEquals(document.json(), writing.get(reader, article).block(WAIT).document().canonicalJson());
            assertEquals(ArticleErrorCode.NOT_FOUND,
                    assertThrows(ArticleFailure.class, () -> service.candidate(actor(other), candidateQuery).block(WAIT)).code());
            var candidate = service.candidate(actor, candidateQuery).block(WAIT).candidate();
            ArticleCanvasAi.Adopt adopt = new ArticleCanvasAi.Adopt(target, candidate.id(), candidate.resultDigest(), candidate.sourceDigest(), "APPLY_DRAFT", draftRef, done.threadVersion());
            if (withReference) {
                var restore = revokeAccess("article", referenced.articleId());
                assertThrows(AccessDeniedException.class, () -> service.adopt(actor, adopt, "canvas-adopt").block(WAIT));
                assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_article_canvas_ai_adoption WHERE tenant_id=:tenant")
                        .bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(WAIT));
                restore.run();
            }
            ArticleCanvasAi.Adoption applied = service.adopt(actor, adopt, "canvas-adopt").block(WAIT).value();
            assertEquals(applied, service.adopt(actor, adopt, "canvas-adopt").block(WAIT).value());
            assertTrue(applied.source().contains("新图"));
            assertEquals("原画布标题", writing.canvasDetail(auth, new ArticleCanvas.Location(scope, article.articleId(), branch, null, draft.canvasDraftId()))
                    .block(WAIT).source().title());
            var adoptionQuery = new ArticleCanvasAi.AdoptionQuery(target, "canvas-adopt", "adopt");
            assertEquals(applied, service.adoptionReceipt(actor, adoptionQuery).block(WAIT).value());
            ArticleCanvasAi.Adoption undone = service.undo(actor, new ArticleCanvasAi.Undo(target, applied.adoptionId(), instance, applied.canvasDraftVersion(), applied.sourceDigest()), "canvas-undo").block(WAIT).value();
            assertEquals(original, undone.source());
            assertFalse(undone.undoAvailable());
            assertThrows(ArticleFailure.class, () -> service.adopt(actor, adopt, "stale-adoption").block(WAIT));
            assertEquals(1, writing.get(auth, article).block(WAIT).article().revisionNo());
            if (privateBranch) {
                assertEquals(0, writing.draft(auth, article, draftId).block(WAIT).draft().draftRevision());
            }
            verify(platform, times(2)).submitPreparedReactive(anyString(), any(), any());
            // 公共快照约束仍生效：原嵌套方式必须被拒绝，取消使用独立无快照边界。
            ArticleAiExecutionContext contexts = new ArticleAiExecutionContext(factory);
            assertThrows(AccessDeniedException.class, () -> contexts.prepare(auth, article, ArticleAiExecutionContext.Operation.CANVAS_RECOVERY,
                    Duration.ofSeconds(10), "budget", "release", "nested-read", readContext -> contexts.prepare(auth, article,
                            ArticleAiExecutionContext.Operation.CANVAS_ACTION, Duration.ofSeconds(10), "budget", "release", "nested-write",
                            writeContext -> Mono.deferContextual(values -> {
                                ReadOperationSnapshot.find(values, writeContext);
                                return Mono.just(true);
                            }))).block(WAIT));
            accepted.set(false);
            when(invocation.state()).thenReturn(Invocation.State.RUNNING);
            ArticleCanvasAi.DraftRef nextDraft = new ArticleCanvasAi.DraftRef(undone.canvasDraftId(), undone.canvasDraftVersion(), instance, undone.sourceDigest(), position);
            ArticleCanvasAi.Prepare nextInput = new ArticleCanvasAi.Prepare(target, nextDraft, "mindmap", "GENERATE", "生成另一张图", input.basis(), input.selection(),
                    null, 0, null, input.history(), references, input.capability(), input.binding(), input.budgetRef(), 16000, 4096, 30);
            ArticleCanvasAi.Prepared nextPrepared = service.prepare(actor, auth, nextInput).block(WAIT);
            service.submit(actor, new ArticleCanvasAi.Submit(target, nextPrepared.prepareId(), nextPrepared.contentDigest(), 0), "canvas-cancel-submit").block(WAIT);
            ArticleCanvasAi.Query nextQuery = new ArticleCanvasAi.Query(target, null, "canvas-cancel-submit", null, null, null, null);
            ArticleCanvasAi.Operation running = service.receipt(actor, auth, nextQuery).block(WAIT);
            assertEquals("RUNNING", running.turn().executionState());
            service.cancel(actor, new ArticleCanvasAi.Cancel(target, running.turn().id(), running.threadVersion()), "canvas-cancel").block(WAIT);
            assertEquals("CANCELLED", service.receipt(actor, auth, nextQuery).block(WAIT).turn().executionState());
            verify(control, times(1)).request(any(), any());
            verify(platform, times(3)).submitPreparedReactive(anyString(), any(), any());
            if (!privateBranch && !withReference && !background) {
                verifyCanvasRestartAndClarification(service, factory, platform, control, invocation, nextInput, receiptUnavailable, accepted, resultBody);
                var latest = history.operation(actor, target, candidate.turnId()).block(WAIT);
                var fork = service.adopt(actor, new ArticleCanvasAi.Adopt(target, candidate.id(), candidate.resultDigest(), candidate.sourceDigest(),
                        "NEW_DRAFT", nextDraft, latest.threadVersion()), "new-draft-from-candidate").block(WAIT).value();
                assertNotEquals(nextDraft.canvasDraftId(), fork.canvasDraftId());
                assertEquals(1, writing.get(auth, article).block(WAIT).article().revisionNo());

                revokeAccess("article", article.articleId());
                assertEquals(ArticleErrorCode.NOT_FOUND,
                        assertThrows(ArticleFailure.class, () -> service.adoptionReceipt(actor, adoptionQuery).block(WAIT)).code());
            }
        }
    }

    private void verifyCanvasRestartAndClarification(ArticleCanvasAiService service, ExecutionContextFactory factory,
                                                     PreparedActionService actions, ExecutionControl control, Invocation invocation, ArticleCanvasAi.Prepare input,
                                                     AtomicBoolean receiptUnavailable, AtomicBoolean accepted, AtomicReference<String> resultBody) {
        var target = input.target();
        accepted.set(false);
        var pending = createCanvasTurn(service, input, "canvas-cancel-before-admission");
        service.cancel(actor, new ArticleCanvasAi.Cancel(target, pending.turn().id(), pending.threadVersion()), "canvas-cancel-before-admission-command").block(WAIT);
        assertEquals("CANCELLED", service.receipt(actor, auth, canvasQuery(target, "canvas-cancel-before-admission")).block(WAIT).turn().executionState());
        verify(actions, times(3)).submitPreparedReactive(anyString(), any(), any());

        var restartQuery = canvasQuery(target, "canvas-restart");
        createCanvasTurn(service, input, "canvas-restart");
        receiptUnavailable.set(true);
        var uncertain = service.receipt(actor, auth, restartQuery).block(WAIT);
        assertEquals("UNKNOWN", uncertain.turn().executionState());
        assertTrue(hasPendingWork(uncertain));
        assertEquals(ArticleErrorCode.CANVAS_AI_THREAD_BUSY, assertThrows(ArticleFailure.class, () -> service.prepare(actor, auth,
                followUpCanvas(input, uncertain, "不应重复发起")).block(WAIT)).code());

        receiptUnavailable.set(false);
        when(invocation.state()).thenReturn(Invocation.State.RUNNING);
        var restartedHistory = newCanvasHistory();
        beans.addBean("history", restartedHistory);
        try (var restarted = new ArticleCanvasAiService(restartedHistory, adapter, new ArticleAiExecutionContext(factory), actions, control,
                new AiProperties(true, "release", null), clock, ids, true, true)) {
            restarted.close();
            assertTrue(restartedHistory.available());
            assertEquals(uncertain.turn().id(), restartedHistory.turnForReceipt(actor, restartQuery).block(WAIT).id());
            var running = restarted.receipt(actor, auth, restartQuery).block(WAIT);
            assertEquals("RUNNING", running.turn().executionState());
            restarted.cancel(actor, new ArticleCanvasAi.Cancel(target, running.turn().id(), running.threadVersion()), "cancel-after-restart").block(WAIT);
            var cancelled = restarted.receipt(actor, auth, restartQuery).block(WAIT);
            assertEquals("CANCELLED", cancelled.turn().executionState());
            assertEquals(Boolean.FALSE, restartedHistory.pendingWork().any(work -> cancelled.turn().id().equals(work.turnId())).block(WAIT));
        } finally {
            beans.addBean("history", history);
        }
        verify(actions, times(4)).submitPreparedReactive(anyString(), any(), any());

        resultBody.set("""
                {"status":"NEEDS_INPUT","question":"使用哪个业务场景？","options":["采购"]}
                """);
        accepted.set(false);
        when(invocation.state()).thenReturn(Invocation.State.SUCCEEDED);
        createCanvasTurn(service, input, "canvas-question");
        var question = service.receipt(actor, auth, canvasQuery(target, "canvas-question")).block(WAIT);
        assertEquals("NEEDS_INPUT", question.turn().candidateState());
        assertNull(question.turn().candidateId());
        var clarified = service.prepare(actor, auth, followUpCanvas(input, question, "采购")).block(WAIT);
        assertEquals(input.instruction(), clarified.materials().path("clarification").path("originalInstruction").asString());
        assertEquals("采购", clarified.materials().path("clarification").path("answer").asString());
        assertTrue(clarified.materials().path("history").isEmpty());
    }

    private ArticleCanvasAi.Operation createCanvasTurn(ArticleCanvasAiService service, ArticleCanvasAi.Prepare input, String operation) {
        var prepared = service.prepare(actor, auth, input).block(WAIT);
        return service.submit(actor, new ArticleCanvasAi.Submit(input.target(), prepared.prepareId(), prepared.contentDigest(), 0), operation)
                .block(WAIT).value();
    }

    private static ArticleCanvasAi.Prepare followUpCanvas(ArticleCanvasAi.Prepare input, ArticleCanvasAi.Operation previous, String answer) {
        return new ArticleCanvasAi.Prepare(input.target(), input.targetDraft(), input.canvasType(), input.task(), answer, input.basis(),
                input.selection(), previous.threadId(), previous.threadVersion(), previous.turn().id(), input.history(), input.references(),
                input.capability(), input.binding(), input.budgetRef(), input.maxInputTokens(), input.maxOutputTokens(), input.timeoutSeconds());
    }

    private boolean hasPendingWork(ArticleCanvasAi.Operation operation) {
        return Boolean.TRUE.equals(history.pendingWork().any(work -> operation.turn().id().equals(work.turnId())).block(WAIT));
    }

    private static ArticleCanvasAi.Query canvasQuery(ArticleCanvasAi.TargetRef target, String operation) {
        return new ArticleCanvasAi.Query(target, null, operation, null, null, null, null);
    }

    @Test
    void publicResourcePinUsesAuthoritativeDraftGenerationAndRejectsCrossSpaceAndEgressRevocation() {
        var alice = context(subject, scope);
        String range = ArticleAiContextAdapter.range("paragraph-a", 2, 4);
        var selection = new com.arte.ai.pojo.context.ResourceSelection("article", article.articleId(), "1", draftId, 0L, range, null);
        var pinned = adapter.pin(selection, alice).block(WAIT);
        assertEquals(0L, pinned.draftRevision());
        assertEquals(document.digest(), pinned.contentDigest());
        assertEquals("🙂", adapter.resolve(pinned, BUDGET, alice).block(WAIT).text());
        var formal = new com.arte.ai.pojo.context.ResourceSelection("article", article.articleId(), "1", null, null, range, null);
        grantOtherArticleActions(ARTICLE_READ, ARTICLE_EGRESS);
        var reader = context(other, scope);
        assertEquals(document.digest(), adapter.pin(formal, reader).block(WAIT).contentDigest());
        assertThrows(AccessDeniedException.class, () -> adapter.pin(selection, reader).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> adapter.pin(selection, context(subject, otherScope)).block(WAIT));
        db.sql("UPDATE arte_article_draft SET draft_revision=2 WHERE id=:id").bind("id", draftId).then().block(WAIT);
        assertThrows(AccessDeniedException.class, () -> adapter.pin(selection, alice).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> adapter.authorize(List.of(pinned), ResourceContextAdapter.Purpose.ADMISSION, alice).block(WAIT));
        allowEgress(false);
        assertThrows(AccessDeniedException.class, () -> adapter.pin(formal, alice).block(WAIT));
    }

    @Test
    void usesVersionedMarkdownForNewChatSelectionsAndKeepsLegacyJson() {
        var owner = context(subject, scope);
        var whole = new com.arte.ai.pojo.context.ResourceSelection("article", article.articleId(), "1", null,
                null, "@md1:whole", null);
        var pinned = adapter.pin(whole, owner).block(WAIT);
        assertEquals("开始🙂结束", adapter.resolveForAdmission(pinned, BUDGET, owner).block(WAIT).text());
        var range = new com.arte.ai.pojo.context.ResourceSelection("article", article.articleId(), "1", draftId,
                0L, "@md1:range:paragraph-a:2:4", null);
        assertEquals("🙂", adapter.resolve(adapter.pin(range, owner).block(WAIT), BUDGET, owner).block(WAIT).text());
        var old = reference(article.articleId(), null, null, document.digest());
        assertEquals(document.json(), adapter.resolve(old, BUDGET, owner).block(WAIT).text());
        allowEgress(false);
        assertThrows(AccessDeniedException.class, () -> adapter.resolveForAdmission(pinned, BUDGET, owner).block(WAIT));
    }

    @Test
    void chatPassagesRequireACompletedVectorProjectionBeforeRecall() {
        var engine = mock(com.arte.article.application.ArticlePassageRetrieval.class);
        beans.addBean("chatPassageEngine", engine);
        when(engine.modelKey()).thenReturn("c".repeat(64));
        var passages = new R2dbcArticleChatPassages(db, transactions, sources,
                beans.getBeanProvider(com.arte.article.application.ArticlePassageRetrieval.class), 10, (ArticleChatTrialCache) null, null, null, null, false);
        var selection = new com.arte.ai.pojo.context.ResourceSelection("article", article.articleId(), "1", null, null,
                "@retrieve-v1", null);
        var owner = context(subject, scope);
        db.sql("""
                INSERT IGNORE INTO arte_article_semantic_work
                    (article_id, tenant_id, workspace_id, source_version, state, attempts, fencing, run_at)
                SELECT id, tenant_id, workspace_id, version, 'PENDING', 0, 1, UTC_TIMESTAMP(6)
                FROM arte_article_document WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("article", article.articleId())
                .fetch().rowsUpdated().block(WAIT);
        var facts = db.sql("""
                UPDATE arte_article_semantic_work
                SET applied_model = :model, applied_version = source_version, applied_fence = fencing, state = :state
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                """).bind("model", "c".repeat(64)).bind("tenant", scope.tenantId())
                .bind("space", scope.workspaceId()).bind("article", article.articleId());
        facts.bind("state", "RUNNING").fetch().rowsUpdated().block(WAIT);
        assertEquals(com.arte.core.enums.ResultCodeEnum.AI_ARTICLE_INDEX_NOT_READY,
                assertThrows(com.arte.ai.application.support.AdmissionException.class,
                        () -> passages.find(selection, "开始", owner).block(WAIT)).getResultCode());
        verify(engine, never()).find(any(), any(), anyString(), anyInt());

        facts.bind("state", "DONE").fetch().rowsUpdated().block(WAIT);
        when(engine.find(any(), any(), eq("开始"), eq(10))).thenReturn(Mono.just(List.of(
                reference(article.articleId(), null, "@md1:evidence:paragraph-a:paragraph-a", document.digest()))));
        var result = passages.find(selection, "开始", owner).block(WAIT);
        assertEquals(1, result.size());
        assertEquals("开始🙂结束", adapter.resolveForAdmission(result.getFirst(), BUDGET, owner).block(WAIT).text());
        var markdown = reference(article.articleId(), null, "@md1:whole", document.digest());
        var resources = new com.arte.ai.application.context.ResourceContexts(List.of(adapter));
        var resolved = resources.resolveBatch(List.of(result.getFirst(), markdown), BUDGET, owner).block(WAIT);
        assertEquals(List.of(result.getFirst(), markdown), resolved.stream().map(fragment -> fragment.source().resource()).toList());
        assertEquals(List.of("开始🙂结束", "开始🙂结束"), resolved.stream().map(ContextSnapshot.Fragment::text).toList());
        facts.bind("state", "RUNNING").fetch().rowsUpdated().block(WAIT);
        assertEquals("开始🙂结束", resources.resolveBatch(result, BUDGET, owner).block(WAIT).getFirst().text());
        verify(engine, times(1)).find(any(), any(), anyString(), anyInt());
        allowEgress(false);
        assertThrows(AccessDeniedException.class, () -> resources.authorizeReferences(result,
                ResourceContextAdapter.Purpose.ADMISSION, owner).block(WAIT));
    }

    @Test
    void publicChatProposalUsesSelectedTargetAndCommitsSummaryWithOriginalReceipt() {
        var authentication = auth;
        var factory = new ExecutionContextFactory((name, tenant, workspace, scopes) -> Mono.just(new ExecutionAuthorization(
                new ExecutionPrincipal(name, name, ExecutionPrincipal.Kind.USER), tenant, workspace, scopes, "grant")), clock);
        var ai = new ArticleAiService(operations, new ArticleAiExecutionContext(factory), interfaceMock(ConversationService.class), interfaceMock(ChatService.class), interfaceMock(AiActionService.class),
                interfaceMock(BindingManager.class), interfaceMock(ExecutionReceiptService.class), interfaceMock(ExecutionControl.class), interfaceMock(ExecutionEventService.class),
                interfaceMock(ContextService.class), new AiProperties(true, "release", null), clock);
        var resultService = interfaceMock(com.arte.ai.api.entry.ChatResultEvidenceService.class);
        var adoption = new ArticleAiAdoptionService(ai, operations)
                .publicChat(resultService, clock);
        var query = new com.arte.ai.api.entry.ChatResultEvidenceService.Query("public-chat", "turn",
                com.arte.ai.pojo.conversation.AnswerCandidate.invocation("answer"));
        var evidence = new com.arte.ai.api.entry.ChatResultEvidenceService.Evidence(query,
                new ResultRef("answer-result", "model-result", 1, "7".repeat(64), false), 3, "文章摘要", List.of(), List.of(),
                new com.arte.ai.pojo.context.ChatLineage(List.of(), 0, false, List.of()),
                com.arte.ai.api.entry.ChatResultEvidenceService.Adoption.ELIGIBLE);
        when(resultService.find(eq(query), any())).thenReturn(Mono.just(evidence));
        when(resultService.requireForReactiveAdoption(eq(evidence), any())).thenReturn(transactions.requireWritable());
        var locate = new com.arte.article.contract.ArticleChatProposal.Locate(article, query);
        var action = com.arte.article.contract.ArticleChatProposal.Action.SUMMARY;
        var prepare = new com.arte.article.contract.ArticleChatProposal.Prepare(locate, action, new ArticleAi.Base(1, 1, null, null), null);
        assertThrows(ArticleFailure.class, () -> adoption.prepareChat(actor, authentication, prepare).block(WAIT));
        operations.link(actor, article, "public-chat").block(WAIT);
        assertFalse(operations.hasCopiedHistory(actor, article, "public-chat").block(WAIT));
        assertTrue(adoption.chatAvailability(actor, authentication, locate).block(WAIT).actions().contains(action));
        var preview = adoption.prepareChat(actor, authentication, prepare).block(WAIT);
        proposals.add(ArticleAiStore.proposalKey(subject, article, preview.proposalId()));
        assertEquals("文章摘要", preview.suggestedText());
        assertEquals(document.digest(), preview.fixed().targetDigest());
        assertEquals(evidence.result(), preview.fixed().result());
        var input = new com.arte.article.contract.ArticleChatProposal.Confirm(article, preview.proposalId(), "人工定稿摘要", null, null);
        var meta = new CommandMeta("public-adopt", "trace");
        var committed = adoption.adoptChat(actor, authentication, input, meta).block(WAIT);
        assertEquals("人工定稿摘要", revision(2).metadata().summary());
        assertEquals(document.digest(), committed.value().appliedDocumentDigest());
        assertEquals(committed.operationId(), adoption.adoptChat(actor, authentication, input, meta).block(WAIT).operationId());
        assertEquals(committed.operationId(), adoption.chatReceipt(actor, article, meta.operationKey()).block(WAIT).operationId());
        verify(resultService).requireForReactiveAdoption(eq(evidence), any());
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                adoption.adoptChat(actor, authentication, input, new CommandMeta("stale-public-adopt", "trace")).block(WAIT)).code());
        var restricted = new com.arte.ai.api.entry.ChatResultEvidenceService.Evidence(query, evidence.result(), 3,
                "工具回答", List.of(), List.of(), new com.arte.ai.pojo.context.ChatLineage(List.of(), 0, true, List.of()),
                com.arte.ai.api.entry.ChatResultEvidenceService.Adoption.TOOL_RESTRICTED);
        when(resultService.find(eq(query), any())).thenReturn(Mono.just(restricted));
        assertTrue(adoption.chatAvailability(actor, authentication, locate).block(WAIT).actions().isEmpty());
        assertEquals("TOOL_RESTRICTED", adoption.chatAvailability(actor, authentication, locate).block(WAIT).reason());

        when(resultService.find(eq(query), any())).thenReturn(Mono.just(evidence));
        var insert = com.arte.article.contract.ArticleChatProposal.Action.INSERT_AT_CURSOR;
        assertTrue(adoption.chatAvailability(actor, authentication, locate).block(WAIT).actions().contains(insert));
        var cursor = new ArticleAi.Insertion("paragraph-a", 4);
        var insertPreview = adoption.prepareChat(actor, authentication,
                new com.arte.article.contract.ArticleChatProposal.Prepare(locate, insert,
                        new ArticleAi.Base(2, 2, null, null), null, cursor)).block(WAIT);
        proposals.add(ArticleAiStore.proposalKey(subject, article, insertPreview.proposalId()));
        assertEquals("开始🙂〔插入位置〕结束", insertPreview.originalText());
        var confirmInsert = new com.arte.article.contract.ArticleChatProposal.Confirm(article, insertPreview.proposalId(), "插入", null, null);
        var insertMeta = new CommandMeta("public-adopt-insert", "trace");
        var inserted = adoption.adoptChat(actor, authentication, confirmInsert, insertMeta).block(WAIT);
        assertEquals(3L, inserted.value().revisionNo());
        var paragraph = ArticleAnchors.document(revision(3).document().canonicalJson()).path("content").get(0).path("content");
        assertEquals("开始🙂插入结束", paragraph.values().stream().map(node -> node.path("text").asString()).collect(java.util.stream.Collectors.joining()));
        assertEquals(inserted.operationId(), adoption.adoptChat(actor, authentication, confirmInsert, insertMeta).block(WAIT).operationId());
    }

    @Test
    void crossArticleAdoptionCopiesOnlyOnCommitAndKeepsHistoryOutOfTheNewConversation() {
        Target original = create(scope);
        String originalChat = ids.nextId();
        String copyChat = ids.nextId();
        operations.link(actor, original, originalChat).block(WAIT);
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), subject);
        Instant at = clock.instant();
        var originalConversation = new Conversation(originalChat, owner, "原会话", 2, null, List.of(), Conversation.State.ACTIVE, at, at);
        var copiedConversation = new Conversation(copyChat, owner, "采纳会话", 0, null, List.of(), Conversation.State.ACTIVE, at, at);
        var first = AnswerCandidate.invocation("first-answer");
        var selected = AnswerCandidate.invocation("selected-answer");
        var firstQuestion = new ChatMessage("first-question", ChatMessage.Role.USER, List.of(new ChatMessage.Text("原文提问")), List.of(), null);
        var question = new ChatMessage("second-question", ChatMessage.Role.USER, List.of(new ChatMessage.Text("副本提问")), List.of(), null);
        var oldTurn = Turn.typed("first-turn", originalChat, 1, null, null, firstQuestion, List.of(first), first, 1, at, at);
        var chosenTurn = Turn.typed("second-turn", originalChat, 2, oldTurn.turnId(), null, question, List.of(selected), selected, 1, at, at);
        var conversations = interfaceMock(ConversationService.class);
        when(conversations.find(eq(originalChat), any())).thenReturn(Mono.just(originalConversation));
        when(conversations.find(eq(copyChat), any())).thenReturn(Mono.just(copiedConversation));
        when(conversations.turns(eq(originalChat), eq(2L), any(), any()))
                .thenReturn(Mono.just(new ConversationPage<>(1, 100, 2, List.of(oldTurn, chosenTurn))));
        when(conversations.turn(eq(originalChat), eq(oldTurn.turnId()), any())).thenReturn(Mono.just(oldTurn));
        when(conversations.turn(eq(originalChat), eq(chosenTurn.turnId()), any())).thenReturn(Mono.just(chosenTurn));
        var factory = new ExecutionContextFactory((name, tenant, workspace, scopes) -> Mono.just(new ExecutionAuthorization(
                new ExecutionPrincipal(name, name, ExecutionPrincipal.Kind.USER), tenant, workspace, scopes, "grant")), clock);
        var ai = new ArticleAiService(operations, new ArticleAiExecutionContext(factory), conversations, interfaceMock(ChatService.class),
                interfaceMock(AiActionService.class), interfaceMock(BindingManager.class), interfaceMock(ExecutionReceiptService.class),
                interfaceMock(ExecutionControl.class), interfaceMock(ExecutionEventService.class), interfaceMock(ContextService.class),
                new AiProperties(true, "release", null), clock);
        var results = interfaceMock(ChatResultEvidenceService.class);
        var adoption = new ArticleAiAdoptionService(ai, operations).publicChat(results, clock);
        var query = new ChatResultEvidenceService.Query(originalChat, chosenTurn.turnId(), selected);
        var result = new ResultRef("selected-result", "model-result", 1, "7".repeat(64), false);
        var lineage = new com.arte.ai.pojo.context.ChatLineage(List.of(), 0, false, List.of());
        var sourceA = new SourceRef("history-from-a",
                new ResourceVersionRef("article", original.articleId(), "1", null, null, document.digest()),
                ContentDigests.sha256("原文"));
        var sourceB = new SourceRef("direct-from-b",
                new ResourceVersionRef("article", article.articleId(), "1", null, null, document.digest()),
                ContentDigests.sha256("副本"));
        var ineligible = new ChatResultEvidenceService.Evidence(query, result, 3, "依赖原文", List.of(sourceA), List.of(), lineage,
                ChatResultEvidenceService.Adoption.ELIGIBLE, null, List.of(), List.of(sourceA));
        var allowed = new ChatResultEvidenceService.Evidence(query, result, 3, "结合原文和副本的回答", List.of(sourceB, sourceA), List.of(), lineage,
                ChatResultEvidenceService.Adoption.ELIGIBLE, null, List.of(), List.of(sourceA));
        var locate = new ArticleChatProposal.Locate(article, query, original);
        var prepare = new ArticleChatProposal.Prepare(locate, ArticleChatProposal.Action.APPEND, new ArticleAi.Base(1, 1, null, null), null);
        when(results.find(eq(query), any())).thenReturn(Mono.just(ineligible));
        assertEquals("PROPAGATION_DENIED", adoption.chatAvailability(actor, auth, locate).block(WAIT).reason());
        assertEquals(ArticleErrorCode.PROPAGATION_DENIED, assertThrows(ArticleFailure.class,
                () -> adoption.prepareChat(actor, auth, prepare).block(WAIT)).code());
        when(results.find(eq(query), any())).thenReturn(Mono.just(allowed));
        when(results.pinHistoryResult(any(), any())).thenReturn(Mono.just(new ResultRef("first-result", "model-result", 1, "5".repeat(64), false)));
        when(results.requireForReactiveAdoption(eq(allowed), any())).thenAnswer(call -> sources.requireInReactiveTransaction(
                List.of(sourceB.resource(), sourceA.resource()), ResourceContextAdapter.Purpose.REPLAY, call.getArgument(1)));
        assertTrue(adoption.chatAvailability(actor, auth, locate).block(WAIT).actions().contains(ArticleChatProposal.Action.APPEND));
        var originalActions = adoption.chatAvailability(actor, auth, new ArticleChatProposal.Locate(original, query)).block(WAIT).actions();
        assertTrue(originalActions.contains(ArticleChatProposal.Action.APPEND));
        assertFalse(originalActions.contains(ArticleChatProposal.Action.NEW_ARTICLE));
        var preview = adoption.prepareChat(actor, auth, prepare).block(WAIT);
        proposals.add(ArticleAiStore.proposalKey(subject, article, preview.proposalId()));
        assertEquals("结合原文和副本的回答", preview.suggestedText());
        assertNull(preview.fixed().historyCopy());
        assertNull(operations.linkedArticle(actor, scope, copyChat).block(WAIT));
        assertEquals(1L, writing.get(auth, article).block(WAIT).article().revisionNo());

        var commands = mock(ChatCommandService.class);
        var failCopy = new AtomicBoolean(true);
        when(commands.createLinkedReactive(anyString(), anyString(), any(), isNull(), any(), any())).thenAnswer(call -> {
            java.util.function.Function<Conversation, Mono<Void>> link = call.getArgument(5);
            return transactions.requireWritable().then(link.apply(copiedConversation))
                    .then(Mono.defer(() -> failCopy.get() ? Mono.error(new IllegalStateException("copy failed")) : Mono.just(copiedConversation)));
        });
        var confirm = new ArticleChatProposal.Confirm(article, preview.proposalId(), null, null, null);
        var meta = new CommandMeta("copy-and-adopt", "trace");
        var restriction = workspaceSql(scope, """
                UPDATE arte_article_document SET access_restriction_mode = :mode
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                """).bind("article", original.articleId());
        restriction.bind("mode", "DENY_LIST").then().block(WAIT);
        assertEquals("PROPAGATION_DENIED", adoption.chatAvailability(actor, auth, locate).block(WAIT).reason());
        assertEquals(ArticleErrorCode.PROPAGATION_DENIED, assertThrows(ArticleFailure.class,
                () -> adoption.adoptChat(actor, auth, confirm, meta, commands).block(WAIT)).code());
        assertNull(operations.linkedArticle(actor, scope, copyChat).block(WAIT));
        assertEquals(1L, writing.get(auth, article).block(WAIT).article().revisionNo());
        restriction.bind("mode", "UNRESTRICTED").then().block(WAIT);

        var copyFailure = assertThrows(IllegalStateException.class,
                () -> adoption.adoptChat(actor, auth, confirm, meta, commands).block(WAIT));
        assertEquals("copy failed", copyFailure.getMessage());
        assertNull(operations.linkedArticle(actor, scope, copyChat).block(WAIT));
        assertEquals(1L, writing.get(auth, article).block(WAIT).article().revisionNo());
        failCopy.set(false);
        var receipt = adoption.adoptChat(actor, auth, confirm, meta, commands).block(WAIT);
        assertEquals(copyChat, receipt.value().copiedConversationId());
        assertEquals(original.articleId(), operations.linkedArticle(actor, scope, originalChat).block(WAIT));
        assertEquals(article.articleId(), operations.linkedArticle(actor, scope, copyChat).block(WAIT));
        assertFalse(ai.origin(actor, auth, scope, originalChat).block(WAIT).hasCopiedHistory());
        assertTrue(ai.origin(actor, auth, scope, copyChat).block(WAIT).hasCopiedHistory());
        assertTrue(revision(2).document().canonicalJson().contains("结合原文和副本的回答"));
        var replayed = adoption.adoptChat(actor, auth, confirm, meta, commands).block(WAIT);
        assertEquals(receipt.operationId(), replayed.operationId());
        assertEquals(copyChat, replayed.value().copiedConversationId());
        var copied = adoption.copiedHistory(actor, auth, new ArticleChatProposal.HistoryQuery(article, copyChat, null)).block(WAIT);
        assertEquals(List.of(firstQuestion, question), copied.messages().stream().map(ArticleChatProposal.HistoryMessage::question).toList());
        assertEquals(query, copied.selected());
        assertEquals(result.resultId(), copied.messages().getLast().turn().answers().getFirst().resultId());
        verify(conversations, never()).turns(eq(copyChat), anyLong(), any(), any());
        verify(commands, times(2)).createLinkedReactive(anyString(), anyString(), any(), isNull(), any(), any());
    }

    @Test
    void articleDirectoryFiltersBeforePaginationAndKeepsWorkspacePinState() {
        var owner = ContentDigests.key(scope.tenantId(), scope.workspaceId(), subject);
        for (int i = 0; i < 53; i++) {
            String id = directoryId("conversation-" + i);
            operations.link(actor, article, id).block(WAIT);
            insertDirectoryRow(owner, id, i < 3 ? "旧会话 % 目标" : "普通标题", i, i == 2);
        }
        String foreign = directoryId("foreign");
        operations.link(actor, article, foreign).block(WAIT);
        insertDirectoryRow(ContentDigests.key(scope.tenantId(), scope.workspaceId(), other), foreign, "隐藏 %", 100, true);
        insertDirectoryRow(owner, directoryId("unlinked"), "其他文章 %", 101, true);
        String pending = ContentDigests.key(directoryId("conversation-1"));
        db.sql("""
                INSERT INTO arte_ai_chat_command (command_key, conversation_key, active_key, execution_key, operation_key,
                    expires_ms, registered_ms, state, payload)
                VALUES (:key, :key, :key, :key, 'pending', 9999999999999, 0, 'PENDING', '{}')
                """).bind("key", pending).then().block(WAIT);
        var filter = new com.arte.article.contract.ArticleChatDirectory.Window(article,
                new com.arte.ai.pojo.conversation.ConversationList.WindowQuery(1, null), "%");
        var first = operations.publicWindow(actor, filter).block(WAIT);
        assertEquals(List.of(directoryId("conversation-2")), first.pinned().records().stream().map(r -> r.conversationId()).toList());
        assertEquals(2L, first.normal().total());
        assertEquals("PENDING", first.normal().records().getFirst().executionState());
        String cursor = first.normal().nextCursor();
        var next = new com.arte.ai.pojo.conversation.ConversationList.Query(false, 1, cursor, false);
        assertEquals(directoryId("conversation-0"), operations.publicPage(actor,
                new com.arte.article.contract.ArticleChatDirectory.Page(article, next, "%")).block(WAIT).records().getFirst().conversationId());
        assertThrows(IllegalArgumentException.class, () -> operations.publicPage(actor,
                new com.arte.article.contract.ArticleChatDirectory.Page(article, next, "普通")).block(WAIT));
        var workspace = operations.publicWindow(actor, new com.arte.article.contract.ArticleChatDirectory.Window(article,
                new com.arte.ai.pojo.conversation.ConversationList.WindowQuery(1, null), "%", true)).block(WAIT);
        assertEquals(List.of(directoryId("unlinked"), directoryId("conversation-2")),
                workspace.pinned().records().stream().map(item -> item.conversationId()).toList());
        assertEquals(2L, workspace.normal().total());
        assertThrows(IllegalArgumentException.class, () -> operations.publicPage(actor,
                new com.arte.article.contract.ArticleChatDirectory.Page(article, next, "%", true)).block(WAIT));
    }

    @Test
    void articleImageSessionRemainsSeparateAndRechecksEditAfterRevocation() {
        TrustedActor member = actor(other);
        ExecutionOwner owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), other);
        String conversation = directoryId("article-image");
        insertDirectoryRow(ContentDigests.key(scope.tenantId(), scope.workspaceId(), other), conversation, "文章生图", 1, false);
        grantOtherArticleActions(ARTICLE_READ, ARTICLE_EDIT);
        operations.linkImageConversation(member, article, conversation).block(WAIT);

        operations.requireImageSession(member, article, conversation).block(WAIT);
        operations.requireChatImageExecution(owner, conversation).block(WAIT);
        assertEquals(List.of(), operations.conversationIds(member, article).block(WAIT));
        assertThrows(ArticleFailure.class, () -> operations.requireImageSession(actor, article, conversation).block(WAIT));

        revokeAccess("article", article.articleId());
        grantOtherArticleActions(ARTICLE_READ);
        operations.requireChatImageRead(owner, conversation).block(WAIT);
        assertThrows(ArticleFailure.class, () -> operations.requireImageSession(member, article, conversation).block(WAIT));
        assertThrows(ArticleFailure.class, () -> operations.requireChatImageExecution(owner, conversation).block(WAIT));
    }

    private void insertDirectoryRow(String owner, String id, String title, long time, boolean pinned) {
        String key = ContentDigests.key(id);
        directoryIds.add(id);
        db.sql("INSERT INTO arte_ai_conversation (id_key,owner_key,version_no,active_invocation,workspace_snapshot) VALUES (:id,:owner,0,NULL,'{}')").bind("id", key).bind("owner", owner).then()
                .then(db.sql("""
                                INSERT INTO arte_ai_conversation_metadata (id_key, owner_key, conversation_id, title, active, metadata_version, pinned,
                                    title_manually_edited, auto_title_resolved, preview_sequence, sort_micros, created_micros, statistics_ready)
                                VALUES (:key,:owner,:id,:title,true,0,:pinned,true,true,0,:time,:time,true)
                                """).bind("key", key).bind("owner", owner).bind("id", id).bind("title", title)
                        .bind("pinned", pinned).bind("time", time).then()).block(WAIT);
    }

    @ParameterizedTest
    @CsvSource({"REWRITE, false", "REWRITE, true", "CONTINUE, false", "EXPLAIN, false"})
    void recoversLostAcceptanceWithTheFixedActionAndRange(ArticleAi.Task task, boolean editBeforeAdopting) {
        boolean continuation = task == ArticleAi.Task.CONTINUE;
        DefinitionRef action = task == ArticleAi.Task.EXPLAIN ? new DefinitionRef("action", "explain", "2") : task.action();
        var authentication = auth;
        receiptFailure.set(true);
        var factory = new ExecutionContextFactory((name, tenant, workspace, scopes) -> Mono.just(new ExecutionAuthorization(
                new ExecutionPrincipal(name, name, ExecutionPrincipal.Kind.USER), tenant, workspace, scopes, "grant")), clock);
        var actions = interfaceMock(AiActionService.class);
        var aiReceipt = interfaceMock(ExecutionReceiptService.class);
        var aiExecution = interfaceMock(ExecutionControl.class);
        var aiEvents = interfaceMock(ExecutionEventService.class);
        var snapshots = interfaceMock(ContextService.class);
        var accepted = new AtomicReference<AcceptedExecution>();
        var actualAction = new AtomicReference<EntryRequests.Action>();
        var calls = new AtomicInteger();
        String requestDigest = "1".repeat(64);
        when(actions.requestDigest(any(), any())).thenReturn(Mono.just(requestDigest));
        when(actions.execute(any(), any())).thenAnswer(call -> {
            calls.incrementAndGet();
            actualAction.set(call.getArgument(0));
            accepted.set(new AcceptedExecution("durable-invocation", AcceptedExecution.Kind.INVOCATION, clock.instant()));
            return Mono.error(new java.io.IOException("response lost after acceptance"));
        });
        when(aiReceipt.find(any(), any())).thenAnswer(call -> {
            ExecutionReceiptService.Query query = call.getArgument(0);
            assertEquals(requestDigest, query.requestDigest());
            assertEquals(action, query.action());
            return Mono.justOrEmpty(accepted.get());
        });
        var conversations = interfaceMock(ConversationService.class);
        String originalGuidance = ArticleGovernanceService.formatGuidance(new ArticleGovernance.WritingSettings(1,
                new ArticleGovernance.Profile(true, "", "", "", "", "数字", false),
                1, new ArticleGovernance.WorkspaceTerms(true, "术语甲", "", "", false), true), true);
        seedGuidance();
        var ai = new ArticleAiService(operations, new ArticleAiExecutionContext(factory), conversations, interfaceMock(ChatService.class), actions,
                interfaceMock(BindingManager.class), aiReceipt, aiExecution, aiEvents, snapshots,
                new AiProperties(true, "release", null), clock);
        var adoption = new ArticleAiAdoptionService(ai, operations);
        var base = new ArticleAi.Base(1, 1, null, null);
        var selection = new ArticleAi.Selection(ArticleAi.Material.RANGE, base, new ArticleAi.Range("paragraph-a", 2, 4), true, true, null);
        var binding = new DefinitionRef("binding", "text", "1");
        var capability = new DefinitionRef("capability", "text", "1");
        var generationOptions = new GenerationOptions(128, null, null, List.of());
        String instruction = switch (task) {
            case CONTINUE -> "续写";
            case EXPLAIN -> "解读";
            default -> "改写";
        };
        var request = new ArticleAi.Submit(article, null, null, task, instruction, selection, List.of(), capability, binding,
                "budget", 2048, generationOptions, 30, null, true);

        assertThrows(RuntimeException.class, () -> ai.submit(actor, authentication, request, "operation").block(WAIT));
        assertNull(operations.find(actor, article, "operation").block(WAIT).invocationId());
        assertEquals(originalGuidance, operations.find(actor, article, "operation").block(WAIT).plan().writingGuidance());
        setGuidance("新术语");
        assertEquals("durable-invocation", ai.lookup(actor, authentication, article, "operation").block(WAIT).invocationId());
        assertEquals("durable-invocation", ai.submit(actor, authentication, request, "operation").block(WAIT).invocationId());
        assertEquals(1, calls.get());
        assertEquals(action, actualAction.get().action());
        assertEquals(new StructuredValue.StringValue(instruction + "\n\n写作约定\n" + originalGuidance), actualAction.get().input().fields().get("instruction"));
        assertEquals("paragraph-a:2:4", actualAction.get().target().rangeRef());
        assertEquals(List.of("paragraph-a:0:2", "paragraph-a:4:6"),
                actualAction.get().references().stream().map(ResourceVersionRef::rangeRef).toList());

        ResourceVersionRef targetRef = actualAction.get().target();
        var source = new SourceRef("citation", targetRef, ContentDigests.sha256("🙂"));
        var input = new ChatMessage("input", ChatMessage.Role.USER, List.of(new ChatMessage.Text("目标")), List.of(), null);
        var generation = new GenerationRequest(List.of(input), generationOptions, List.of(), new GenerationRequest.TextOutput(), List.of(source),
                action);
        ExecutionContext current = context(subject, scope);
        var invocation = new Invocation(new InvocationRequest<>(capability, binding, CapabilityDescriptor.Kind.GENERATION, generation,
                new ExecutionOptions(current.deadline(), 1, 4096, 0, 0), current), requestDigest, null, "snapshot", null,
                Invocation.State.SUCCEEDED, 3, "attempt", new ResultRef("result", "model-result", 1, "2".repeat(64), false),
                null, clock.instant(), clock.instant());
        String modelOutput = editBeforeAdopting ? "{\"text\":\"原建议\"}"
                : "{\"citationId\":\"citation\",\"role\":\"TARGET\",\"text\":\"原建议\"}";
        if (continuation) {
            modelOutput = "- **先明确写作思路**：让段落自然衔接。\n\n新增内容如下：\n\n> 原建议";
        }
        var result = new ModelResult("result", new ModelResult.ModelIdentity("fixture", "fixture", null),
                List.of(new ChatMessage("output", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text(modelOutput)), List.of(), null)),
                ModelResult.FinishReason.STOP, true, null, Usage.unknown(), List.of(source));
        when(aiExecution.status(any(), any())).thenReturn(Mono.just(invocation));
        when(aiEvents.result(any(), any())).thenReturn(Mono.just(new InvocationResult.Generation(result)));
        when(snapshots.find(any(), any())).thenReturn(Mono.just(new ContextSnapshot("snapshot", null, binding,
                List.of(input), List.of(new ContextSnapshot.Fragment(ContextSnapshot.Origin.TARGET, source, "🙂", 2)),
                BUDGET, 80, true, "fixture", List.of(), requestDigest, clock.instant(), clock.instant().plusSeconds(60))));

        var proposal = ai.proposal(actor, authentication, article, "durable-invocation").block(WAIT);
        assertEquals("🙂", proposal.originalText());
        assertEquals("原建议", proposal.text());
        assertEquals("2".repeat(64), proposal.resultDigest());
        assertEquals(List.of(source), proposal.sources());
        assertEquals(1, writing.get(auth, article).block(WAIT).article().revisionNo());
        if (task == ArticleAi.Task.EXPLAIN) {
            var oldPlan = new ArticleAiStore.Plan(request, targetRef, List.of(), requestDigest, "old-execution", current.deadline());
            operations.register(actor, "old-explain", requestDigest, oldPlan).block(WAIT);
            assertEquals(task.action(), operations.find(actor, article, "old-explain").block(WAIT).plan().action());
            return;
        }
        String edited = editBeforeAdopting ? "{\"text\":\"人工修改\"}" : null;
        String expected = editBeforeAdopting ? edited : "原建议";
        var apply = new ArticleAi.Apply(article, "durable-invocation", "2".repeat(64), ArticleAi.Destination.FORMAL,
                edited, null, "editor-a", null, null);
        var meta = new CommandMeta("adopt-operation", "trace-adopt");
        assertThrows(RuntimeException.class, () -> adoption.adopt(actor, authentication, apply, meta).block(WAIT));
        assertEquals(1, writing.get(auth, article).block(WAIT).article().revisionNo());
        receiptFailure.set(false);
        var committed = adoption.adopt(actor, authentication, apply, meta).block(WAIT);
        assertEquals(ContentDigests.sha256(expected), committed.value().fragmentDigest());
        assertEquals("开始" + (continuation ? "🙂\n" : "") + expected + "结束", plainText(revision(2)));
        assertEquals(committed.operationId(), adoption.adopt(actor, authentication, apply, meta).block(WAIT).operationId());
        assertEquals(committed.operationId(), adoption.receipt(actor, article, meta.operationKey()).block(WAIT).operationId());
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                adoption.adopt(actor, authentication, apply, new CommandMeta("different-adoption", "trace-different")).block(WAIT)).code());

        var chatRequest = new ArticleAi.Submit(article, "conversation", 1L, null, "接着写", selection, List.of(), capability, binding,
                "budget", 2048, generationOptions, 30);
        var chatRow = operations.register(actor, "chat-operation", requestDigest,
                new ArticleAiStore.Plan(chatRequest, targetRef, List.of(), requestDigest, "original", current.deadline())).block(WAIT);
        operations.associate(actor, chatRow, new AcceptedExecution("original", AcceptedExecution.Kind.INVOCATION, clock.instant())).block(WAIT);
        var chatInput = new GenerationRequest(List.of(input), generationOptions, List.of(), new GenerationRequest.TextOutput(), List.of(source), null);
        var invocationRequest = new InvocationRequest<>(capability, binding, CapabilityDescriptor.Kind.GENERATION, chatInput, invocation.request().options(), current);
        var chatLink = new Invocation.ConversationLink("conversation", 1, "turn");
        when(conversations.turn(eq("conversation"), eq("turn"), any())).thenReturn(Mono.just(new Turn("turn", "conversation", 1, null, null,
                input, List.of("original", "regenerated"), "original", 1, clock.instant(), clock.instant())));
        when(aiExecution.status(eq("original"), any())).thenReturn(Mono.just(new Invocation(invocationRequest, requestDigest, chatLink, "snapshot", null,
                Invocation.State.SUCCEEDED, 3, "attempt", invocation.result(), null, clock.instant(), clock.instant())));
        when(aiExecution.status(eq("regenerated"), any())).thenReturn(Mono.just(new Invocation(invocationRequest, "3".repeat(64), chatLink, "snapshot", "original",
                Invocation.State.SUCCEEDED, 3, "attempt", invocation.result(), null, clock.instant(), clock.instant())));
        var regenerated = ai.proposal(actor, authentication, article, "regenerated").block(WAIT);
        assertEquals("regenerated", regenerated.invocationId());
        assertEquals(modelOutput, regenerated.text());
        assertEquals(selection, regenerated.selection());
        assertEquals(List.of(source), regenerated.sources());
        assertEquals(1, calls.get());
    }

    @ParameterizedTest
    @CsvSource({"CONTINUE,false,", "CONTINUE,true,", "TITLE,false,", "POLISH,false,", "OUTLINE,false,", "SUMMARIZE,false,", "WRITE_AT_CURSOR,false,", "INLINE_COMPLETE,false,",
            "TRANSLATE,false,REPLACE", "TRANSLATE,false,APPEND_INLINE", "TRANSLATE,false,INSERT_QUOTE"})
    void preparedArticleTaskBindsExactRequestAndAppliesTheConfirmedResult(ArticleAi.Task task, boolean manual, ArticleAi.TranslationPlacement placement) {
        boolean title = task == ArticleAi.Task.TITLE;
        boolean insertion = task.insertsAtCursor();
        boolean inline = task == ArticleAi.Task.INLINE_COMPLETE;
        boolean full = !task.editsRange() && !insertion;
        var factory = new ExecutionContextFactory((name, tenant, workspace, scopes) -> Mono.just(new ExecutionAuthorization(
                new ExecutionPrincipal(name, name, ExecutionPrincipal.Kind.USER), tenant, workspace, scopes, "grant")), clock);
        var prepared = interfaceMock(PreparedActionService.class);
        var oldActions = interfaceMock(AiActionService.class);
        var status = interfaceMock(ExecutionControl.class);
        var events = interfaceMock(ExecutionEventService.class);
        var snapshots = interfaceMock(ContextService.class);
        var ai = new ArticleAiService(operations, new ArticleAiExecutionContext(factory), interfaceMock(ConversationService.class), interfaceMock(ChatService.class), oldActions,
                interfaceMock(BindingManager.class), interfaceMock(ExecutionReceiptService.class), status, events, snapshots,
                new AiProperties(true, "release", null), clock)
                .preparedActions(prepared).templateTrials(adapter);
        when(prepared.activeTasks(anyList(), any())).thenAnswer(call -> {
            List<String> entries = call.getArgument(0);
            var tasks = new LinkedHashMap<String, PreparedActionService.ActiveTask>();
            var include = tools.jackson.databind.node.BooleanNode.FALSE;
            for (var entry : entries) {
                var definition = new DefinitionRef("action", entry, "2");
                var activeTask = new ActionConfigurations.Active(ActionConfigurations.Selection.SYSTEM_DEFAULT, definition, null, true);
                tasks.put(entry, new PreparedActionService.ActiveTask(activeTask, Map.of("includeBefore", include, "includeAfter", include)));
            }
            return Mono.just(tasks);
        });
        var available = ai.tasks(actor, auth, article).block(WAIT);
        assertEquals(ArticleAi.Task.values().length, available.size());
        assertTrue(available.stream().anyMatch(item -> item.task() == task));
        assertTrue(available.stream().allMatch(ArticleAi.TaskAvailability::available));
        var adoption = new ArticleAiAdoptionService(ai, operations);
        var base = new ArticleAi.Base(1, 1, null, null);
        var selection = insertion ? new ArticleAi.Selection(ArticleAi.Material.INSERTION, base, null, false, false, null,
                new ArticleAi.Insertion("paragraph-a", inline ? 6 : 0))
                : full ? new ArticleAi.Selection(ArticleAi.Material.FULL, base, null, false, false, null)
                : new ArticleAi.Selection(ArticleAi.Material.RANGE, base, new ArticleAi.Range("paragraph-a", 2, 4), true, true, null);
        var cap = new DefinitionRef("capability", "text", "1");
        var binding = new DefinitionRef("binding", "text", "1");
        var action = new DefinitionRef("action", task.action().id(), "2");
        var active = new ActionConfigurations.Active(ActionConfigurations.Selection.SYSTEM_DEFAULT, action, null, true);
        var options = new GenerationOptions(128, null, null, List.of());
        var request = new ArticleAi.Submit(article, null, null, task, task == ArticleAi.Task.WRITE_AT_CURSOR ? "写一段说明"
                : task == ArticleAi.Task.TRANSLATE ? "目标语言：英语" : "", selection, List.of(),
                cap, binding, "budget", 2048, options, 30);
        if (task == ArticleAi.Task.CONTINUE && !manual) {
            var pinned = ai.templateTrialSource(actor, auth, new ArticleAiService.TemplateSourceRequest(
                    "continue", article, selection, List.of())).block(WAIT);
            assertEquals(scope, pinned.scope());
            preparations.add(ArticleAiStore.templateSourceKey(subject, pinned.sourceId()));
            assertEquals(selection, pinned.selection());
            assertTrue(pinned.expiresAt().isAfter(clock.instant()));
            var variant = new ActionTemplateTrial.Variant(ActionTemplateTrial.Kind.SYSTEM_DEFAULT, action, null, null, null, null);
            var trialRequest = new ArticleAiService.PrepareTemplateTrial(pinned.sourceId(),
                    new ActionTemplateTrial.Options(variant, false, "", cap, binding, "budget", 2048, 128, 30));
            when(prepared.prepareTemplateTrial(any(), eq(variant), eq(false), eq(pinned.expiresAt()), any())).thenAnswer(call -> {
                PreparedActionService.Intent input = call.getArgument(0);
                assertEquals("paragraph-a:2:4", input.target().rangeRef());
                assertEquals("paragraph-a:0:2", input.before().rangeRef());
                assertEquals("paragraph-a:4:6", input.after().rangeRef());
                assertEquals(document.digest(), input.target().contentDigest());
                return Mono.just(new ActionTemplateTrial.Comparison(null, null, null));
            });
            assertEquals("2–4", ai.prepareTemplateTrial(actor, auth, trialRequest).block(WAIT).source().range());
            var bob = new TrustedActor(new Principal("bob", PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE), clock.instant());
            assertEquals(ArticleErrorCode.AI_OPERATION_EXPIRED, assertThrows(ArticleFailure.class,
                    () -> ai.prepareTemplateTrial(bob, auth, trialRequest).block(WAIT)).code());
            allowEgress(false);
            assertThrows(AccessDeniedException.class, () -> ai.prepareTemplateTrial(actor, auth, trialRequest).block(WAIT));
            allowEgress(true);
            assertNull(operations.invocation(actor, article, pinned.sourceId()).block(WAIT));
        }
        String prepareDigest = "a".repeat(64);
        var targetRef = new AtomicReference<ResourceVersionRef>();
        when(prepared.prepareInEntryContext(any(), any())).thenAnswer(call -> {
            PreparedActionService.Intent input = call.getArgument(0);
            targetRef.set(input.target());
            assertEquals(task.action().id(), input.entryId());
            if (insertion) {
                assertEquals(inline ? "complete:paragraph-a:6" : "insert:paragraph-a:0", input.target().rangeRef());
                assertNull(input.before());
                assertNull(input.after());
                assertEquals(inline ? "开始🙂结束" : "请在文章指定位置生成正文。",
                        adapter.resolve(input.target(), BUDGET, context(subject, scope)).block(WAIT).text());
            } else if (full) {
                assertNull(input.target().rangeRef());
                assertNull(input.before());
                assertNull(input.after());
                assertTrue(input.overrides().isEmpty());
            } else {
                assertEquals("paragraph-a:2:4", input.target().rangeRef());
                assertEquals("paragraph-a:0:2", input.before().rangeRef());
                assertEquals("paragraph-a:4:6", input.after().rangeRef());
            }
            assertTrue(input.references().isEmpty());
            ExecutionContext current = call.getArgument(1);
            var bound = ArticleAiContextAdapter.preparedCanonical(scope, input.target(), current).singleOptional();
            var foreign = ArticleAiContextAdapter.preparedCanonical(otherScope, input.target(), current).singleOptional();
            return Mono.zip(bound, foreign).map(canonicals -> {
                assertEquals(document.json(), canonicals.getT1().orElseThrow());
                assertTrue(canonicals.getT2().isEmpty());
                return new PreparedActionService.Preview("prepare-a", current.deadline(), active, prepareDigest,
                        List.of(), List.of(), 95, new com.arte.ai.pojo.budget.Money(new java.math.BigDecimal("0.2"), java.util.Currency.getInstance("CNY")));
            });
        });
        var saved = new AtomicReference<AcceptedExecution>();
        var submissionCalls = new AtomicInteger();
        when(prepared.receipt(eq("prepare-a"), any())).thenAnswer(call -> Mono.justOrEmpty(saved.get()));
        if (task == ArticleAi.Task.TRANSLATE) {
            when(prepared.supportsLinkedAcceptance()).thenReturn(true);
            when(prepared.submitLinkedPrepared(eq("prepare-a"), any(), any(), any(), any())).thenAnswer(call -> {
                ExecutionContext original = call.getArgument(1);
                java.util.function.Function<ExecutionContext, Mono<Void>> check = call.getArgument(2);
                java.util.function.Function<AcceptedExecution, Mono<Void>> link = call.getArgument(3);
                var authority = original.authorization();
                var finalAuthority = new ExecutionAuthorization(authority.principal(), authority.tenantId(),
                        authority.workspaceId(), authority.scopes(), "refreshed-grant");
                var admitted = new ExecutionContext(original.executionId(), original.traceId(), finalAuthority,
                        original.deadline(), original.parentExecutionId(), original.budgetRef(), original.releaseRef(), original.idempotencyKey());
                var accepted = new AcceptedExecution("invocation-a", AcceptedExecution.Kind.INVOCATION, clock.instant());
                return transactions.required(() -> check.apply(admitted).then(link.apply(accepted)).thenReturn(accepted))
                        .doOnNext(value -> {
                            submissionCalls.incrementAndGet();
                            saved.set(value);
                        }).then(Mono.error(new java.io.IOException("lost accepted response")));
            });
        }
        when(prepared.submitPreparedReactive(eq("prepare-a"), any(), any())).thenAnswer(call -> {
            Supplier<Mono<Void>> check = call.getArgument(2);
            return transactions.required(() -> check.get()
                    .then(Mono.fromSupplier(() -> {
                        submissionCalls.incrementAndGet();
                        return new AcceptedExecution("invocation-a", AcceptedExecution.Kind.INVOCATION, clock.instant());
                    }))).doOnNext(saved::set).then(Mono.error(new java.io.IOException("lost accepted response")));
        });

        preparations.add(ArticleAiStore.preparationKey(subject, article, "prepare-a"));
        var preview = ai.prepareTask(actor, auth, request).block(WAIT);
        assertEquals("prepare-a", preview.preparation().prepareId());
        var changed = new ArticleAi.Submit(article, null, null, task, "改变资料", selection,
                List.of(), cap, binding, "budget", 2048, options, 30).withPrepareId("prepare-a");
        assertEquals(ArticleErrorCode.IDEMPOTENCY_CONFLICT, assertThrows(ArticleFailure.class,
                () -> ai.submit(actor, auth, changed, "submit").block(WAIT)).code());
        var submitted = request.withPrepareId("prepare-a");
        assertThrows(RuntimeException.class, () -> ai.submit(actor, auth, submitted, "submit").block(WAIT));
        db.sql("UPDATE arte_article_ai_preparation SET expires_ms=0 WHERE id=:id")
                .bind("id", ArticleAiStore.preparationKey(subject, article, "prepare-a")).then().block(WAIT);
        assertEquals("invocation-a", ai.lookup(actor, auth, article, "submit").block(WAIT).invocationId());
        assertEquals("invocation-a", ai.resume(actor, auth, article, "submit").block(WAIT).invocationId());
        assertEquals(1, submissionCalls.get());
        verifyNoInteractions(oldActions);

        String excerpt = full ? document.json() : inline ? "开始🙂结束" : insertion ? "请在文章指定位置生成正文。" : "🙂";
        var ref = new SourceRef("citation", targetRef.get(), ContentDigests.sha256(excerpt));
        var user = new ChatMessage("input", ChatMessage.Role.USER, List.of(new ChatMessage.Text("目标")), List.of(), null);
        var gen = new GenerationRequest(List.of(user), options, List.of(), new GenerationRequest.TextOutput(), List.of(ref), action);
        ExecutionContext current = context(subject, scope);
        String resultDigest = "b".repeat(64);
        var invocation = new Invocation(new InvocationRequest<>(cap, binding, CapabilityDescriptor.Kind.GENERATION, gen,
                new ExecutionOptions(current.deadline(), 1, 4096, 0, 0), current), "c".repeat(64), null, "prepare-a", null,
                Invocation.State.SUCCEEDED, 3, "attempt", new ResultRef("result", "model-result", 1, resultDigest, false),
                null, clock.instant(), clock.instant());
        when(status.status(eq("invocation-a"), any())).thenReturn(Mono.just(invocation));
        when(snapshots.find(any(), any())).thenReturn(Mono.just(new ContextSnapshot("prepare-a", null, binding, List.of(user),
                List.of(new ContextSnapshot.Fragment(ContextSnapshot.Origin.TARGET, ref, excerpt, excerpt.length())), BUDGET, 80, true, "fixture",
                List.of(), prepareDigest, clock.instant(), clock.instant().plusSeconds(60))));
        if (title) {
            var titles = List.of("第一候选", "第二候选");
            when(prepared.result(eq("invocation-a"), any())).thenReturn(Mono.just(new PreparedActionService.Result("invocation-a",
                    action, WritingActionDefinition.Schema.TITLES.reference(), resultDigest, List.of(ref),
                    PreparedActionService.Status.VALID, new PreparedActionService.WritingTitles(titles), null)));
            var proposal = ai.proposal(actor, auth, article, "invocation-a").block(WAIT);
            assertEquals(titles, proposal.titles());
            assertNull(proposal.text());
            var meta = new CommandMeta("adopt-title-v2", "trace-title");
            var noChoice = new ArticleAi.Apply(article, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                    null, null, "editor-a", null, null);
            assertEquals(ArticleErrorCode.AI_PROPOSAL_NOT_READY, assertThrows(ArticleFailure.class,
                    () -> adoption.adopt(actor, auth, noChoice, meta).block(WAIT)).code());
            var pick = new ArticleAi.Apply(article, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                    null, null, "editor-a", null, null, 1);
            var acceptedTitle = adoption.adopt(actor, auth, pick, meta).block(WAIT);
            var savedTitle = revision(2);
            assertEquals("第二候选", savedTitle.summary().title());
            assertEquals(document.digest(), codec.validate(savedTitle.document()).digest());
            assertEquals(document.digest(), storedRevisionDigest(2));
            assertEquals(revision(1).metadata(), savedTitle.metadata());
            assertNull(acceptedTitle.value().continuation());
            assertEquals(acceptedTitle.operationId(), adoption.adopt(actor, auth, pick, meta).block(WAIT).operationId());
            assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class,
                    () -> adoption.adopt(actor, auth, pick, new CommandMeta("stale-title", "trace-title")).block(WAIT)).code());
            return;
        }
        if (task != ArticleAi.Task.CONTINUE) {
            boolean outline = task == ArticleAi.Task.OUTLINE;
            PreparedActionService.Output output = outline
                    ? new PreparedActionService.WritingOutline(List.of(new PreparedActionService.OutlineSection("提纲标题", List.of("要点"))))
                    : new PreparedActionService.WritingText("正式结果");
            var schema = outline ? WritingActionDefinition.Schema.OUTLINE.reference() : WritingActionDefinition.OUTPUT_SCHEMA;
            when(prepared.result(eq("invocation-a"), any())).thenReturn(Mono.just(new PreparedActionService.Result("invocation-a",
                    action, schema, resultDigest, List.of(ref), PreparedActionService.Status.VALID, output, null)));
            var proposal = ai.proposal(actor, auth, article, "invocation-a").block(WAIT);
            assertEquals(outline ? "## 提纲标题\n- 要点" : "正式结果", proposal.text());
            var apply = new ArticleAi.Apply(article, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                    null, null, "editor-a", null, null, null, placement);
            var adoptionMeta = new CommandMeta("adopt-writing-v2", "trace-writing");
            var acceptedWriting = adoption.adopt(actor, auth, apply, adoptionMeta).block(WAIT);
            assertEquals(acceptedWriting.operationId(), adoption.adopt(actor, auth, apply, adoptionMeta).block(WAIT).operationId());
            if (task == ArticleAi.Task.TRANSLATE) {
                var changedPlacement = new ArticleAi.Apply(article, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                        null, null, "editor-a", null, null, null,
                        placement == ArticleAi.TranslationPlacement.REPLACE ? ArticleAi.TranslationPlacement.APPEND_INLINE : ArticleAi.TranslationPlacement.REPLACE);
                assertEquals(ArticleErrorCode.IDEMPOTENCY_CONFLICT, assertThrows(ArticleFailure.class,
                        () -> adoption.adopt(actor, auth, changedPlacement, adoptionMeta).block(WAIT)).code());
                assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class,
                        () -> adoption.adopt(actor, auth, apply, new CommandMeta("stale-translation", "trace")).block(WAIT)).code());
            }
            var savedWriting = revision(2);
            switch (task) {
                case OUTLINE -> assertTrue(savedWriting.document().canonicalJson().contains("\"type\":\"bulletList\""));
                case SUMMARIZE -> {
                    assertEquals("正式结果", savedWriting.metadata().summary());
                    assertEquals(document.digest(), codec.validate(savedWriting.document()).digest());
                    assertEquals(document.digest(), storedRevisionDigest(2));
                }
                case POLISH -> assertEquals("开始正式结果结束", plainText(savedWriting));
                case TRANSLATE -> {
                    switch (placement) {
                        case REPLACE -> assertEquals("开始正式结果结束", plainText(savedWriting));
                        case APPEND_INLINE -> assertEquals("开始🙂（正式结果）结束", plainText(savedWriting));
                        case INSERT_QUOTE -> {
                            assertTrue(plainText(savedWriting).startsWith("开始🙂结束"));
                            assertTrue(plainText(savedWriting).endsWith("正式结果"));
                            assertTrue(savedWriting.document().canonicalJson().contains("\"type\":\"blockquote\""));
                            assertEquals(storedRevisionDigest(2), acceptedWriting.value().appliedDocumentDigest());
                        }
                    }
                }
                case INLINE_COMPLETE -> assertEquals("开始🙂结束正式结果", plainText(savedWriting));
                case WRITE_AT_CURSOR -> {
                    assertTrue(plainText(savedWriting).startsWith("正式结果"));
                    assertTrue(plainText(savedWriting).endsWith("开始🙂结束"));
                }
                default -> fail("Unexpected task " + task);
            }
            return;
        }
        when(prepared.result(eq("invocation-a"), any())).thenReturn(Mono.just(new PreparedActionService.Result("invocation-a",
                action, WritingActionDefinition.OUTPUT_SCHEMA, resultDigest, List.of(ref),
                PreparedActionService.Status.INVALID_OUTPUT, null, PreparedActionService.InvalidReason.INVALID_JSON)));
        var output = new ChatMessage("output", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text("说明\n原始输出")), List.of(), null);
        when(events.result(eq("invocation-a"), any())).thenReturn(Mono.just(new InvocationResult.Generation(new ModelResult(
                "result", new ModelResult.ModelIdentity("fixture", "fixture", null), List.of(output), ModelResult.FinishReason.STOP, true,
                null, Usage.unknown(), List.of(ref)))));
        var invalid = ai.proposal(actor, auth, article, "invocation-a").block(WAIT);
        assertNull(invalid.text());
        assertEquals("说明\n原始输出", invalid.rawResult());
        var apply = new ArticleAi.Apply(article, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                null, null, "editor-a", null, null);
        var meta = new CommandMeta("adopt-v2", "trace-adopt");
        assertEquals(ArticleErrorCode.AI_PROPOSAL_NOT_READY, assertThrows(ArticleFailure.class,
                () -> adoption.adopt(actor, auth, apply, meta).block(WAIT)).code());

        if (!manual) {
            when(prepared.result(eq("invocation-a"), any())).thenReturn(Mono.just(new PreparedActionService.Result("invocation-a",
                    action, WritingActionDefinition.OUTPUT_SCHEMA, resultDigest, List.of(ref),
                    PreparedActionService.Status.VALID, new PreparedActionService.WritingText("正式续写"), null)));
        }
        var confirmed = manual ? new ArticleAi.Apply(article, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                "正式续写", null, "editor-a", null, null) : apply;
        var accepted = adoption.adopt(actor, auth, confirmed, meta).block(WAIT);
        assertEquals(manual ? "MANUAL_EXTRACTION" : "COPY_APPROVED", accepted.value().policy());
        assertEquals("开始🙂\n正式续写结束", plainText(revision(2)));
        assertNotNull(accepted.value().continuation());
        var changedJson = revision(2).document().canonicalJson()
                .replace("结束", "结束和后续补充");
        revisions.save(auth, new com.arte.article.contract.ArticleContracts.Save(new CommandMeta("manual-v2", "trace-save"), scope,
                article.articleId(), accepted.value().articleVersion(), com.arte.article.contract.ArticleContracts.SaveReason.MANUAL_SAVE,
                "文章", new DocumentInput(ArticleContracts.CANVAS_SCHEMA_VERSION, changedJson))).block(WAIT);
        var undo = new ArticleAi.Undo(article, meta.operationKey(), "editor-a");
        var reversed = adoption.undo(actor, auth, undo).block(WAIT);
        assertEquals("开始🙂结束和后续补充", plainText(revision(4)));
        assertEquals(reversed.operationId(), adoption.undo(actor, auth, undo).block(WAIT).operationId());
    }

    @Test
    void s2aCommittedMembershipChangeStopsDeliveryAcrossIndependentInstances() throws Exception {
        var secondPool = isolatedPool();
        String attachmentId = ids.nextId();
        try {
            DatabaseClient secondDb = DatabaseClient.create(secondPool);
            var secondTransactions = new R2dbcPublicTransactionRunner(new R2dbcTransactionManager(secondPool), 10);
            var secondReceipts = new R2dbcCommandReceiptStore(secondDb, secondTransactions, json);
            var secondRevisions = new R2dbcArticleRevisionCommands(secondDb, secondTransactions, identity, secondReceipts,
                    json, ids, outbox, codec, clock, true, true, true, false, true, false, false,
                    beans.getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
            var readerNode = new R2dbcArticleWritingQueries(secondDb, secondTransactions, identity, secondReceipts, secondRevisions, json, true);
            var sourceNode = new R2dbcArticleSourceAuthorization(secondDb, secondTransactions, identity, json, clock, true,
                    beans.getBeanProvider(ArticleCanvasAiService.ReactiveHistory.class));
            var reader = UsernamePasswordAuthenticationToken.authenticated(other, "", List.of());
            grantOtherArticleActions(ARTICLE_READ);
            var collection = revisions.createCollection(auth, new CommandMeta("cross-instance-collection", "trace"),
                    scope, "跨节点资料", null, null).block(WAIT).value().collection().resource();
            grantOtherActions(collection, com.arte.core.constant.platform.PlatformActions.COLLECTION_READ);
            assertEquals(1, readerNode.get(reader, article).block(WAIT).article().revisionNo());
            assertFalse(readerNode.history(reader, article, null).block(WAIT).isEmpty());
            assertFalse(readerNode.knowledgeSearch(reader, scope, "测试文章", null, 10).block(WAIT).items().isEmpty());
            assertEquals(1, readerNode.collections(reader, scope, new com.arte.core.pojo.platform.PageQuery(1, 10), false).block(WAIT).total());

            byte[] part = new byte[com.arte.article.application.ArticleAttachmentService.PART_BYTES];
            byte[] last = new byte[]{7};
            workspaceSql(scope, """
                            INSERT INTO arte_article_attachment (id, tenant_id, workspace_id, owner_id, file_name, media_type,
                                byte_size, digest, state, version, expires_at, created_at, storage_state)
                            VALUES (:id,:tenant,:space,:owner,'fixture.bin','application/octet-stream',
                                :length,:digest,'READY',1,UTC_TIMESTAMP(),UTC_TIMESTAMP(),'LOCAL_PARTS')
                            """).bind("id", attachmentId).bind("owner", subject).bind("length", part.length + 1L)
                    .bind("digest", ContentDigests.sha256("cross-instance-fixture")).then()
                    .thenMany(Flux.just(part, last).index().concatMap(indexed -> db.sql("""
                                    INSERT INTO arte_article_attachment_part (attachment_id, part_no, digest, payload)
                                    VALUES (:id,:part,:digest,:payload)
                                    """).bind("id", attachmentId).bind("part", indexed.getT1().intValue())
                            .bind("digest", ContentDigests.sha256(indexed.getT2())).bind("payload", indexed.getT2()).then()))
                    .then(workspaceSql(scope, """
                            INSERT INTO arte_article_attachment_link (tenant_id, workspace_id, article_id, attachment_id,
                                reference_kind, reference_id, reference_version, node_id)
                            VALUES (:tenant,:space,:article,:attachment,'REVISION',:article,1,'fixture-node')
                            """).bind("article", article.articleId()).bind("attachment", attachmentId).then()).block(WAIT);

            var tools = new com.arte.article.transport.ArticleKnowledgeMcpTools(readerNode, sourceNode, secondRevisions);
            var rpc = interfaceMock(org.springframework.ai.mcp.annotation.context.McpModernRequestContext.class);
            var mcpReady = reactor.core.publisher.Sinks.<Void>empty();
            var resume = reactor.core.publisher.Sinks.<Void>empty();
            when(rpc.transportContext()).thenReturn(io.modelcontextprotocol.common.McpTransportContext.create(Map.of(
                    com.arte.core.constant.McpRequestAttributes.AUTHENTICATED_REQUEST, reader,
                    com.arte.core.constant.McpRequestAttributes.RECHECK_REQUEST_SESSION,
                    Mono.defer(() -> {
                        mcpReady.tryEmitEmpty();
                        return resume.asMono();
                    }))));
            var inFlightMcp = tools.read(rpc, scope, reference(article.articleId(), null, null, document.digest())).toFuture();
            mcpReady.asMono().block(WAIT);

            var firstPart = reactor.core.publisher.Sinks.<byte[]>one();
            var checks = new java.util.concurrent.atomic.AtomicInteger();
            var download = readerNode.attachmentDownload(reader, scope, attachmentId, article.articleId(), 1L, null).block(WAIT);
            var delivered = new java.util.concurrent.atomic.AtomicInteger();
            var inFlightDownload = download.bytes().apply(part.length - 1L, 2L).doOnNext(bytes -> {
                        delivered.incrementAndGet();
                        firstPart.tryEmitValue(bytes);
                    }).contextWrite(context -> com.arte.core.security.RequestSessionAuthority.bind(context,
                            Mono.defer(() -> checks.incrementAndGet() > 2 ? resume.asMono() : Mono.empty())))
                    .then().toFuture();
            try {
                assertArrayEquals(new byte[]{0}, firstPart.asMono().block(WAIT));
                // 节点 A 提交成员撤销，节点 B 收不到失效通知，沿用原请求身份。
                assertEquals(1L, transactions.required(() -> workspaceSql(scope, """
                                DELETE FROM arte_platform_workspace_member
                                WHERE tenant_id = :tenant AND workspace_id = :space AND subject_id = :subject
                                """).bind("subject", other).fetch().rowsUpdated()).block(WAIT));
            } finally {
                resume.tryEmitEmpty();
            }
            var mcpError = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> inFlightMcp.get(WAIT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS));
            assertInstanceOf(ArticleFailure.class, mcpError.getCause());
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> inFlightDownload.get(WAIT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS));
            assertEquals(1, delivered.get());
            assertThrows(ArticleFailure.class, () -> readerNode.get(reader, article).block(WAIT));
            assertThrows(ArticleFailure.class, () -> readerNode.history(reader, article, null).block(WAIT));
            assertEquals(List.of(), readerNode.knowledgeSearch(reader, scope, "测试文章", null, 10).block(WAIT).items());
            assertEquals(0, readerNode.collections(reader, scope, new com.arte.core.pojo.platform.PageQuery(1, 10), false).block(WAIT).total());
            assertThrows(ArticleFailure.class, () -> readerNode.attachmentDownload(reader, scope, attachmentId, article.articleId(), 1L, null).block(WAIT));
        } finally {
            secondPool.disposeLater().block(WAIT);
            db.sql("DELETE FROM arte_article_attachment_link WHERE attachment_id = :id").bind("id", attachmentId).then()
                    .then(db.sql("DELETE FROM arte_article_attachment_part WHERE attachment_id = :id").bind("id", attachmentId).then())
                    .then(db.sql("DELETE FROM arte_article_attachment WHERE id = :id").bind("id", attachmentId).then()).block(WAIT);
        }
    }

    @Test
    void collectionSourceUsesFixedRevisionAndRechecksCurrentCollectionRead() {
        var alice = context(subject, scope);
        var updatedInput = new DocumentInput(inputDocument.schemaVersion(), JSON.replace("结束", "更新后"));
        var updated = codec.validate(updatedInput);
        var saved = revisions.save(auth, new ArticleContracts.Save(new CommandMeta("collection-revision", "trace"), scope,
                article.articleId(), 1, ArticleContracts.SaveReason.MANUAL_SAVE, "测试文章", updatedInput)).block(WAIT).value();
        // 模拟只增加文章版本的元数据变更，保留真实保存的正文修订。
        assertEquals(1L, workspaceSql(scope, """
                UPDATE arte_article_document SET version=version+1
                WHERE tenant_id=:tenant AND workspace_id=:space AND id=:article AND current_revision=:revision
                """).bind("article", article.articleId()).bind("revision", saved.revisionNo()).fetch().rowsUpdated().block(WAIT));
        var head = writing.get(auth, article).block(WAIT).article();
        assertEquals(2, head.revisionNo());
        assertEquals(3, head.articleVersion());
        var collection = revisions.createCollection(auth, new CommandMeta("collection", "trace"), scope, "资料集合", null, null)
                .block(WAIT).value().collection().resource();
        String collectionId = collection.resourceId();
        var restricted = create(scope);
        var restrictedRef = new ResourceRef(scope.tenantId(), PlatformResourceTypes.ARTICLE, restricted.articleId());
        var change = new com.arte.core.pojo.collection.CollectionMemberChange(new CommandMeta("collection-add", "trace"), scope,
                collection, 0, com.arte.core.enums.collection.CollectionMemberOperation.ADD,
                List.of(restrictedRef, new ResourceRef(scope.tenantId(), PlatformResourceTypes.ARTICLE, article.articleId())));
        long version = revisions.changeCollectionMembers(auth, change, null).block(WAIT).value().membershipVersion();
        var source = new ResourceVersionRef("article", article.articleId(), "2", null, "@collection:" + collectionId + ":" + version, updated.digest());
        var selection = new ArticleAi.Selection(ArticleAi.Material.NONE, null, null, false, false, null);
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () -> operations.selectionInputs(actor, article,
                selection, null, new ArticleAi.CollectionInput(collectionId, version - 1), List.of(), false, false).block(WAIT)).code());
        var input = new ArticleAi.CollectionInput(collectionId, version);
        assertEquals(2, operations.selectionInputs(actor, article, selection, null, input, List.of(), false, false).block(WAIT).references().size());
        revokeMemberEgress(restrictedRef);
        assertEquals(1, writing.get(auth, restricted).block(WAIT).article().revisionNo());
        assertEquals(List.of(source), operations.selectionInputs(actor, article, selection, null, input, List.of(), false, false).block(WAIT).references());
        assertEquals(updated.json(), adapter.resolve(source, BUDGET, alice).block(WAIT).text());
        revokeAccess("collection", collectionId);
        assertThrows(AccessDeniedException.class, () -> adapter.authorize(List.of(source),
                ResourceContextAdapter.Purpose.REPLAY, alice).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> adapter.authorize(List.of(source),
                ResourceContextAdapter.Purpose.EXTERNAL_SEND, alice).block(WAIT));
    }

    private void seedTenant() {
        String tenant = scope.tenantId();
        String rules = json.write(rules(tenant));
        db.sql("""
                        INSERT INTO arte_platform_tenant (id, name, type, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, 'fixture tenant', 1, 0, :subject, 0, 1, '2025-01-01', '2025-01-01')
                        """).bind("tenant", tenant).bind("subject", subject).then()
                .then(db.sql("""
                        INSERT INTO arte_platform_tenant_policy (tenant_id, rules, members_may_create_workspace, policy_schema_version,
                            role_preset_version, version) VALUES (:tenant, :rules, 0, 1, 1, 0)
                        """).bind("tenant", tenant).bind("rules", rules).then())
                .thenMany(Flux.just(subject, other).concatMap(member -> db.sql("""
                        INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                        VALUES (:id, :tenant, :subject, 0, 0, 0, 0)
                        """).bind("id", ids.nextId()).bind("tenant", tenant).bind("subject", member).then()))
                .then().block(WAIT);
    }

    private void seedWorkspace(Scope target) {
        String rules = json.write(rules(target.tenantId()));
        workspaceSql(target, """
                INSERT INTO arte_platform_workspace (tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at)
                VALUES (:tenant, :space, 'fixture space', '', 0, :subject, 0, 4, '2025-01-01', '2025-01-01')
                """).bind("subject", subject).then()
                .then(workspaceSql(target, """
                        INSERT INTO arte_platform_workspace_policy (tenant_id, workspace_id, rules, policy_schema_version, role_preset_version, version)
                        VALUES (:tenant, :space, :rules, 1, 1, 0)
                        """).bind("rules", rules).then())
                .thenMany(Flux.just(subject, other).concatMap(member -> workspaceSql(target, """
                        INSERT INTO arte_platform_workspace_member (id, tenant_id, workspace_id, subject_id, subject_digest,
                            workspace_created_at, role, state, generation, version)
                        SELECT :id, tenant_id, id, :subject, :digest, created_at, 0, 0, 0, 0
                        FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :space
                        """).bind("id", ids.nextId()).bind("subject", member).bind("digest", ContentDigests.sha256(member)).then()))
                .then().block(WAIT);
    }

    private static PolicyRules rules(String tenant) {
        return DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(tenant).rules();
    }

    private void allowEgress(boolean allowed) {
        var base = rules(scope.tenantId());
        var changed = new PolicyRules(base.allowedCreationTypes(), base.extraCreationRoles(), base.guestAiAllowed(),
                base.personalCredentialsAllowed(), base.allowedProtocols(), base.allowedProviders(), base.allowedDestinations(),
                base.exportTypes(), allowed ? base.egressTypes() : Set.of(), base.shareTargetKinds());
        workspaceSql(scope, "UPDATE arte_platform_workspace_policy SET rules=:rules WHERE tenant_id=:tenant AND workspace_id=:space")
                .bind("rules", json.write(changed)).then().block(WAIT);
    }

    private void revokeMemberEgress(ResourceRef article) {
        String key = PlatformJson.resourceKey(article);
        long removed = db.sql("SELECT payload FROM arte_platform_resource_grant WHERE resource_key=:key").bind("key", key)
                .mapValue(String.class).all().map(payload -> json.read(payload, ResourceGrant.class))
                .filter(grant -> ARTICLE_EGRESS.equals(grant.action()))
                .concatMap(grant -> db.sql("DELETE FROM arte_platform_resource_grant WHERE id=:id").bind("id", grant.id()).fetch().rowsUpdated())
                .reduce(0L, Long::sum).block(WAIT);
        assertTrue(removed > 0);
    }

    private void grantOtherArticleActions(Action... actions) {
        var resource = new ResourceRef(scope.tenantId(), PlatformResourceTypes.ARTICLE, article.articleId());
        grantOtherActions(resource, actions);
    }

    private void grantOtherActions(ResourceRef resource, Action... actions) {
        var recipient = new GrantTarget.Subject(other, new CommandScope(scope.tenantId(), scope.workspaceId()), 0);
        String operation = ids.nextId();
        transactions.required(() -> Flux.fromArray(actions).concatMap(action -> {
            var grant = new ResourceGrant(ids.nextId(), resource, recipient, action, GrantStateEnum.ACTIVE,
                    null, GrantSourceEnum.SHARE, operation, subject, clock.instant(), 0);
            return db.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id,:key,:digest,:payload,0)
                            """).bind("id", grant.id()).bind("key", PlatformJson.resourceKey(resource))
                    .bind("digest", PlatformJson.resourceGrantSourceKey(grant)).bind("payload", json.write(grant)).then();
        }).then()).block(WAIT);
    }

    private Runnable revokeAccess(String type, String id) {
        String key = PlatformJson.resourceKey(new ResourceRef(scope.tenantId(), new com.arte.core.pojo.access.ResourceType(type), id));
        var grants = transactions.required(() -> db.sql("""
                        SELECT id, source_identity_digest, payload, version
                        FROM arte_platform_resource_grant WHERE resource_key=:key FOR UPDATE
                        """).bind("key", key).fetch().all().collectList()
                .flatMap(rows -> db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key=:key")
                        .bind("key", key).then().thenReturn(rows))).block(WAIT);
        return () -> transactions.required(() -> Flux.fromIterable(grants).concatMap(row -> db.sql("""
                        INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                        VALUES (:id,:key,:digest,:payload,:version)
                        """).bind("id", row.get("id")).bind("key", key).bind("digest", row.get("source_identity_digest"))
                .bind("payload", row.get("payload")).bind("version", row.get("version")).then()).then()).block(WAIT);
    }

    private DatabaseClient.GenericExecuteSpec workspaceSql(Scope target, String sql) {
        return db.sql(sql).bind("tenant", target.tenantId()).bind("space", target.workspaceId());
    }

    private Target create(Scope target) {
        var result = revisions.create(auth, new ArticleContracts.Create(new CommandMeta(ids.nextId(), "trace"), target, null,
                "测试文章", inputDocument)).block(WAIT);
        return new Target(target, result.value().articleId());
    }

    private ArticleWriting.Revision revision(long number) {
        return writing.revision(auth, article, number).block(WAIT);
    }

    private String storedRevisionDigest(long revision) {
        return workspaceSql(scope, """
                SELECT content_digest FROM arte_article_revision
                WHERE tenant_id=:tenant AND workspace_id=:space AND article_id=:article AND revision_no=:revision
                """).bind("article", article.articleId()).bind("revision", revision).mapValue(String.class).one().block(WAIT);
    }

    private String plainText(ArticleWriting.Revision revision) {
        return codec.validate(revision.document()).plainText();
    }

    private Mono<ArticleCanvasAiStore.Material> material(String id) {
        return db.sql("SELECT body_json FROM arte_article_canvas_ai_material WHERE tenant_id=:tenant AND id=:id")
                .bind("tenant", scope.tenantId()).bind("id", id).mapValue(String.class).one().map(ArticleCanvasAiStore::decodeMaterial);
    }

    private Mono<ArticleCanvasAiStore.Material> preparedMaterial(ArticleCanvasAi.TargetRef target, String id) {
        return db.sql("SELECT body_json FROM arte_article_canvas_ai_material WHERE tenant_id=:tenant AND article_id=:article AND prepare_id=:id")
                .bind("tenant", target.scope().tenantId()).bind("article", target.articleId()).bind("id", id)
                .mapValue(String.class).one().map(ArticleCanvasAiStore::decodeMaterial);
    }

    private Mono<Void> outsideTransaction() {
        return transactions.isTransactionActive().doOnNext(active -> assertFalse(active, "平台调用应在文章事务之外")).then();
    }

    private String directoryId(String suffix) {
        return subject + "-" + suffix;
    }

    private TrustedActor actor(String id) {
        return new TrustedActor(new Principal(id, PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE), clock.instant());
    }

    private R2dbcRbacIdentityService.CurrentActor current(String id) {
        return new R2dbcRbacIdentityService.CurrentActor(actor(id), id);
    }

    private void seedGuidance() {
        var terms = new ArticleGovernance.WorkspaceTerms(true, "术语甲", "", "", false);
        var profile = new ArticleGovernance.Profile(true, "", "", "", "", "数字", false);
        settings.saveTerms(auth, new ArticleGovernance.ChangeTerms(scope, 0, terms), new CommandMeta("terms", "trace")).block(WAIT);
        settings.saveProfile(auth, new ArticleGovernance.ChangeProfile(scope, 0, profile), new CommandMeta("profile", "trace")).block(WAIT);
    }

    private void setGuidance(String value) {
        var terms = new ArticleGovernance.WorkspaceTerms(true, value, "", "", false);
        settings.saveTerms(auth, new ArticleGovernance.ChangeTerms(scope, 1, terms), new CommandMeta("terms-change", "trace")).block(WAIT);
    }

    private static ExecutionContext context(String subject, Scope scope) {
        var principal = new ExecutionPrincipal(subject, subject, ExecutionPrincipal.Kind.USER);
        return new ExecutionContext("invocation", "trace", new ExecutionAuthorization(principal, scope.tenantId(),
                scope.workspaceId(), Set.of("ai:invoke", "ai:read"), "grant"), Instant.now().plusSeconds(30),
                null, "budget", "release", "operation");
    }

    private static ResourceVersionRef reference(String articleId, String draftId, String range, String digest) {
        return new ResourceVersionRef("article", articleId, "1", draftId, range, digest);
    }
}
