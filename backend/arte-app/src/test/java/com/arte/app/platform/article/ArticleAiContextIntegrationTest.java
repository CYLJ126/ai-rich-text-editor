package com.arte.app.platform.article;

import com.arte.ainew.common.execution.ExecutionAuthorization;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionPrincipal;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.spi.adapter.ResourceContextAdapter;
import com.arte.ainew.spi.adapter.ResourceRetrievalProvider;
import com.arte.app.platform.persistence.JdbcPublicTransactionRunner;
import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleAiRetrievalProvider;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleSearchService;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.article.infrastructure.ArticleSearchStore;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.platform.AuthorizationVersions;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.IdentityProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EGRESS;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
    private JdbcTemplate jdbc;
    private ArticleDocumentCodec.Document document;
    private boolean egress = true;
    private boolean read = true;

    @BeforeEach
    void setup() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        String schema = Files.readString(Path.of("../arte-article/scripts/arte-article-ac0-ddl-mysql.sql"))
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
        var identities = mock(IdentityProvider.class);
        when(identities.findBySubjectId(any())).thenAnswer(call -> Optional.of(
                new Principal(call.getArgument(0), PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE)));
        var authorization = mock(AuthorizationService.class);
        when(authorization.batchCheck(any(), anyList())).thenAnswer(call -> {
            List<AccessRequest> requests = call.getArgument(1);
            return requests.stream().map(this::decision).toList();
        });
        WorkspaceWriteGuard guard = new WorkspaceWriteGuard() {
            @Override
            public <T> T inCurrentTransaction(TrustedActor actor, List<AccessRequest> requests, Supplier<T> work) {
                transactions.requireWritable();
                if (requests.stream().map(ArticleAiContextIntegrationTest.this::decision).anyMatch(value -> !value.allowed())) {
                    throw new AccessDeniedException("test denial");
                }
                return work.get();
            }
        };
        adapter = new ArticleAiContextAdapter(articles, authorization, guard, identities, transactions, Clock.systemUTC());
        retrieval = new ArticleAiRetrievalProvider(new ArticleSearchService(articles, null, null, notices, authorization,
                transactions, null), adapter);
        var codec = new ArticleDocumentCodec(ArticleContentLimits.defaults());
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

    private void create(Target target, String author, ArticleDocumentCodec.Document content) {
        articles.create(target, "测试文章", author, null, Instant.now());
        articles.addRevision(target, 1, "测试文章", new Metadata(null, null, null), author, "CREATE", null, content, Instant.now());
    }

    private AccessDecision decision(AccessRequest request) {
        boolean allowed = request.action().equals(ARTICLE_READ) ? read : request.action().equals(ARTICLE_EGRESS) && egress;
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
