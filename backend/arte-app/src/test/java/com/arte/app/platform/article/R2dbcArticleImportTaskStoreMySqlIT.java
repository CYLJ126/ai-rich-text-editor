package com.arte.app.platform.article;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcPublicTransactionRunner;
import com.arte.article.contract.ArticleCollaboration.ImportBatch;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static com.arte.app.platform.article.ArticleImportTask.*;
import static com.arte.article.contract.ArticleErrorCode.MARKDOWN_IMPORT_TASK_CONFLICT;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 在隔离的 MySQL 中验证导入任务租约、提交状态和临时文件延迟复查。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 18:39 ✾
 */
class R2dbcArticleImportTaskStoreMySqlIT {
    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final String HASH = "a".repeat(64);

    @Test
    void persistsLeasesAndCommitAndRechecksUnsealedCleanup() {
        String url = System.getenv("ARTE_R2_TEST_R2DBC_URL");
        assumeTrue(url != null, "Requires isolated MySQL");
        ConnectionFactoryOptions base = ConnectionFactoryOptions.parse(url);
        assumeTrue(List.of("localhost", "127.0.0.1").contains(base.getRequiredValue(ConnectionFactoryOptions.HOST).toString())
                && (int) base.getRequiredValue(ConnectionFactoryOptions.PORT) != 3306, "Use an isolated loopback MySQL port");
        ConnectionFactory factory = ConnectionFactories.get(base.mutate()
                .option(ConnectionFactoryOptions.USER, System.getenv("ARTE_R2_TEST_MYSQL_USER"))
                .option(ConnectionFactoryOptions.PASSWORD, System.getenv("ARTE_R2_TEST_MYSQL_PASSWORD")).build());
        DatabaseClient db = DatabaseClient.create(factory);
        R2dbcPublicTransactionRunner tx = new R2dbcPublicTransactionRunner(new R2dbcTransactionManager(factory), 15);
        R2dbcArticleImportTaskStore first = new R2dbcArticleImportTaskStore(db, tx, new PlatformJson());
        R2dbcArticleImportTaskStore other = new R2dbcArticleImportTaskStore(db, tx, new PlatformJson());
        String unique = UUID.randomUUID().toString();
        Create request = new Create(new Scope(unique, unique), null, "notes.zip", 42);

        Row waiting = first.insert(unique, request, HASH, HASH).block(WAIT);
        try {
            Row upload = first.startUpload(waiting).block(WAIT);
            Artifact source = first.reserve(upload, Kind.SOURCE, 42, HASH).block(WAIT);
            first.registerUpload(upload, source, "remote-session").block(WAIT);
            db.sql("""
                    UPDATE arte_article_import_task SET lease_until=UTC_TIMESTAMP(6) - INTERVAL 1 SECOND
                    WHERE id=:id
                    """).bind("id", waiting.id()).then().block(WAIT);
            Row recovered = other.claimInterruptedUpload().block(WAIT);
            assertEquals(waiting.id(), recovered.id());
            assertTrue(recovered.epoch() > upload.epoch());
            ArticleFailure stale = assertThrows(ArticleFailure.class, () -> first.publishSource(upload, source).block(WAIT));
            assertEquals(MARKDOWN_IMPORT_TASK_CONFLICT, stale.code());
            other.publishSource(recovered, source).block(WAIT);
            Row scan = first.claimWork().block(WAIT);
            assertNull(other.claimWork().block(WAIT));
            Artifact plan = sealed(first, scan, Kind.PLAN);
            Artifact review = sealed(first, scan, Kind.REVIEW);
            first.publishPreview(scan, plan, review, new Preview(1, HASH, 1, 0, 0, 0, 0, false, List.of(Mode.STANDARD))).block(WAIT);
            other.confirm(other.byId(waiting.id(), false).block(WAIT), Mode.STANDARD, 0).block(WAIT);
            Row imports = other.claimWork().block(WAIT);
            // 留下一个尚未封存的已登记对象，验证它经过两轮确认才会被清除。
            Artifact unfinished = other.reserve(imports, Kind.REVIEW, 42, HASH).block(WAIT);
            other.registerUpload(imports, unfinished, "second-session").block(WAIT);
            Row committing = other.committing(imports).block(WAIT);
            tx.required(() -> other.lockLease(committing).then(other.succeeded(committing, new ImportBatch(List.of())))).block(WAIT);
            assertEquals(State.SUCCEEDED, first.byId(waiting.id(), false).block(WAIT).state());

            Row cleanup = first.claimCleanup().block(WAIT);
            assertEquals(3, first.deletable(cleanup).count().block(WAIT));
            first.deletable(cleanup).concatMap(first::deleted).then().block(WAIT);
            db.sql("""
                    UPDATE arte_article_import_artifact SET write_until=UTC_TIMESTAMP(6) - INTERVAL 2 MINUTE
                    WHERE id=:id
                    """).bind("id", unfinished.id()).then().block(WAIT);
            Artifact deletion = first.deletable(cleanup).single().block(WAIT);
            assertEquals(unfinished.id(), deletion.id());
            first.verifyDeletionLater(deletion).block(WAIT);
            assertEquals(0, first.deletable(cleanup).count().block(WAIT));
            db.sql("""
                    UPDATE arte_article_import_artifact SET delete_check_at=UTC_TIMESTAMP(6) - INTERVAL 1 SECOND
                    WHERE id=:id
                    """).bind("id", unfinished.id()).then().block(WAIT);
            Artifact verification = other.deletable(cleanup).single().block(WAIT);
            assertEquals(ArtifactState.VERIFY, verification.state());
            other.deleted(verification).then(first.finishCleanup(cleanup, false)).block(WAIT);
            assertEquals("CLEANED", db.sql("SELECT cleanup_state FROM arte_article_import_task WHERE id=:id")
                    .bind("id", waiting.id()).mapValue(String.class).one().block(WAIT));
        } finally {
            db.sql("DELETE FROM arte_article_import_task WHERE id=:id").bind("id", waiting.id()).then().block(WAIT);
        }
    }

    private static Artifact sealed(R2dbcArticleImportTaskStore store, Row row, Kind kind) {
        Artifact file = store.reserve(row, kind, 42, HASH).block(WAIT);
        return store.registerUpload(row, file, "session-" + kind).flatMap(upload -> store.seal(upload).thenReturn(upload)).block(WAIT);
    }
}
