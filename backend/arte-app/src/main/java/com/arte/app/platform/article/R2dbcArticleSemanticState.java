package com.arte.app.platform.article;

import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.application.ArticleSemanticProjection.ReactiveState;
import com.arte.article.application.ArticleSemanticProjection.WorkRevision;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleSemanticStore.Cleanup;
import com.arte.article.infrastructure.ArticleSemanticStore.Work;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static com.arte.article.infrastructure.ArticleSemanticStore.MAX_ATTEMPTS;

/**
 * 文章语义工作的 R2DBC 租约、版本发布及旧代次清理记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 10:57 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.platform.workspace.enabled", "arte.article.writing.enabled", "arte.article.organization.enabled",
        "arte.article.collaboration.enabled", "arte.article.search.enabled", "arte.article.search.elasticsearch.enabled"}, havingValue = "true")
public final class R2dbcArticleSemanticState implements ReactiveState {
    private static final String TARGET = " tenant_id = :tenant AND workspace_id = :space AND article_id = :id ";
    private static final String LEASE = """
            AND source_version = :version AND fencing = :fence AND state = 'RUNNING' AND lease_until > :now
            """;

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;

    public R2dbcArticleSemanticState(DatabaseClient database, PublicTransactionRunner transactions) {
        this.database = database;
        this.transactions = transactions;
    }

    @Override
    public Mono<List<Work>> due(Instant now) {
        return transactions.required(() -> database.sql("""
                UPDATE arte_article_semantic_work SET state = 'FAILED', lease_until = NULL
                WHERE state = 'RUNNING' AND lease_until <= :now AND attempts >= :max
                """).bind("now", now).bind("max", MAX_ATTEMPTS).then()
                .thenMany(database.sql("""
                        SELECT tenant_id, workspace_id, article_id, source_version, fencing, attempts FROM arte_article_semantic_work
                        WHERE (state = 'PENDING' AND run_at <= :now) OR (state = 'RUNNING' AND lease_until <= :now)
                        ORDER BY run_at, article_id LIMIT 4
                        """).bind("now", now).map((row, metadata) -> new Work(target(row), row.get("source_version", Long.class),
                        row.get("fencing", Long.class), row.get("attempts", Integer.class))).all()).collectList());
    }

    @Override
    public Mono<Work> claim(Work work, Instant now) {
        return transactions.required(() -> workSql(work, """
                UPDATE arte_article_semantic_work SET state = 'RUNNING', lease_until = :lease, attempts = attempts + 1, fencing = fencing + 1
                WHERE
                """ + TARGET + """
                AND source_version = :version AND fencing = :fence AND attempts < :max
                  AND ((state = 'PENDING' AND run_at <= :now) OR (state = 'RUNNING' AND lease_until <= :now))
                """).bind("lease", now.plusSeconds(120)).bind("max", MAX_ATTEMPTS).bind("now", now)
                .fetch().rowsUpdated().filter(changed -> changed == 1)
                .map(changed -> new Work(work.target(), work.version(), work.fence() + 1, work.attempts() + 1)));
    }

    @Override
    public Mono<WorkRevision> revision(Work work) {
        var target = work.target();
        return transactions.readOnly(() -> targetSql(target, """
                SELECT d.state, d.version, d.current_revision, w.state AS workspace_state FROM arte_article_document d
                LEFT JOIN arte_platform_workspace w ON w.tenant_id = d.tenant_id AND w.id = d.workspace_id
                WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :id
                """).map((row, metadata) -> new ArticleHead(row.get("state", String.class), row.get("version", Long.class),
                row.get("current_revision", Long.class), row.get("workspace_state", Integer.class))).one().flatMap(head -> {
            if (head.version() < work.version()) return Mono.error(new IllegalStateException("Article version is unavailable"));
            boolean readable = WorkspaceStateEnum.ACTIVE.getValue().equals(head.workspace())
                    || WorkspaceStateEnum.ARCHIVED.getValue().equals(head.workspace());
            if (!readable || !"ACTIVE".equals(head.state())) return Mono.empty();
            return targetSql(target, """
                    SELECT canonical_json, content_digest, plain_text FROM arte_article_revision WHERE
                    """ + TARGET + " AND revision_no = :revision").bind("revision", head.revision()).map((row, metadata) ->
                    new WorkRevision(head.revision(), new Document(row.get("canonical_json", String.class),
                            row.get("content_digest", String.class), row.get("plain_text", String.class))))
                    .one().switchIfEmpty(Mono.error(() -> new IllegalStateException("Article revision is unavailable")));
        }));
    }

    @Override
    public Mono<Boolean> renew(Work work, Instant now) {
        return transactions.required(() -> workSql(work, "UPDATE arte_article_semantic_work SET lease_until = :lease WHERE"
                + TARGET + LEASE).bind("lease", now.plusSeconds(120)).bind("now", now)
                .fetch().rowsUpdated().map(changed -> changed == 1));
    }

    @Override
    public Mono<Boolean> publish(Work work, String model, Instant now, boolean textOnly) {
        String completion = textOnly ? "" : ", state = 'DONE', lease_until = NULL";
        return transactions.required(() -> workSql(work, """
                UPDATE arte_article_semantic_work SET applied_model = :model, applied_version = source_version,
                    applied_fence = fencing, cleanup_pending = 1
                """ + completion + " WHERE" + TARGET + LEASE).bind("model", model).bind("now", now)
                .fetch().rowsUpdated().map(changed -> changed == 1));
    }

    @Override
    public Mono<Void> retry(Work work, Instant now) {
        return transactions.required(() -> workSql(work, """
                UPDATE arte_article_semantic_work SET state = :state, lease_until = NULL, run_at = :run WHERE
                """ + TARGET + LEASE).bind("state", work.attempts() >= MAX_ATTEMPTS ? "FAILED" : "PENDING")
                .bind("run", now.plusSeconds(1L << work.attempts())).bind("now", now).then());
    }

    @Override
    public Mono<List<Cleanup>> pendingCleanup(String model) {
        return transactions.readOnly(() -> database.sql("""
                SELECT tenant_id, workspace_id, article_id, applied_version, applied_fence FROM arte_article_semantic_work
                WHERE applied_model = :model AND cleanup_pending = 1 ORDER BY article_id LIMIT 4
                """).bind("model", model).map((row, metadata) -> new Cleanup(target(row),
                row.get("applied_version", Long.class), row.get("applied_fence", Long.class))).all().collectList());
    }

    @Override
    public Mono<Void> cleaned(Cleanup work, String model) {
        return transactions.required(() -> targetSql(work.target(), "UPDATE arte_article_semantic_work SET cleanup_pending = 0 WHERE"
                + TARGET + " AND applied_model = :model AND applied_version = :version AND applied_fence = :fence")
                .bind("model", model).bind("version", work.version()).bind("fence", work.fence()).then());
    }

    private DatabaseClient.GenericExecuteSpec workSql(Work work, String sql) {
        return targetSql(work.target(), sql).bind("version", work.version()).bind("fence", work.fence());
    }

    private DatabaseClient.GenericExecuteSpec targetSql(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("id", target.articleId());
    }

    private static Target target(Row row) {
        return new Target(new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)), row.get("article_id", String.class));
    }

    /**
     * 语义投影所需的文章当前版本和空间状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:57 ✾
     */
    private record ArticleHead(String state, long version, long revision, Integer workspace) {
    }
}
