package com.arte.app.platform.article;

import com.arte.ainew.api.context.ContextService;
import com.arte.ainew.api.control.BindingManager;
import com.arte.ainew.api.conversation.ConversationService;
import com.arte.ainew.api.entry.*;
import com.arte.ainew.api.execution.ExecutionControl;
import com.arte.ainew.api.execution.ExecutionEventService;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionAuthorization;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionPrincipal;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.context.ControlPreparation;
import com.arte.ainew.context.ExecutionContextFactory;
import com.arte.ainew.context.ReadOperationSnapshot;
import com.arte.ainew.pojo.budget.Money;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ControlConfiguration;
import com.arte.ainew.pojo.conversation.Turn;
import com.arte.ainew.pojo.entry.EntryRequests;
import com.arte.ainew.pojo.execution.*;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.GenerationOptions;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.generation.ModelResult;
import com.arte.ainew.spi.adapter.ResourceContextAdapter;
import com.arte.ainew.spi.adapter.ResourceRetrievalProvider;
import com.arte.ainew.spi.auth.ExecutionPreparationAuthorizationResolver;
import com.arte.ainew.spi.auth.ExecutionReadAuthorizationResolver;
import com.arte.app.platform.persistence.JdbcPublicTransactionRunner;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.article.application.*;
import com.arte.article.contract.*;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.*;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.application.platform.CurrentPrincipalResolver;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.pojo.value.StructuredValue;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
import com.arte.core.utils.ContentDigests;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ArticleAiContextIntegrationTest {
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final Scope SCOPE = new Scope("tenant", "space-a");
    private static final Target ARTICLE = new Target(SCOPE, "article-a");
    private static final ContextBudget BUDGET = new ContextBudget(4096, 3500, 256, 0);
    private static final String JSON = """
            {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"paragraph-a"},
            "content":[{"type":"text","text":"开始🙂结束"}]}]}
            """;

    private Connection schemaConnection;
    private JdbcPublicTransactionRunner transactions;
    private ArticleAiContextAdapter adapter;
    private ArticleAiRetrievalProvider retrieval;
    private ArticleJdbcStore articles;
    private ArticleAiStore aiStore;
    private AuthorizationService authorization;
    private WorkspaceWriteGuard guard;
    private IdentityProvider identities;
    private ArticleDocumentCodec codec;
    private JdbcTemplate jdbc;
    private ArticleDocumentCodec.Document document;
    private boolean egress = true;
    private boolean read = true;
    private boolean collectionRead = true;
    private boolean canvasSourceRead = true;

    private static <T> T interfaceMock(Class<T> type) {
        return mock(type, withSettings().mockMaker(MockMakers.PROXY));
    }

    @BeforeEach
    void setup() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        String schema = (Files.readString(Path.of("../arte-article/scripts/arte-article-ac0-ddl-mysql.sql")) + "\n"
                + Files.readString(Path.of("../arte-article/scripts/arte-article-ac6-ddl-mysql.sql")) + "\n"
                + Files.readString(Path.of("../arte-article/scripts/arte-article-ac12-chat-proposal-migration.sql")) + "\n"
                + Files.readString(Path.of("../arte-article/scripts/arte-article-ai-preparation-migration-mysql.sql")))
                .replace(" character set ascii collate ascii_bin", "")
                .replaceAll("(?im)^\\h*engine\\h*=.*\\R", "")
                .replace("json_valid(canonical_json)", "canonical_json is json");
        // H2 2.4 的字符串 IN CHECK 使用创建约束时的会话进行比较。
        schemaConnection = ds.getConnection();
        try (StringReader script = new StringReader(schema)) {
            org.h2.tools.RunScript.execute(schemaConnection, script);
        }
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE arte_article_notice(sequence_no BIGINT AUTO_INCREMENT PRIMARY KEY,
                tenant_id VARCHAR(64), workspace_id VARCHAR(64), article_id VARCHAR(64), kind VARCHAR(32), created_at TIMESTAMP)
                """);
        transactions = new JdbcPublicTransactionRunner(ds, new DataSourceTransactionManager(ds), 5);
        var persistence = new ArticlePersistenceContext(ds, transactions);
        articles = new ArticleJdbcStore(persistence);
        var notices = new ArticleSearchStore(persistence);
        aiStore = new ArticleAiStore(persistence);
        identities = interfaceMock(IdentityProvider.class);
        when(identities.findBySubjectId(any())).thenAnswer(call -> Optional.of(
                new Principal(call.getArgument(0), PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE)));
        when(identities.findCurrentBySubjectId(any())).thenAnswer(call -> Optional.of(
                new Principal(call.getArgument(0), PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE)));
        authorization = interfaceMock(AuthorizationService.class);
        when(authorization.check(any(), any())).thenAnswer(call -> decision(call.getArgument(1)));
        when(authorization.batchCheck(any(), anyList())).thenAnswer(call -> {
            List<AccessRequest> requests = call.getArgument(1);
            return requests.stream().map(this::decision).toList();
        });
        guard = new WorkspaceWriteGuard() {
            @Override
            public <T> T inCurrentTransaction(TrustedActor actor, List<AccessRequest> requests, Supplier<T> work) {
                transactions.requireWritable();
                if (requests.isEmpty()) {
                    throw new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, "write-guard");
                }
                if (requests.stream().map(ArticleAiContextIntegrationTest.this::decision).anyMatch(value -> !value.allowed())) {
                    throw new AccessDeniedException("test denial");
                }
                return work.get();
            }
        };
        adapter = new ArticleAiContextAdapter(articles, authorization, guard, identities, transactions, Clock.systemUTC());
        retrieval = new ArticleAiRetrievalProvider(new ArticleSearchService(articles, null, null, notices, authorization,
                transactions, null), adapter);
        codec = new ArticleDocumentCodec(ArticleContentLimits.defaults());
        document = codec.validate(new DocumentInput("article-tiptap-v1", JSON));
        transactions.required(() -> {
            create(ARTICLE, "alice", document);
            create(new Target(new Scope("tenant", "space-b"), "article-b"), "alice", document);
            articles.createDraft(ARTICLE, "draft-a", "alice", "editor-a", 1, 1, document, Instant.now());
            notices.notice(ARTICLE, "REVISION", Instant.now());
            return null;
        });
    }

    @AfterEach
    void cleanup() throws Exception {
        if (schemaConnection != null) {
            try (Connection connection = schemaConnection; var statement = connection.createStatement()) {
                statement.execute("DROP ALL OBJECTS");
            }
        }
    }

    @Test
    void resolvesFixedVersionAndOwnedDraftWithUtf16RangeAndCurrentAcl() {
        var alice = context("alice", SCOPE);
        var formal = reference("article-a", null, null, document.digest());
        assertEquals(document.json(), adapter.resolve(formal, BUDGET, alice).block(WAIT).text());
        var target = reference("article-a", null, ArticleAiContextAdapter.range("paragraph-a", 2, 4), document.digest());
        assertEquals("🙂", adapter.resolve(target, BUDGET, alice).block(WAIT).text());
        var brokenRange = reference("article-a", null, ArticleAiContextAdapter.range("paragraph-a", 3, 4), document.digest());
        assertThrows(AccessDeniedException.class, () -> adapter.resolve(brokenRange, BUDGET, alice).block(WAIT));
        var draft = reference("article-a", "draft-a", null, document.digest());
        assertEquals(document.json(), adapter.resolve(draft, BUDGET, alice).block(WAIT).text());
        assertThrows(AccessDeniedException.class, () -> adapter.resolve(draft, BUDGET, context("bob", SCOPE)).block(WAIT));
        var differentDigest = reference("article-a", "draft-a", null, "0".repeat(64));
        assertThrows(AccessDeniedException.class, () -> adapter.resolve(differentDigest, BUDGET, alice).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> adapter.resolve(formal, BUDGET, context("alice", new Scope("tenant", "space-b"))).block(WAIT));

        egress = false;
        adapter.authorize(List.of(formal), ResourceContextAdapter.Purpose.REPLAY, alice).block(WAIT);
        assertThrows(AccessDeniedException.class, () -> adapter.authorize(List.of(formal),
                ResourceContextAdapter.Purpose.EXTERNAL_SEND, alice).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> transactions.required(() -> {
            adapter.requireInCurrentTransaction(List.of(formal), ResourceContextAdapter.Purpose.ADMISSION, alice);
            return null;
        }));
        read = false;
        assertThrows(AccessDeniedException.class, () -> adapter.authorize(List.of(formal), ResourceContextAdapter.Purpose.REPLAY, alice).block(WAIT));
    }

    @ParameterizedTest
    @CsvSource({"false,false,false", "false,true,false", "true,false,false", "true,true,false",
            "false,false,true", "false,true,true", "true,false,true", "true,true,true"})
    void canvasPreparationAndAdoptionReuseRealTransactionBoundaries(boolean privateBranch, boolean withReference, boolean background) throws Exception {
        String canvasDdl = Files.readString(Path.of("../arte-article/scripts/arte-article-ac11-canvas-ddl-mysql.sql"));
        String aiDdl = Files.readString(Path.of("../arte-article/scripts/arte-article-ac11-b2-canvas-ddl-mysql.sql"));
        String schema = (canvasDdl + "\n" + aiDdl.substring(aiDdl.indexOf("create table if not exists arte_article_canvas_ai_material")))
                .replace(" character set ascii collate ascii_bin", "").replaceAll("(?im)^\\h*engine\\h*=[^;\\r\\n]*(;?)", "$1");
        org.h2.tools.RunScript.execute(schemaConnection, new StringReader(schema));
        ArticlePersistenceContext persistence = new ArticlePersistenceContext(jdbc.getDataSource(), transactions);
        ArticleCanvasStore canvasStore = new ArticleCanvasStore(persistence);
        ArticleCanvasAiStore records = new ArticleCanvasAiStore(persistence);
        Clock clock = Clock.systemUTC();
        TrustedActor actor = new TrustedActor(new Principal("alice", PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE), clock.instant());
        CommandReceiptStore receipts = commandReceipts(new AtomicBoolean(false));
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        JdbcOutboxStore outbox = interfaceMock(JdbcOutboxStore.class);
        AuditSink audit = interfaceMock(AuditSink.class);
        ArticleOrganizationCommands commands = new ArticleOrganizationCommands(authorization, guard, transactions, identities, receipts, outbox, audit, ids, clock);
        ArticleWritingService writing = new ArticleWritingService(articles, codec, null, authorization, guard, interfaceMock(ResourceRegistrationService.class),
                transactions, identities, receipts, outbox, audit, ids, clock, null, null, null, canvasStore);
        ArticleCanvasService canvases = new ArticleCanvasService(canvasStore, articles, writing, codec, commands, transactions, true);
        ArticleCanvas.Branch branch = new ArticleCanvas.Branch(privateBranch ? "DRAFT" : "FORMAL", privateBranch ? 0 : 1, privateBranch ? "draft-a" : null);
        ArticleCanvasAi.TargetRef target = new ArticleCanvasAi.TargetRef(SCOPE, ARTICLE.articleId(), branch);
        ArticleCanvas.Position position = canvases.get(actor, new ArticleCanvas.Location(SCOPE, ARTICLE.articleId(), branch, "paragraph-a", null)).targetNode();
        String original = "{\"nodeData\":{\"id\":\"root\",\"topic\":\"原图\",\"children\":[]}}";
        String instance = "canvas-editor";
        ArticleCanvas.DraftReceipt draft = canvases.saveDraft(actor, new CommandMeta("canvas-draft", "trace"), new ArticleCanvas.SaveDraft(SCOPE, ARTICLE.articleId(), branch,
                position, instance, null, 0, new ArticleCanvas.Source("mindmap", "原画布标题", original, ContentDigests.sha256(original), 1))).value();
        ArticleCanvasAi.DraftRef draftRef = new ArticleCanvasAi.DraftRef(draft.canvasDraftId(), draft.canvasDraftVersion(), instance, draft.sourceDigest(), position);
        List<ResourceVersionRef> references;
        if (withReference) {
            transactions.required(() -> {
                create(new Target(SCOPE, "canvas-reference"), "alice", document);
                return null;
            });
            references = List.of(reference("canvas-reference", null, null, document.digest()));
        } else {
            references = List.of();
        }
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
            assertFalse(transactions.isTransactionActive(), "平台准备不能在文章 JDBC 事务中执行");
            PreparedActionService.Intent intent = call.getArgument(0);
            ArticleCanvasAiStore.Material material = records.material(target, "alice", intent.target().rangeRef().substring("canvas-material-".length())).orElseThrow();
            return Mono.just(new PreparedActionService.Preview(UUID.randomUUID().toString(), Instant.now().plusSeconds(20),
                    new ActionConfigurations.Active(ActionConfigurations.Selection.SYSTEM_DEFAULT, new DefinitionRef("action", intent.entryId(), "1"), null, true),
                    "a".repeat(64), List.of(new PreparedActionService.Material(ContextSnapshot.Origin.TARGET,
                    new SourceRef("canvas-material", intent.target(), material.inputDigest()), material.inputJson().length(), material.inputJson())), List.of(), 100,
                    new Money(BigDecimal.ONE, Currency.getInstance("USD"))));
        });
        AtomicBoolean accepted = new AtomicBoolean();
        AcceptedExecution acceptedExecution = new AcceptedExecution("canvas-invocation", AcceptedExecution.Kind.INVOCATION, clock.instant());
        when(platform.receipt(anyString(), any())).thenAnswer(call -> Mono.deferContextual(values -> {
            assertFalse(transactions.isTransactionActive());
            assertTrue(ReadOperationSnapshot.find(values, call.getArgument(1)).isPresent());
            return accepted.get() ? Mono.just(acceptedExecution) : Mono.empty();
        }));
        when(platform.submitPrepared(anyString(), any(), any())).thenAnswer(call -> {
            return Mono.deferContextual(values -> {
                assertFalse(transactions.isTransactionActive());
                assertTrue(ReadOperationSnapshot.find(values, call.getArgument(1)).isEmpty(), "首次受理不能携带旧只读快照");
                assertTrue(ControlPreparation.find(values, call.getArgument(1)).isPresent());
                transactions.required(() -> {
                    ArticleCanvasAiStore.Material material = records.prepared(target, "alice", call.getArgument(0)).orElseThrow();
                    adapter.requireInCurrentTransaction(List.of(material.reference()), ResourceContextAdapter.Purpose.ADMISSION, call.getArgument(1));
                    call.<Runnable>getArgument(2).run();
                    return null;
                });
                accepted.set(true);
                return Mono.just(acceptedExecution);
            });
        });
        when(platform.result(anyString(), any())).thenAnswer(call -> {
            assertFalse(transactions.isTransactionActive());
            return Mono.just(new PreparedActionService.Result("canvas-invocation", new DefinitionRef("action", "canvas-mindmap-generate", "1"),
                    new DefinitionRef("schema", "article-canvas-tree", "1"), "b".repeat(64), List.of(), PreparedActionService.Status.VALID,
                    new PreparedActionService.StructuredData(JsonMapper.builder().build().readTree(
                            "{\"status\":\"READY\",\"summary\":\"已生成\",\"data\":{\"schemaVersion\":1,\"root\":{\"id\":\"root\",\"topic\":\"新图\",\"children\":[]}}}")), null));
        });
        ExecutionControl control = interfaceMock(ExecutionControl.class);
        Invocation invocation = mock(Invocation.class);
        when(invocation.state()).thenReturn(Invocation.State.SUCCEEDED);
        when(control.status(anyString(), any())).thenAnswer(call -> Mono.deferContextual(values -> {
            assertFalse(transactions.isTransactionActive());
            assertTrue(ReadOperationSnapshot.find(values, call.getArgument(1)).isPresent());
            return Mono.just(invocation);
        }));
        when(control.request(any(), any())).thenAnswer(call -> Mono.deferContextual(values -> {
            assertTrue(ReadOperationSnapshot.find(values, call.getArgument(1)).isEmpty());
            assertTrue(ControlPreparation.find(values, call.getArgument(1)).isEmpty());
            when(invocation.state()).thenReturn(Invocation.State.CANCELLED);
            return Mono.just(mock(ControlReceipt.class));
        }));
        adapter.canvasMaterials(() -> records);
        try (ArticleCanvasAiService service = new ArticleCanvasAiService(records, canvases, writing, adapter, commands, transactions,
                new ArticleAiExecutionContext(factory), platform, control, new NewAiProperties(true, null, "release", null, null), clock, true)) {
            service.close();
            // 公共展示接口仍拒绝嵌套，修复不能放宽平台事务约束。
            assertThrows(IllegalStateException.class, () -> transactions.readOnly(() -> writing.get(actor, ARTICLE)));
            ArticleCanvasAi.Prepare input = new ArticleCanvasAi.Prepare(target, draftRef, "mindmap", "GENERATE", "生成主题图", new ArticleCanvasAi.Basis("EMPTY", null, null),
                    new ArticleCanvasAi.Selection("WHOLE", null, List.of(), null), null, 0, null, new ArticleCanvasAi.History("NONE", null, 0), references,
                    new DefinitionRef("capability", "text", "1"), new DefinitionRef("binding", "model", "1"), "budget", 16000, 4096, 30);
            var auth = UsernamePasswordAuthenticationToken.authenticated("alice", "", List.of());
            ArticleCanvasAi.Prepared prepared = service.prepare(actor, auth, input).block(WAIT);
            assertNotNull(prepared);
            assertEquals(withReference ? 1 : 0, prepared.materials().path("references").size());
            assertEquals(privateBranch ? 0L : null, records.material(target, "alice", prepared.materialSnapshotId()).orElseThrow().reference().draftRevision());
            ArticleCanvasAi.Submit submit = new ArticleCanvasAi.Submit(target, prepared.prepareId(), prepared.contentDigest(), 0);
            ArticleCanvasAi.Operation queued = service.submit(actor, submit, "canvas-submit").block(WAIT).value();
            PlatformJson receiptJson = new PlatformJson();
            assertEquals(receiptJson.write(queued), receiptJson.write(service.submit(actor, submit, "canvas-submit").block(WAIT).value()));
            egress = false;
            ArticleCanvasAi.Operation denied = service.receipt(actor, auth, new ArticleCanvasAi.Query(target, null, "canvas-submit", null, null, null, null)).block(WAIT);
            assertEquals("UNKNOWN", denied.turn().executionState());
            assertEquals("ACCESS_DENIED", denied.turn().failureCode());
            assertFalse(accepted.get(), "文章发送权限撤销后不能受理模型调用");
            egress = true;
            ArticleCanvasAi.Operation done;
            if (background) {
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "tick");
                done = null;
                for (int attempt = 0; attempt < 200; attempt++) {
                    ArticleCanvasAi.Turn observed = records.operation(target, "alice", "canvas-submit").orElseThrow();
                    done = new ArticleCanvasAi.Operation(target, observed.threadId(), records.thread(target, "alice", observed.threadId(), false).orElseThrow().version(), observed);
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
            var candidate = service.candidate(actor, new ArticleCanvasAi.Query(target, null, null, done.turn().candidateId(), null, null, null)).block(WAIT).candidate();
            ArticleCanvasAi.Adopt adopt = new ArticleCanvasAi.Adopt(target, candidate.id(), candidate.resultDigest(), candidate.sourceDigest(), "APPLY_DRAFT", draftRef, done.threadVersion());
            if (withReference) {
                canvasSourceRead = false;
                assertThrows(AccessDeniedException.class, () -> service.adopt(actor, adopt, "canvas-adopt").block(WAIT));
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM arte_article_canvas_ai_adoption", Integer.class));
                canvasSourceRead = true;
            }
            ArticleCanvasAi.Adoption applied = service.adopt(actor, adopt, "canvas-adopt").block(WAIT).value();
            assertEquals(applied, service.adopt(actor, adopt, "canvas-adopt").block(WAIT).value());
            assertTrue(applied.source().contains("新图"));
            ArticleCanvasAi.Adoption undone = service.undo(actor, new ArticleCanvasAi.Undo(target, applied.adoptionId(), instance, applied.canvasDraftVersion(), applied.sourceDigest()), "canvas-undo").block(WAIT).value();
            assertEquals(original, undone.source());
            assertEquals(1, writing.get(actor, ARTICLE).article().revisionNo());
            if (privateBranch) {
                assertEquals(0, writing.draft(actor, ARTICLE, "draft-a").draft().draftRevision());
            }
            verify(platform, times(2)).submitPrepared(anyString(), any(), any());
            // 公共快照约束仍生效：原嵌套方式必须被拒绝，取消使用独立无快照边界。
            ArticleAiExecutionContext contexts = new ArticleAiExecutionContext(factory);
            assertThrows(AccessDeniedException.class, () -> contexts.prepare(auth, ARTICLE, ArticleAiExecutionContext.Operation.CANVAS_RECOVERY,
                    Duration.ofSeconds(10), "budget", "release", "nested-read", readContext -> contexts.prepare(auth, ARTICLE,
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
            verify(platform, times(3)).submitPrepared(anyString(), any(), any());
        }
    }

    @Test
    void publicResourcePinUsesAuthoritativeDraftGenerationAndRejectsCrossSpaceAndEgressRevocation() {
        var alice = context("alice", SCOPE);
        String range = ArticleAiContextAdapter.range("paragraph-a", 2, 4);
        var selection = new com.arte.ainew.pojo.context.ResourceSelection("article", "article-a", "1", "draft-a", 0L, range, null);
        var pinned = adapter.pin(selection, alice).block(WAIT);
        assertEquals(0L, pinned.draftRevision());
        assertEquals(document.digest(), pinned.contentDigest());
        assertEquals("🙂", adapter.resolve(pinned, BUDGET, alice).block(WAIT).text());
        assertThrows(AccessDeniedException.class, () -> adapter.pin(selection, context("bob", SCOPE)).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> adapter.pin(selection, context("alice", new Scope("tenant", "space-b"))).block(WAIT));
        jdbc.update("UPDATE arte_article_draft SET draft_revision=2 WHERE id='draft-a'");
        assertThrows(AccessDeniedException.class, () -> adapter.pin(selection, alice).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> adapter.authorize(List.of(pinned), ResourceContextAdapter.Purpose.ADMISSION, alice).block(WAIT));
        egress = false;
        var formal = new com.arte.ainew.pojo.context.ResourceSelection("article", "article-a", "1", null, null, range, null);
        assertThrows(AccessDeniedException.class, () -> adapter.pin(formal, alice).block(WAIT));
    }

    @Test
    void publicChatProposalUsesSelectedTargetAndCommitsSummaryWithOriginalReceipt() {
        var clock = Clock.systemUTC();
        var actor = new TrustedActor(new Principal("alice", PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE), clock.instant());
        var authentication = UsernamePasswordAuthenticationToken.authenticated("alice", "", List.of());
        var receipts = commandReceipts(new AtomicBoolean(false));
        var ids = (com.arte.core.spi.platform.PlatformIdGenerator) () -> UUID.randomUUID().toString();
        var writing = new ArticleWritingService(articles, codec, null, authorization, guard, interfaceMock(ResourceRegistrationService.class),
                transactions, identities, receipts, interfaceMock(JdbcOutboxStore.class), interfaceMock(AuditSink.class), ids, clock);
        var factory = new ExecutionContextFactory((name, tenant, workspace, scopes) -> Mono.just(new ExecutionAuthorization(
                new ExecutionPrincipal(name, name, ExecutionPrincipal.Kind.USER), tenant, workspace, scopes, "grant")), clock);
        var ai = new ArticleAiService(aiStore, articles, writing, authorization, guard, transactions,
                new ArticleAiExecutionContext(factory), interfaceMock(ConversationService.class), interfaceMock(ChatService.class), interfaceMock(AiActionService.class),
                interfaceMock(BindingManager.class), interfaceMock(ExecutionReceiptService.class), interfaceMock(ExecutionControl.class), interfaceMock(ExecutionEventService.class),
                interfaceMock(ContextService.class), new NewAiProperties(true, "appDataSource", "release", null, null), clock, null);
        var resultService = interfaceMock(com.arte.ainew.api.entry.ChatResultEvidenceService.class);
        var adoption = new ArticleAiAdoptionService(ai, aiStore, writing, articles, codec, adapter, authorization, guard,
                transactions, new DefaultCommandExecutor(transactions, new CurrentPrincipalResolver(identities), receipts, ids, clock), receipts)
                .publicChat(resultService, clock);
        var query = new com.arte.ainew.api.entry.ChatResultEvidenceService.Query("public-chat", "turn",
                com.arte.ainew.pojo.conversation.AnswerCandidate.invocation("answer"));
        var evidence = new com.arte.ainew.api.entry.ChatResultEvidenceService.Evidence(query,
                new ResultRef("answer-result", "model-result", 1, "7".repeat(64), false), 3, "文章摘要", List.of(), List.of(),
                new com.arte.ainew.pojo.context.ChatLineage(List.of(), 0, false, List.of()),
                com.arte.ainew.api.entry.ChatResultEvidenceService.Adoption.ELIGIBLE);
        when(resultService.find(eq(query), any())).thenReturn(Mono.just(evidence));
        var locate = new com.arte.article.contract.ArticleChatProposal.Locate(ARTICLE, query);
        var action = com.arte.article.contract.ArticleChatProposal.Action.SUMMARY;
        var prepare = new com.arte.article.contract.ArticleChatProposal.Prepare(locate, action, new ArticleAi.Base(1, 1, null, null), null);
        assertThrows(ArticleFailure.class, () -> adoption.prepareChat(actor, authentication, prepare).block(WAIT));
        aiStore.link("alice", ARTICLE, "public-chat", clock.instant());
        assertTrue(adoption.chatAvailability(actor, authentication, locate).block(WAIT).actions().contains(action));
        var preview = adoption.prepareChat(actor, authentication, prepare).block(WAIT);
        assertEquals("文章摘要", preview.suggestedText());
        assertEquals(document.digest(), preview.fixed().targetDigest());
        assertEquals(evidence.result(), preview.fixed().result());
        var input = new com.arte.article.contract.ArticleChatProposal.Confirm(ARTICLE, preview.proposalId(), "人工定稿摘要", null, null);
        var meta = new CommandMeta("public-adopt", "trace");
        var committed = adoption.adoptChat(actor, authentication, input, meta).block(WAIT);
        assertEquals("人工定稿摘要", articles.revision(ARTICLE, 2).orElseThrow().view().metadata().summary());
        assertEquals(document.digest(), committed.value().appliedDocumentDigest());
        assertEquals(committed.operationId(), adoption.adoptChat(actor, authentication, input, meta).block(WAIT).operationId());
        assertEquals(committed.operationId(), adoption.chatReceipt(actor, ARTICLE, meta.operationKey()).block(WAIT).operationId());
        org.mockito.Mockito.verify(resultService).requireForAdoption(eq(evidence), any());
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                adoption.adoptChat(actor, authentication, input, new CommandMeta("stale-public-adopt", "trace")).block(WAIT)).code());
        var restricted = new com.arte.ainew.api.entry.ChatResultEvidenceService.Evidence(query, evidence.result(), 3,
                "工具回答", List.of(), List.of(), new com.arte.ainew.pojo.context.ChatLineage(List.of(), 0, true, List.of()),
                com.arte.ainew.api.entry.ChatResultEvidenceService.Adoption.TOOL_RESTRICTED);
        when(resultService.find(eq(query), any())).thenReturn(Mono.just(restricted));
        assertTrue(adoption.chatAvailability(actor, authentication, locate).block(WAIT).actions().isEmpty());
        assertEquals("TOOL_RESTRICTED", adoption.chatAvailability(actor, authentication, locate).block(WAIT).reason());

    }

    @Test
    void articleDirectoryFiltersBeforePaginationAndKeepsWorkspacePinState() {
        jdbc.execute("""
                CREATE TABLE arte_ai_conversation(id_key VARCHAR(64) PRIMARY KEY, owner_key VARCHAR(64),
                  active_invocation VARCHAR(64), active_kind VARCHAR(32))
                """);
        jdbc.execute("""
                CREATE TABLE arte_ai_conversation_metadata(id_key VARCHAR(64) PRIMARY KEY, owner_key VARCHAR(64),
                  conversation_id VARCHAR(64), title VARCHAR(256), active BOOLEAN, metadata_version BIGINT,
                  pinned BOOLEAN, title_manually_edited BOOLEAN, auto_title_resolved BOOLEAN, preview_text VARCHAR(256),
                  user_message_count BIGINT, last_message_micros BIGINT, sort_micros BIGINT, created_micros BIGINT,
                  statistics_ready BOOLEAN)
                """);
        jdbc.execute("CREATE TABLE arte_ai_chat_command(active_key VARCHAR(64) UNIQUE)");
        var owner = ContentDigests.key("tenant", "space-a", "alice");
        for (int i = 0; i < 53; i++) {
            String id = "conversation-" + i;
            aiStore.link("alice", ARTICLE, id, Instant.now());
            insertDirectoryRow(owner, id, i < 3 ? "旧会话 % 目标" : "普通标题", i, i == 2);
        }
        aiStore.link("alice", ARTICLE, "foreign", Instant.now());
        insertDirectoryRow(ContentDigests.key("tenant", "space-a", "bob"), "foreign", "隐藏 %", 100, true);
        insertDirectoryRow(owner, "unlinked", "其他文章 %", 101, true);
        jdbc.update("INSERT INTO arte_ai_chat_command(active_key) VALUES (?)", ContentDigests.key("conversation-1"));
        var filter = new com.arte.article.contract.ArticleChatDirectory.Window(ARTICLE,
                new com.arte.ainew.pojo.conversation.ConversationList.WindowQuery(1, null), "%");
        var first = aiStore.publicWindow("alice", filter);
        assertEquals(List.of("conversation-2"), first.pinned().records().stream().map(r -> r.conversationId()).toList());
        assertEquals(2L, first.normal().total());
        assertEquals("PENDING", first.normal().records().getFirst().executionState());
        String cursor = first.normal().nextCursor();
        var next = new com.arte.ainew.pojo.conversation.ConversationList.Query(false, 1, cursor, false);
        assertEquals("conversation-0", aiStore.publicPage("alice",
                new com.arte.article.contract.ArticleChatDirectory.Page(ARTICLE, next, "%")).records().getFirst().conversationId());
        assertThrows(IllegalArgumentException.class, () -> aiStore.publicPage("alice",
                new com.arte.article.contract.ArticleChatDirectory.Page(ARTICLE, next, "普通")));
    }

    private void insertDirectoryRow(String owner, String id, String title, long time, boolean pinned) {
        String key = ContentDigests.key(id);
        jdbc.update("INSERT INTO arte_ai_conversation VALUES (?,?,NULL,NULL)", key, owner);
        jdbc.update("""
                INSERT INTO arte_ai_conversation_metadata VALUES (?,?,?,?,true,0,?,true,true,NULL,0,NULL,?,?,true)
                """, key, owner, id, title, pinned, time, time);
    }

    @Test
    void sqlRetrievalReturnsAuthorizedFixedCandidatesAndActualRevisionWatermark() {
        var context = context("alice", SCOPE);
        var query = new ResourceRetrievalProvider.Query("开始", 10);
        var matches = retrieval.retrieve(query, context).block(WAIT);
        assertEquals("article-sql-v1", matches.indexVersion());
        assertEquals(jdbc.queryForObject("SELECT MAX(sequence_no) FROM arte_article_notice", Long.class), matches.watermark());
        assertEquals(List.of(new ResourceRetrievalProvider.Candidate(reference("article-a", null, null, document.digest()), 1)),
                matches.items());
        egress = false;
        assertTrue(retrieval.retrieve(query, context).block(WAIT).items().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"REWRITE, false", "REWRITE, true", "CONTINUE, false", "EXPLAIN, false"})
    void recoversLostAcceptanceWithTheFixedActionAndRange(ArticleAi.Task task, boolean editBeforeAdopting) {
        boolean continuation = task == ArticleAi.Task.CONTINUE;
        DefinitionRef action = task == ArticleAi.Task.EXPLAIN ? new DefinitionRef("action", "explain", "2") : task.action();
        var clock = Clock.systemUTC();
        var actor = new TrustedActor(new Principal("alice", PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE), clock.instant());
        var authentication = UsernamePasswordAuthenticationToken.authenticated("alice", "", List.of());
        var receiptFailure = new AtomicBoolean(true);
        CommandReceiptStore commandReceipts = commandReceipts(receiptFailure);
        var ids = (com.arte.core.spi.platform.PlatformIdGenerator) () -> UUID.randomUUID().toString();
        var writing = new ArticleWritingService(articles, codec, null, authorization, guard, interfaceMock(ResourceRegistrationService.class),
                transactions, identities, commandReceipts, interfaceMock(JdbcOutboxStore.class), interfaceMock(AuditSink.class), ids, clock);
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
        var governance = mock(ArticleGovernanceService.class);
        String originalGuidance = "空间术语（冲突时优先）：术语甲。\n个人写作偏好：保留数字";
        when(governance.guidance(actor, SCOPE, true)).thenReturn(originalGuidance);
        var ai = new ArticleAiService(aiStore, articles, writing, authorization, guard, transactions,
                new ArticleAiExecutionContext(factory), conversations, interfaceMock(ChatService.class), actions,
                interfaceMock(BindingManager.class), aiReceipt, aiExecution, aiEvents, snapshots,
                new NewAiProperties(true, "appDataSource", "release", null, null), clock, null, governance);
        var adoption = new ArticleAiAdoptionService(ai, aiStore, writing, articles, codec, adapter, authorization, guard,
                transactions, new DefaultCommandExecutor(transactions, new CurrentPrincipalResolver(identities), commandReceipts, ids, clock), commandReceipts);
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
        var request = new ArticleAi.Submit(ARTICLE, null, null, task, instruction, selection, List.of(), capability, binding,
                "budget", 2048, generationOptions, 30, null, true);

        assertThrows(RuntimeException.class, () -> ai.submit(actor, authentication, request, "operation").block(WAIT));
        assertNull(aiStore.operation("alice", SCOPE, "operation", false).orElseThrow().invocationId());
        assertEquals(originalGuidance, aiStore.operation("alice", SCOPE, "operation", false).orElseThrow().plan().writingGuidance());
        when(governance.guidance(actor, SCOPE, true)).thenReturn("更新后的写作偏好");
        assertEquals("durable-invocation", ai.lookup(actor, authentication, ARTICLE, "operation").block(WAIT).invocationId());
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
        ExecutionContext current = context("alice", SCOPE);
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

        var proposal = ai.proposal(actor, authentication, ARTICLE, "durable-invocation").block(WAIT);
        assertEquals("🙂", proposal.originalText());
        assertEquals("原建议", proposal.text());
        assertEquals("2".repeat(64), proposal.resultDigest());
        assertEquals(List.of(source), proposal.sources());
        assertEquals(1, articles.head("tenant", "article-a", false).orElseThrow().view().revisionNo());
        if (task == ArticleAi.Task.EXPLAIN) {
            var oldPlan = new ArticleAiStore.Plan(request, targetRef, List.of(), requestDigest, "old-execution", current.deadline());
            transactions.required(() -> {
                aiStore.insert("alice", "old-explain", requestDigest, oldPlan, clock.instant());
                return null;
            });
            assertEquals(task.action(), aiStore.operation("alice", SCOPE, "old-explain", false).orElseThrow().plan().action());
            return;
        }
        String edited = editBeforeAdopting ? "{\"text\":\"人工修改\"}" : null;
        String expected = editBeforeAdopting ? edited : "原建议";
        var apply = new ArticleAi.Apply(ARTICLE, "durable-invocation", "2".repeat(64), ArticleAi.Destination.FORMAL,
                edited, null, "editor-a", null, null);
        var meta = new CommandMeta("adopt-operation", "trace-adopt");
        assertThrows(RuntimeException.class, () -> adoption.adopt(actor, authentication, apply, meta).block(WAIT));
        assertEquals(1, articles.head("tenant", "article-a", false).orElseThrow().view().revisionNo());
        receiptFailure.set(false);
        var committed = adoption.adopt(actor, authentication, apply, meta).block(WAIT);
        assertEquals(ContentDigests.sha256(expected), committed.value().fragmentDigest());
        assertEquals("开始" + (continuation ? "🙂\n" : "") + expected + "结束", articles.revision(ARTICLE, 2).orElseThrow().plainText());
        assertEquals(committed.operationId(), adoption.adopt(actor, authentication, apply, meta).block(WAIT).operationId());
        assertEquals(committed.operationId(), adoption.receipt(actor, ARTICLE, meta.operationKey()).block(WAIT).operationId());
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                adoption.adopt(actor, authentication, apply, new CommandMeta("different-adoption", "trace-different")).block(WAIT)).code());

        var chatRequest = new ArticleAi.Submit(ARTICLE, "conversation", 1L, null, "接着写", selection, List.of(), capability, binding,
                "budget", 2048, generationOptions, 30);
        aiStore.insert("alice", "chat-operation", requestDigest,
                new ArticleAiStore.Plan(chatRequest, targetRef, List.of(), requestDigest, "original", current.deadline()), clock.instant());
        aiStore.associate("alice", SCOPE, "chat-operation", "original", clock.instant());
        var chatInput = new GenerationRequest(List.of(input), generationOptions, List.of(), new GenerationRequest.TextOutput(), List.of(source), null);
        var invocationRequest = new InvocationRequest<>(capability, binding, CapabilityDescriptor.Kind.GENERATION, chatInput, invocation.request().options(), current);
        var chatLink = new Invocation.ConversationLink("conversation", 1, "turn");
        when(conversations.turn(eq("conversation"), eq("turn"), any())).thenReturn(Mono.just(new Turn("turn", "conversation", 1, null, null,
                input, List.of("original", "regenerated"), "original", 1, clock.instant(), clock.instant())));
        when(aiExecution.status(eq("original"), any())).thenReturn(Mono.just(new Invocation(invocationRequest, requestDigest, chatLink, "snapshot", null,
                Invocation.State.SUCCEEDED, 3, "attempt", invocation.result(), null, clock.instant(), clock.instant())));
        when(aiExecution.status(eq("regenerated"), any())).thenReturn(Mono.just(new Invocation(invocationRequest, "3".repeat(64), chatLink, "snapshot", "original",
                Invocation.State.SUCCEEDED, 3, "attempt", invocation.result(), null, clock.instant(), clock.instant())));
        var regenerated = ai.proposal(actor, authentication, ARTICLE, "regenerated").block(WAIT);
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
        var clock = Clock.systemUTC();
        var actor = new TrustedActor(new Principal("alice", PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE), clock.instant());
        var auth = UsernamePasswordAuthenticationToken.authenticated("alice", "", List.of());
        var commandReceipts = commandReceipts(new AtomicBoolean(false));
        var ids = (com.arte.core.spi.platform.PlatformIdGenerator) () -> UUID.randomUUID().toString();
        var writing = new ArticleWritingService(articles, codec, null, authorization, guard, interfaceMock(ResourceRegistrationService.class),
                transactions, identities, commandReceipts, interfaceMock(JdbcOutboxStore.class), interfaceMock(AuditSink.class), ids, clock);
        var factory = new ExecutionContextFactory((name, tenant, workspace, scopes) -> Mono.just(new ExecutionAuthorization(
                new ExecutionPrincipal(name, name, ExecutionPrincipal.Kind.USER), tenant, workspace, scopes, "grant")), clock);
        var prepared = interfaceMock(PreparedActionService.class);
        var oldActions = interfaceMock(AiActionService.class);
        var status = interfaceMock(ExecutionControl.class);
        var events = interfaceMock(ExecutionEventService.class);
        var snapshots = interfaceMock(ContextService.class);
        var ai = new ArticleAiService(aiStore, articles, writing, authorization, guard, transactions,
                new ArticleAiExecutionContext(factory), interfaceMock(ConversationService.class), interfaceMock(ChatService.class), oldActions,
                interfaceMock(BindingManager.class), interfaceMock(ExecutionReceiptService.class), status, events, snapshots,
                new NewAiProperties(true, "appDataSource", "release", null, null), clock, null)
                .preparedActions(prepared).templateTrials(adapter);
        when(prepared.activeTask(anyString(), any())).thenAnswer(call -> {
            var definition = new DefinitionRef("action", call.getArgument(0), "2");
            var activeTask = new ActionConfigurations.Active(ActionConfigurations.Selection.SYSTEM_DEFAULT, definition, null, true);
            var include = tools.jackson.databind.node.BooleanNode.FALSE;
            return Mono.just(new PreparedActionService.ActiveTask(activeTask, Map.of("includeBefore", include, "includeAfter", include)));
        });
        var available = ai.tasks(actor, auth, ARTICLE).block(WAIT);
        assertEquals(ArticleAi.Task.values().length, available.size());
        assertTrue(available.stream().anyMatch(item -> item.task() == task));
        assertTrue(available.stream().allMatch(ArticleAi.TaskAvailability::available));
        var adoption = new ArticleAiAdoptionService(ai, aiStore, writing, articles, codec, adapter, authorization, guard,
                transactions, new DefaultCommandExecutor(transactions, new CurrentPrincipalResolver(identities), commandReceipts, ids, clock), commandReceipts);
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
        var request = new ArticleAi.Submit(ARTICLE, null, null, task, task == ArticleAi.Task.WRITE_AT_CURSOR ? "写一段说明"
                : task == ArticleAi.Task.TRANSLATE ? "目标语言：英语" : "", selection, List.of(),
                cap, binding, "budget", 2048, options, 30);
        if (task == ArticleAi.Task.CONTINUE && !manual) {
            var pinned = ai.templateTrialSource(actor, auth, new ArticleAiService.TemplateSourceRequest(
                    "continue", ARTICLE, selection, List.of())).block(WAIT);
            assertEquals(SCOPE, pinned.scope());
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
            egress = false;
            assertThrows(AccessDeniedException.class, () -> ai.prepareTemplateTrial(actor, auth, trialRequest).block(WAIT));
            egress = true;
            assertTrue(aiStore.invocation("alice", ARTICLE, pinned.sourceId()).isEmpty());
        }
        String prepareDigest = "a".repeat(64);
        var targetRef = new AtomicReference<ResourceVersionRef>();
        when(prepared.prepare(any(), any())).thenAnswer(call -> {
            PreparedActionService.Intent input = call.getArgument(0);
            targetRef.set(input.target());
            assertEquals(task.action().id(), input.entryId());
            if (insertion) {
                assertEquals(inline ? "complete:paragraph-a:6" : "insert:paragraph-a:0", input.target().rangeRef());
                assertNull(input.before());
                assertNull(input.after());
                assertEquals(inline ? "开始🙂结束" : "请在文章指定位置生成正文。",
                        adapter.resolve(input.target(), BUDGET, context("alice", SCOPE)).block(WAIT).text());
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
            return Mono.just(new PreparedActionService.Preview("prepare-a", current.deadline(), active, prepareDigest,
                    List.of(), List.of(), 95, new com.arte.ainew.pojo.budget.Money(new java.math.BigDecimal("0.2"), java.util.Currency.getInstance("CNY"))));
        });
        var saved = new AtomicReference<AcceptedExecution>();
        var submissionCalls = new AtomicInteger();
        when(prepared.receipt(eq("prepare-a"), any())).thenAnswer(call -> Mono.justOrEmpty(saved.get()));
        when(prepared.submitPrepared(eq("prepare-a"), any(), any())).thenAnswer(call -> {
            Runnable check = call.getArgument(2);
            return Mono.defer(() -> {
                var accepted = transactions.required(() -> {
                    check.run();
                    submissionCalls.incrementAndGet();
                    return new AcceptedExecution("invocation-a", AcceptedExecution.Kind.INVOCATION, clock.instant());
                });
                saved.set(accepted);
                return Mono.error(new java.io.IOException("lost accepted response"));
            });
        });

        var preview = ai.prepareTask(actor, auth, request).block(WAIT);
        assertEquals("prepare-a", preview.preparation().prepareId());
        var changed = new ArticleAi.Submit(ARTICLE, null, null, task, "改变资料", selection,
                List.of(), cap, binding, "budget", 2048, options, 30).withPrepareId("prepare-a");
        assertEquals(ArticleErrorCode.IDEMPOTENCY_CONFLICT, assertThrows(ArticleFailure.class,
                () -> ai.submit(actor, auth, changed, "submit").block(WAIT)).code());
        var submitted = request.withPrepareId("prepare-a");
        assertThrows(RuntimeException.class, () -> ai.submit(actor, auth, submitted, "submit").block(WAIT));
        jdbc.update("UPDATE arte_article_ai_preparation SET expires_ms=0");
        assertEquals("invocation-a", ai.lookup(actor, auth, ARTICLE, "submit").block(WAIT).invocationId());
        assertEquals("invocation-a", ai.resume(actor, auth, ARTICLE, "submit").block(WAIT).invocationId());
        assertEquals(1, submissionCalls.get());
        verifyNoInteractions(oldActions);

        String excerpt = full ? document.json() : inline ? "开始🙂结束" : insertion ? "请在文章指定位置生成正文。" : "🙂";
        var ref = new SourceRef("citation", targetRef.get(), ContentDigests.sha256(excerpt));
        var user = new ChatMessage("input", ChatMessage.Role.USER, List.of(new ChatMessage.Text("目标")), List.of(), null);
        var gen = new GenerationRequest(List.of(user), options, List.of(), new GenerationRequest.TextOutput(), List.of(ref), action);
        ExecutionContext current = context("alice", SCOPE);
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
            var proposal = ai.proposal(actor, auth, ARTICLE, "invocation-a").block(WAIT);
            assertEquals(titles, proposal.titles());
            assertNull(proposal.text());
            var meta = new CommandMeta("adopt-title-v2", "trace-title");
            var noChoice = new ArticleAi.Apply(ARTICLE, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                    null, null, "editor-a", null, null);
            assertEquals(ArticleErrorCode.AI_PROPOSAL_NOT_READY, assertThrows(ArticleFailure.class,
                    () -> adoption.adopt(actor, auth, noChoice, meta).block(WAIT)).code());
            var pick = new ArticleAi.Apply(ARTICLE, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                    null, null, "editor-a", null, null, 1);
            var acceptedTitle = adoption.adopt(actor, auth, pick, meta).block(WAIT);
            var savedTitle = articles.revision(ARTICLE, 2).orElseThrow();
            assertEquals("第二候选", savedTitle.view().summary().title());
            assertEquals(document.digest(), savedTitle.digest());
            assertEquals(articles.revision(ARTICLE, 1).orElseThrow().view().metadata(), savedTitle.view().metadata());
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
            var proposal = ai.proposal(actor, auth, ARTICLE, "invocation-a").block(WAIT);
            assertEquals(outline ? "## 提纲标题\n- 要点" : "正式结果", proposal.text());
            var apply = new ArticleAi.Apply(ARTICLE, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                    null, null, "editor-a", null, null, null, placement);
            var adoptionMeta = new CommandMeta("adopt-writing-v2", "trace-writing");
            var acceptedWriting = adoption.adopt(actor, auth, apply, adoptionMeta).block(WAIT);
            assertEquals(acceptedWriting.operationId(), adoption.adopt(actor, auth, apply, adoptionMeta).block(WAIT).operationId());
            if (task == ArticleAi.Task.TRANSLATE) {
                var changedPlacement = new ArticleAi.Apply(ARTICLE, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                        null, null, "editor-a", null, null, null,
                        placement == ArticleAi.TranslationPlacement.REPLACE ? ArticleAi.TranslationPlacement.APPEND_INLINE : ArticleAi.TranslationPlacement.REPLACE);
                assertEquals(ArticleErrorCode.IDEMPOTENCY_CONFLICT, assertThrows(ArticleFailure.class,
                        () -> adoption.adopt(actor, auth, changedPlacement, adoptionMeta).block(WAIT)).code());
                assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class,
                        () -> adoption.adopt(actor, auth, apply, new CommandMeta("stale-translation", "trace")).block(WAIT)).code());
            }
            var savedWriting = articles.revision(ARTICLE, 2).orElseThrow();
            switch (task) {
                case OUTLINE -> assertTrue(savedWriting.view().document().canonicalJson().contains("\"type\":\"bulletList\""));
                case SUMMARIZE -> {
                    assertEquals("正式结果", savedWriting.view().metadata().summary());
                    assertEquals(document.digest(), savedWriting.digest());
                }
                case POLISH -> assertEquals("开始正式结果结束", savedWriting.plainText());
                case TRANSLATE -> {
                    switch (placement) {
                        case REPLACE -> assertEquals("开始正式结果结束", savedWriting.plainText());
                        case APPEND_INLINE -> assertEquals("开始🙂（正式结果）结束", savedWriting.plainText());
                        case INSERT_QUOTE -> {
                            assertTrue(savedWriting.plainText().startsWith("开始🙂结束"));
                            assertTrue(savedWriting.plainText().endsWith("正式结果"));
                            assertTrue(savedWriting.view().document().canonicalJson().contains("\"type\":\"blockquote\""));
                        }
                    }
                }
                case INLINE_COMPLETE -> assertEquals("开始🙂结束正式结果", savedWriting.plainText());
                case WRITE_AT_CURSOR -> {
                    assertTrue(savedWriting.plainText().startsWith("正式结果"));
                    assertTrue(savedWriting.plainText().endsWith("开始🙂结束"));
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
        var invalid = ai.proposal(actor, auth, ARTICLE, "invocation-a").block(WAIT);
        assertNull(invalid.text());
        assertEquals("说明\n原始输出", invalid.rawResult());
        var apply = new ArticleAi.Apply(ARTICLE, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                null, null, "editor-a", null, null);
        var meta = new CommandMeta("adopt-v2", "trace-adopt");
        assertEquals(ArticleErrorCode.AI_PROPOSAL_NOT_READY, assertThrows(ArticleFailure.class,
                () -> adoption.adopt(actor, auth, apply, meta).block(WAIT)).code());

        if (!manual) {
            when(prepared.result(eq("invocation-a"), any())).thenReturn(Mono.just(new PreparedActionService.Result("invocation-a",
                    action, WritingActionDefinition.OUTPUT_SCHEMA, resultDigest, List.of(ref),
                    PreparedActionService.Status.VALID, new PreparedActionService.WritingText("正式续写"), null)));
        }
        var confirmed = manual ? new ArticleAi.Apply(ARTICLE, "invocation-a", resultDigest, ArticleAi.Destination.EDITOR,
                "正式续写", null, "editor-a", null, null) : apply;
        var accepted = adoption.adopt(actor, auth, confirmed, meta).block(WAIT);
        assertEquals(manual ? "MANUAL_EXTRACTION" : "COPY_APPROVED", accepted.value().policy());
        assertEquals("开始🙂\n正式续写结束", articles.revision(ARTICLE, 2).orElseThrow().plainText());
        assertNotNull(accepted.value().continuation());
        var changedJson = articles.revision(ARTICLE, 2).orElseThrow().view().document().canonicalJson()
                .replace("结束", "结束和后续补充");
        writing.save(actor, new com.arte.article.contract.ArticleContracts.Save(new CommandMeta("manual-v2", "trace-save"), SCOPE,
                ARTICLE.articleId(), accepted.value().articleVersion(), com.arte.article.contract.ArticleContracts.SaveReason.MANUAL_SAVE,
                "文章", new DocumentInput("article-tiptap-v1", changedJson)));
        var undo = new ArticleAi.Undo(ARTICLE, meta.operationKey(), "editor-a");
        var reversed = adoption.undo(actor, undo).block(WAIT);
        assertEquals("开始🙂结束和后续补充", articles.revision(ARTICLE, 4).orElseThrow().plainText());
        assertEquals(reversed.operationId(), adoption.undo(actor, undo).block(WAIT).operationId());
    }

    @Test
    void collectionSourceUsesFixedRevisionAndRechecksCurrentCollectionRead() {
        var alice = context("alice", SCOPE);
        var source = reference("article-a", null, "@collection:collection-a:7", document.digest());
        assertEquals(document.json(), adapter.resolve(source, BUDGET, alice).block(WAIT).text());
        collectionRead = false;
        assertThrows(AccessDeniedException.class, () -> adapter.authorize(List.of(source),
                ResourceContextAdapter.Purpose.REPLAY, alice).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> adapter.authorize(List.of(source),
                ResourceContextAdapter.Purpose.EXTERNAL_SEND, alice).block(WAIT));
    }

    @Test
    void previewsAndAppliesTreePlanExactlyOnceThroughWriting() {
        Clock clock = Clock.systemUTC();
        var actor = new TrustedActor(new Principal("alice", PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE), clock.instant());
        var commandReceipts = commandReceipts(new AtomicBoolean(false));
        var ids = (com.arte.core.spi.platform.PlatformIdGenerator) () -> UUID.randomUUID().toString();
        var writing = new ArticleWritingService(articles, codec, null, authorization, guard, interfaceMock(ResourceRegistrationService.class),
                transactions, identities, commandReceipts, interfaceMock(JdbcOutboxStore.class), interfaceMock(AuditSink.class), ids, clock);
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        var knowledge = new ArticleKnowledgeService(articles, adapter, writing, codec, authorization, guard, transactions,
                new DefaultCommandExecutor(transactions, new CurrentPrincipalResolver(identities), commandReceipts, ids, clock),
                beans.getBeanProvider(ArticleSearchService.class), beans.getBeanProvider(ArticleCollectionService.class));
        var raw = tools.jackson.databind.json.JsonMapper.builder().build();
        String anchor = ContentDigests.sha256(raw.writeValueAsString(raw.readTree(document.json()).path("content").get(0)));
        var edit = new ArticleEditPlan.Edit("insert-a", ArticleEditPlan.Operation.INSERT_AFTER, "paragraph-a", null, anchor,
                ArticleEditPlan.Format.MARKDOWN, "## 建议", null);
        var plan = new ArticleEditPlan(ARTICLE, new ArticleAi.Base(1, 1, null, null), document.digest(), "article-tiptap-v1", null, List.of(edit));
        var preview = knowledge.preview(actor, plan);
        assertEquals(preview, knowledge.preview(actor, plan));
        assertEquals(1, writing.get(actor, ARTICLE).article().revisionNo());
        assertEquals(ArticleErrorCode.SOURCE_CHANGED, assertThrows(ArticleFailure.class, () -> knowledge.apply(actor, plan,
                "0".repeat(64), new CommandMeta("wrong-confirmation", "trace"))).code());
        var meta = new CommandMeta("confirm-tree", "trace");
        var receipt = knowledge.apply(actor, plan, preview.confirmationDigest(), meta);
        assertEquals(2, receipt.value().revisionNo());
        assertEquals(preview.candidateDigest(), receipt.value().contentDigest());
        assertEquals(receipt.operationId(), knowledge.apply(actor, plan, preview.confirmationDigest(), meta).operationId());
        assertEquals(receipt.operationId(), writing.receipt(actor, SCOPE, ArticleEditPlan.COMMAND, meta.operationKey()).operationId());
        assertEquals(2, writing.get(actor, ARTICLE).article().revisionNo());
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                knowledge.apply(actor, plan, preview.confirmationDigest(), new CommandMeta("another-key", "trace"))).code());
    }

    private CommandReceiptStore commandReceipts(AtomicBoolean failure) {
        jdbc.execute("CREATE TABLE ac6_receipt(id VARCHAR(64) PRIMARY KEY, payload CLOB)");
        var mapper = new PlatformJson();
        var receipts = interfaceMock(CommandReceiptStore.class);
        when(receipts.find(any())).thenAnswer(call -> findReceipt(call.getArgument(0), mapper));
        when(receipts.findCurrent(any())).thenAnswer(call -> findReceipt(call.getArgument(0), mapper));
        when(receipts.insertIfAbsent(any())).thenAnswer(call -> {
            StoredCommandReceipt stored = call.getArgument(0);
            if (failure.get() && ArticleAiAdoptionService.COMMAND.equals(stored.identity().commandType())) {
                return false;
            }
            return jdbc.update("INSERT INTO ac6_receipt VALUES (?,?)", ContentDigests.sha256(mapper.write(stored.identity())),
                    mapper.write(stored)) == 1;
        });
        return receipts;
    }

    private Optional<StoredCommandReceipt> findReceipt(CommandIdentity identity, PlatformJson mapper) {
        return jdbc.queryForList("SELECT payload FROM ac6_receipt WHERE id=?", String.class, ContentDigests.sha256(mapper.write(identity)))
                .stream().findFirst().map(mapper::receipt);
    }

    private void create(Target target, String author, ArticleDocumentCodec.Document content) {
        articles.create(target, "测试文章", author, null, Instant.now());
        articles.addRevision(target, 1, "测试文章", new Metadata(null, null, null), author, "CREATE", null, content, Instant.now());
    }

    private AccessDecision decision(AccessRequest request) {
        boolean allowed = (!request.action().equals(ARTICLE_READ) || read)
                && (!request.action().equals(ARTICLE_READ) || !request.resource().resourceId().equals("canvas-reference") || canvasSourceRead)
                && (!request.action().equals(ARTICLE_EGRESS) || egress)
                && (!request.action().equals(COLLECTION_READ) || collectionRead);
        return new AccessDecision(allowed, allowed ? AccessReasonEnum.ALLOWED : AccessReasonEnum.POLICY_DENIED,
                allowed ? new AuthorizationVersions(1, 1L, 1, 1, 1L, 1L, 1L, 1L) : null, Instant.now());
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
