package com.arte.app.platform.article;

import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.connection.SingleConnectionFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class R2dbcArticleRevisionBindingsTest {
    private static final Target TARGET = new Target(new Scope("tenant", "space"), "article");
    private static final Metadata META = new Metadata(null, null, null, null);
    private static final Duration WAIT = Duration.ofSeconds(10);
    private final AtomicInteger statements = new AtomicInteger();
    private final R2dbcArticleWriteAccess access = mock(R2dbcArticleWriteAccess.class);
    private SingleConnectionFactory factory;
    private DatabaseClient db;
    private TransactionalOperator tx;
    private R2dbcArticleRevisionBindings bindings;

    @BeforeEach
    void setup() {
        String url = System.getenv("ARTE_R2_TEST_R2DBC_URL");
        var options = ConnectionFactoryOptions.parse(url == null ? "r2dbc:h2:mem:///" + UUID.randomUUID() : url);
        if (url != null) {
            assertTrue(List.of("127.0.0.1", "localhost").contains(options.getRequiredValue(ConnectionFactoryOptions.HOST)));
            assertNotEquals(3306, options.getRequiredValue(ConnectionFactoryOptions.PORT));
            options = options.mutate().option(ConnectionFactoryOptions.USER, System.getenv("ARTE_R2_TEST_MYSQL_USER"))
                    .option(ConnectionFactoryOptions.PASSWORD, System.getenv("ARTE_R2_TEST_MYSQL_PASSWORD")).build();
        }
        var source = ConnectionFactories.get(options);
        factory = new SingleConnectionFactory(Mono.from(source.create()).block(WAIT), source.getMetadata(), true);
        db = DatabaseClient.builder().connectionFactory(factory).executeFunction(statement -> {
            statements.incrementAndGet();
            return statement.execute();
        }).build();
        tx = TransactionalOperator.create(new R2dbcTransactionManager(factory));
        bindings = new R2dbcArticleRevisionBindings(db, access, true);
        sql("""
                CREATE TEMPORARY TABLE arte_article_attachment (
                    id varchar(64) PRIMARY KEY, tenant_id varchar(64), workspace_id varchar(64),
                    media_type varchar(80), state varchar(16), version bigint, owner_id varchar(64))
                """);
        sql("""
                CREATE TEMPORARY TABLE arte_article_attachment_link (
                    tenant_id varchar(64), workspace_id varchar(64), article_id varchar(64), attachment_id varchar(64),
                    reference_kind varchar(16), reference_id varchar(64), reference_version bigint, node_id varchar(64),
                    PRIMARY KEY (article_id, reference_kind, reference_id, reference_version, node_id))
                """);
    }

    @AfterEach
    void close() {
        if (factory != null) factory.destroy();
    }

    @ParameterizedTest
    @CsvSource({"220,3", "512,5"})
    void batchesInheritedAttachments(int size, int expected) {
        seed(size);
        statements.set(0);
        save(document(size), 2, 1);
        assertEquals(expected, statements.get());
        assertEquals(size, count(2));
        assertEquals(size, count(1));
        verifyNoInteractions(access);
    }

    @Test
    void draftZeroAndFormalAreInheritedButNewRepeatedImagesNeedOnePermissionAndTwoLinks() {
        seed(3);
        sql("UPDATE arte_article_attachment_link SET reference_kind='DRAFT', reference_id='draft', reference_version=0 WHERE attachment_id='a1'");
        sql("UPDATE arte_article_attachment_link SET reference_version=9 WHERE attachment_id='a2'");
        when(access.requireAttachment(any(), eq(TARGET), any(), any())).thenReturn(Mono.empty());
        var doc = document(image(0, 0), image(1, 1), image(2, 2), image(2, 3));
        tx.transactional(bindings.bindDraft(null, null, TARGET, doc, "draft", 1, 1, 0L)).block(WAIT);
        verify(access).requireAttachment(any(), eq(TARGET), any(), argThat(d -> d.resource().resourceId().equals("a2")));
        assertEquals(4L, db.sql("SELECT COUNT(*) FROM arte_article_attachment_link WHERE reference_kind='DRAFT' AND reference_version=1")
                .mapValue(Long.class).one().block(WAIT));
    }

    @Test
    void restoresOnlySelectedRevisionAndKeepsCoverAuthorizationSeparate() {
        seed(2);
        sql("UPDATE arte_article_attachment_link SET reference_kind='COVER', node_id='cover' WHERE attachment_id='a1'");
        var cover = new Metadata(null, null, null, "a1");
        tx.transactional(bindings.bind(null, null, TARGET, document(1), cover, 8, 1, null)).block(WAIT);
        assertEquals(2, count(8));
        verifyNoInteractions(access);
        when(access.requireAttachment(any(), any(), any(), any())).thenReturn(Mono.error(new ArticleFailure(NOT_FOUND)));
        assertThrows(ArticleFailure.class, () -> save(document(2), 9, 8));
        assertEquals(0, count(9));
    }

    @Test
    void commitCanInheritFromSpecifiedDraftAndCopyCannotReuseFormalBodyPermissions() {
        seed(2);
        sql("UPDATE arte_article_attachment_link SET reference_kind='DRAFT', reference_id='draft', reference_version=0 WHERE attachment_id='a1'");
        var draft = new DraftReceipt("article", "draft", 0, 1, 1, "EDITING");
        tx.transactional(bindings.bind(null, null, TARGET, document(2), META, 2, 1, draft)).block(WAIT);
        assertEquals(2, count(2));
        verifyNoInteractions(access);
        var copy = new Target(TARGET.scope(), "copy");
        when(access.requireAttachment(any(), eq(copy), any(), any())).thenReturn(Mono.error(new ArticleFailure(NOT_FOUND)));
        assertThrows(ArticleFailure.class, () -> tx.transactional(bindings.bindCopy(null, null, copy,
                document(2), META, TARGET, 2)).block(WAIT));
    }

    @Test
    void cannotInheritFromUnrelatedRevisionOrWorkspace() {
        seed(2);
        when(access.requireAttachment(any(), any(), any(), any())).thenReturn(Mono.error(new ArticleFailure(NOT_FOUND)));
        assertThrows(ArticleFailure.class, () -> save(document(2), 4, 3));
        assertEquals(0, count(4));
        sql("UPDATE arte_article_attachment SET workspace_id='other' WHERE id='a1'");
        assertEquals(NOT_FOUND, assertThrows(ArticleFailure.class, () -> save(document(2), 2, 1)).code());
    }

    @Test
    void checksEachNodeAndKeepsOriginalErrorPath() {
        seed(2);
        var doc = document(image(0, 0), image(1, 1), image(0, 2).replace("image", "audio"));
        assertEquals(List.of(3), assertThrows(ArticleFailure.class, () -> save(doc, 2, 1)).documentIssue().path());
        sql("UPDATE arte_article_attachment SET state='RETIRED' WHERE id='a1'");
        assertEquals(List.of(2), assertThrows(ArticleFailure.class, () -> save(document(2), 2, 1)).documentIssue().path());
        assertEquals(0, count(2));
    }

    @Test
    void rollsBackFirstBatchIfSecondContainsDuplicateNode() {
        seed(257);
        // a99 按 ID 排序后在第二批，故意复用第一批 a0 的节点 ID。
        var doc = document(IntStream.range(0, 257).mapToObj(i -> image(i, i == 99 ? 0 : i)).toArray(String[]::new));
        assertThrows(DataIntegrityViolationException.class, () -> save(doc, 2, 1));
        assertEquals(0, count(2));
    }

    private void save(Document doc, long revision, long inherited) {
        tx.transactional(bindings.bind(null, null, TARGET, doc, META, revision, inherited, null)).block(WAIT);
    }

    private long count(long version) {
        return db.sql("SELECT COUNT(*) FROM arte_article_attachment_link WHERE reference_version=:v")
                .bind("v", version).mapValue(Long.class).one().block(WAIT);
    }

    private void seed(int size) {
        sql("INSERT INTO arte_article_attachment VALUES " + IntStream.range(0, size)
                .mapToObj(i -> "('a" + i + "','tenant','space','image/png','READY',1,'owner')").collect(Collectors.joining(",")));
        sql("""
                INSERT INTO arte_article_attachment_link
                SELECT tenant_id,workspace_id,'article',id,'REVISION','article',1,id FROM arte_article_attachment
                """);
    }

    private void sql(String sql) {
        db.sql(sql).then().block(WAIT);
    }

    private static Document document(int size) {
        return document(IntStream.range(0, size).mapToObj(i -> image(i, i)).toArray(String[]::new));
    }

    private static Document document(String... nodes) {
        return new Document("{\"type\":\"doc\",\"content\":[" + String.join(",", nodes) + "]}", "", "");
    }

    private static String image(int id, int node) {
        return """
                {"type":"image","attrs":{"attachmentId":"a%d","nodeId":"node%d"}}""".formatted(id, node);
    }
}
