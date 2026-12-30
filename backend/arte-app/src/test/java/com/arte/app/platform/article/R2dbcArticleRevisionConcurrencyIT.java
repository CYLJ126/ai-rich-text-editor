package com.arte.app.platform.article;

import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletionException;

import static com.arte.article.contract.ArticleErrorCode.INVALID_DOCUMENT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅使用本机一次性空库。真实 InnoDB 外键、索引和独立事务，第三条连接确认发生锁等待。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ARTE_R2_TEST_R2DBC_URL", matches = "r2dbc:mysql://127[.]0[.]0[.]1:[0-9]+/arte_revision_it")
class R2dbcArticleRevisionConcurrencyIT {
    private static final Scope SPACE = new Scope("tenant", "space");
    private static final Duration WAIT = Duration.ofSeconds(10);
    private DatabaseClient db;
    private TransactionalOperator tx;
    private R2dbcArticleRevisionBindings bindings;
    private R2dbcArticleAttachmentWriteStore store;

    @BeforeAll
    void setup() throws Exception {
        var options = ConnectionFactoryOptions.parse(System.getenv("ARTE_R2_TEST_R2DBC_URL"));
        assertNotEquals(3306, options.getRequiredValue(ConnectionFactoryOptions.PORT));
        var factory = ConnectionFactories.get(options.mutate()
                .option(ConnectionFactoryOptions.USER, System.getenv("ARTE_R2_TEST_MYSQL_USER"))
                .option(ConnectionFactoryOptions.PASSWORD, System.getenv("ARTE_R2_TEST_MYSQL_PASSWORD")).build());
        db = DatabaseClient.create(factory);
        tx = TransactionalOperator.create(new R2dbcTransactionManager(factory));
        var access = mock(R2dbcArticleWriteAccess.class);
        when(access.requireAttachment(any(), any(), any(), any())).thenReturn(Mono.empty());
        bindings = new R2dbcArticleRevisionBindings(db, access, true);
        store = new R2dbcArticleAttachmentWriteStore(db);
        sql("""
                CREATE TABLE arte_article_document (tenant_id varchar(256), workspace_id varchar(256),
                    id varchar(64) character set ascii collate ascii_bin, PRIMARY KEY (tenant_id, workspace_id, id))
                ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
                """);
        var ddl = Files.readString(Path.of("../arte-article/scripts/arte-article-ac3-ddl-mysql.sql"));
        for (var table : List.of("arte_article_attachment", "arte_article_attachment_link")) {
            int start = ddl.indexOf("create table if not exists " + table + "\n");
            sql(ddl.substring(start, ddl.indexOf(';', start)));
        }
        sql("INSERT INTO arte_article_document VALUES ('tenant','space','one'),('tenant','space','two')");
        for (var id : List.of("a", "b", "c", "d", "e")) {
            db.sql("""
                    INSERT INTO arte_article_attachment
                    (id,tenant_id,workspace_id,owner_id,file_name,media_type,byte_size,digest,state,version,expires_at,created_at)
                    VALUES (:id,'tenant','space','owner','file.png','image/png',1,'digest','READY',1,'2020-01-01','2020-01-01')
                    """).bind("id", id).then().block(WAIT);
        }
    }

    @Test
    void oppositeBodyAndCoverUseSameLockOrder() {
        // 仅锁 a。第二个事务正文用 b、封面用 a，应先等待 a，不能抢占 b。
        var lock = db.sql("SELECT id FROM arte_article_attachment WHERE id='a' FOR UPDATE").mapValue(String.class).one();
        race(lock.then(), save("two", 1, "b", "a"), save("one", 1, "a", "b"));
        assertEquals(4, count(1));
    }

    @Test
    void twoArticlesShareSameAttachment() {
        race(save("one", 2, "c", null), save("two", 2, "c", null), Mono.empty());
        assertEquals(2, count(2));
    }

    @Test
    void saveWinsAndCleanupRechecksLinks() {
        race(save("one", 3, "d", null), cleanup("d"), Mono.empty());
        assertEquals(1, count(3));
        assertEquals("READY", state("d"));
    }

    @Test
    void cleanupWinsAndSaveRejectsRetiredImage() {
        var failure = assertThrows(CompletionException.class, () ->
                race(cleanup("e"), save("one", 4, "e", null), Mono.empty()));
        assertEquals(INVALID_DOCUMENT, assertInstanceOf(ArticleFailure.class, failure.getCause()).code());
        assertEquals(0, count(4));
        assertEquals("RETIRED", state("e"));
    }

    @Test
    void removing511ReferencesDoesNotNeedTheDeletedNodeLock() {
        sql("""
                INSERT INTO arte_article_attachment_link
                WITH RECURSIVE nodes AS (SELECT 1 AS n UNION ALL SELECT n+1 FROM nodes WHERE n<512)
                SELECT 'tenant','space','one',IF(n=1,'a','b'),'REVISION','one',5,CONCAT('old',n) FROM nodes
                """);
        var doc = new Document("""
                {"type":"doc","content":[{"type":"image","attrs":{"attachmentId":"a","nodeId":"kept"}}]}
                """, "", "");
        var save = bindings.bind(null, null, new Target(SPACE, "one"), doc, new Metadata(null, null, null, null), 6, 5, null);
        var held = Sinks.<Void>one();
        var resume = Sinks.<Void>one();
        var writer = tx.transactional(save.then(Mono.defer(() -> {
            held.tryEmitEmpty();
            return resume.asMono();
        }))).timeout(WAIT).toFuture();
        try {
            held.asMono().block(WAIT);
            var removed = db.sql("""
                    SELECT attachment_id FROM arte_article_attachment_link WHERE article_id='one'
                    AND reference_kind='REVISION' AND reference_id='one' AND reference_version=5 AND node_id='old512'
                    FOR UPDATE NOWAIT
                    """).mapValue(String.class).one();
            assertEquals("b", tx.transactional(removed).block(WAIT));
        } finally {
            resume.tryEmitEmpty();
            writer.join();
        }
        assertEquals(512, count(5));
        assertEquals(1, count(6));
    }

    private void race(Mono<Void> acquire, Mono<Void> other, Mono<Void> finish) {
        var held = Sinks.<Void>one();
        var resume = Sinks.<Void>one();
        var first = tx.transactional(acquire.then(Mono.defer(() -> {
            held.tryEmitEmpty();
            return resume.asMono();
        })).then(finish)).timeout(WAIT).toFuture();
        held.asMono().block(WAIT);
        var second = tx.transactional(other).timeout(WAIT).toFuture();
        try {
            db.sql("""
                    SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                    JOIN performance_schema.data_locks l ON w.REQUESTING_ENGINE_LOCK_ID=l.ENGINE_LOCK_ID
                    WHERE l.OBJECT_SCHEMA=DATABASE() AND l.OBJECT_NAME='arte_article_attachment'
                    """).mapValue(Long.class).one().filter(n -> n > 0)
                    .repeatWhenEmpty(repeats -> repeats.delayElements(Duration.ofMillis(20))).block(Duration.ofSeconds(5));
        } finally {
            resume.tryEmitEmpty();
        }
        first.join();
        second.join();
    }

    private Mono<Void> cleanup(String id) {
        var target = new Target(SPACE, id);
        var now = Instant.now();
        return store.lockExpired(target, now).flatMap(version -> store.referenced(target).flatMap(used ->
                used ? Mono.empty() : store.retire(target, "cleanup", version, now)));
    }

    private Mono<Void> save(String article, long revision, String id, String cover) {
        var doc = new Document("""
                {"type":"doc","content":[{"type":"image","attrs":{"attachmentId":"%s","nodeId":"node"}}]}
                """.formatted(id), "", "");
        return bindings.bind(null, null, new Target(SPACE, article), doc, new Metadata(null, null, null, cover), revision, 0, null);
    }

    private long count(long version) {
        return db.sql("SELECT COUNT(*) FROM arte_article_attachment_link WHERE reference_version=:v")
                .bind("v", version).mapValue(Long.class).one().block(WAIT);
    }

    private String state(String id) {
        return db.sql("SELECT state FROM arte_article_attachment WHERE id=:id").bind("id", id).mapValue(String.class).one().block(WAIT);
    }

    private void sql(String sql) {
        db.sql(sql).then().block(WAIT);
    }
}
