package com.arte.app.platform.article;

import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.infrastructure.ArticleSearchStore.Build;
import com.arte.article.infrastructure.ArticleSearchStore.Work;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static com.arte.article.domain.ArticleProjectionRetryPolicy.MAX_ATTEMPTS;
import static com.arte.article.domain.ArticleProjectionRetryPolicy.retryAt;

/**
 * 领取文章索引工作项与重建任务，按版本、租约和代次推进持久状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:47 ✾
 */
final class R2dbcArticleProjectionWorkStore {
    private static final long RECOVERY_RETRY_SECONDS = 15;
    private static final String WORK_COLUMNS = """
            SELECT tenant_id, workspace_id, kind, resource_id, source_version, fencing, attempts
            FROM arte_article_search_work
            """;
    private static final String WORK_FENCE = """
            WHERE tenant_id = :tenant AND workspace_id = :space AND kind = :kind AND resource_id = :id
              AND source_version = :version AND fencing = :fence
            """;
    private static final String RECOVERABLE_FAILURE = """
             AND state = 'FAILED' AND error_code = 'INDEX_UNAVAILABLE' AND attempts = :attempts
             AND ((lease_until IS NULL AND run_at <= :retryBefore) OR lease_until <= :now)
            """;
    private static final String BUILD_FENCE = """
            WHERE tenant_id = :tenant AND workspace_id = :space AND version = :version AND fencing = :fence
              AND state = 'BUILDING'
            """;
    private static final String BUILD_COLUMNS = """
            SELECT tenant_id, workspace_id, state, active_generation, build_generation, version, phase, indexed_count,
                   error_code, after_id, fencing, attempts FROM arte_article_search_scope
            """;

    private final DatabaseClient database;

    R2dbcArticleProjectionWorkStore(DatabaseClient database) {
        this.database = database;
    }

    Flux<Build> dueBuilds(Instant now) {
        return database.sql(BUILD_COLUMNS + """
                WHERE state = 'BUILDING' AND run_at <= :now AND (lease_until IS NULL OR lease_until <= :now)
                ORDER BY run_at, tenant_id, workspace_id LIMIT 3
                """).bind("now", now).map((row, metadata) -> build(row)).all();
    }

    Mono<Build> claimBuild(Build build, Instant now) {
        if (build.attempts() >= MAX_ATTEMPTS) {
            return buildSql(build, """
                    UPDATE arte_article_search_scope SET state = 'FAILED', error_code = 'RETRY_LIMIT',
                        lease_until = NULL, version = version + 1
                    """ + BUILD_FENCE + " AND lease_until <= :now").bind("now", now).then().then(Mono.empty());
        }
        return buildSql(build, """
                UPDATE arte_article_search_scope SET lease_until = :lease, fencing = fencing + 1, attempts = attempts + 1
                """ + BUILD_FENCE + " AND run_at <= :now AND (lease_until IS NULL OR lease_until <= :now)")
                .bind("now", now).bind("lease", now.plusSeconds(90)).fetch().rowsUpdated().filter(count -> count == 1)
                .map(count -> new Build(build.view(), build.after(), build.fence() + 1, build.attempts() + 1));
    }

    Mono<List<String>> rebuildIds(Build build, Kind kind, int limit) {
        String from = kind == Kind.PRIVATE ? "arte_article_document" : "arte_article_delivery";
        String publication = kind == Kind.PUBLIC ? " AND kind = 'PUBLICATION'" : "";
        return scopeSql(build.view().scope(), "SELECT id FROM " + from + """
                 WHERE tenant_id = :tenant AND workspace_id = :space AND id > :after
                """ + publication + " ORDER BY id LIMIT :limit").bind("after", build.after()).bind("limit", limit)
                .mapValue(String.class).all().collectList();
    }

    Mono<Build> lockBuild(Scope scope) {
        return scopeSql(scope, BUILD_COLUMNS + """
                         WHERE tenant_id = :tenant AND workspace_id = :space FOR UPDATE
                        """).map((row, metadata) -> build(row)).one();
    }

    Mono<Boolean> hasFailed(Scope scope) {
        return scopeSql(scope, """
                SELECT resource_id FROM arte_article_search_work WHERE tenant_id = :tenant AND workspace_id = :space
                    AND state = 'FAILED' LIMIT 1
                """).mapValue(String.class).one().hasElement();
    }

    Mono<Boolean> unfinished(Scope scope) {
        return scopeSql(scope, """
                SELECT resource_id FROM arte_article_search_work WHERE tenant_id = :tenant AND workspace_id = :space
                    AND state <> 'DONE' LIMIT 1 FOR UPDATE
                """).mapValue(String.class).one().hasElement();
    }

    Mono<BigDecimal> watermark(Scope scope) {
        return scopeSql(scope, """
                SELECT COALESCE(SUM(fencing), 0) FROM arte_article_search_work WHERE tenant_id = :tenant AND workspace_id = :space
                """).mapValue(BigDecimal.class).one();
    }

    Mono<Boolean> checkpoint(Build build, String phase, String after, int count, boolean publish, Instant now) {
        DatabaseClient.GenericExecuteSpec update = buildSql(build, """
                UPDATE arte_article_search_scope SET phase = :phase, after_id = :after, indexed_count = indexed_count + :count,
                    attempts = 0, lease_until = NULL, run_at = :run, error_code = NULL, state = :state, version = version + :bump,
                    active_generation = :active, build_generation = :building
                """ + BUILD_FENCE + " AND lease_until > :now").bind("phase", phase).bind("after", after).bind("count", count)
                .bind("run", phase.equals("VERIFY") && !publish ? now.plusSeconds(5) : now).bind("now", now)
                .bind("state", publish ? "READY" : "BUILDING").bind("bump", publish ? 1 : 0)
                .bind("active", publish ? build.view().buildGeneration() : build.view().activeGeneration());
        return (publish ? update.bindNull("building", String.class) : update.bind("building", build.view().buildGeneration()))
                .fetch().rowsUpdated().map(changed -> changed == 1);
    }

    Mono<Void> fail(Build build, String code, boolean terminal, Instant now) {
        return buildSql(build, """
                UPDATE arte_article_search_scope SET state = :state, version = version + :bump, error_code = :error,
                    run_at = :run, lease_until = NULL
                """ + BUILD_FENCE + " AND lease_until > :now").bind("state", terminal ? "FAILED" : "BUILDING")
                .bind("bump", terminal ? 1 : 0).bind("error", code).bind("run", retryAt(now, build.attempts()))
                .bind("now", now).then();
    }

    private static Build build(Row row) {
        Scope scope = new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class));
        return new Build(R2dbcArticleRevisionProjections.rebuildRow(scope, row), row.get("after_id", String.class),
                row.get("fencing", Long.class), row.get("attempts", Integer.class));
    }

    Flux<Work> due(Kind kind, Instant now, int limit) {
        return database.sql(WORK_COLUMNS + """
                WHERE kind = :kind AND ((state = 'PENDING' AND run_at <= :now) OR (state = 'RUNNING' AND lease_until <= :now))
                ORDER BY run_at, resource_id LIMIT :limit
                """).bind("kind", kind.name()).bind("now", now).bind("limit", limit).map((row, metadata) -> work(row)).all();
    }

    Flux<Work> dueFailures(Kind kind, Instant now, int limit) {
        return recoveryWindow(database.sql(WORK_COLUMNS + " WHERE kind = :kind" + RECOVERABLE_FAILURE
                + " ORDER BY run_at, resource_id LIMIT :limit"), now)
                .bind("kind", kind.name()).bind("limit", limit).map((row, metadata) -> work(row)).all();
    }

    private static Work work(Row row) {
        return new Work(
                new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                Kind.valueOf(row.get("kind", String.class)), row.get("resource_id", String.class),
                row.get("source_version", Long.class), row.get("fencing", Long.class), row.get("attempts", Integer.class));
    }

    private static DatabaseClient.GenericExecuteSpec recoveryWindow(DatabaseClient.GenericExecuteSpec statement, Instant now) {
        // 旧制品也按最终一次普通重试的退避写入 run_at，据此给终态失败计算独立的探测间隔。
        return statement.bind("attempts", MAX_ATTEMPTS).bind("now", now)
                .bind("retryBefore", retryAt(now.minusSeconds(RECOVERY_RETRY_SECONDS), MAX_ATTEMPTS));
    }

    Mono<Work> claimFailure(Work work, Instant now) {
        return recoveryWindow(workSql(work, """
                UPDATE arte_article_search_work SET fencing = fencing + 1, lease_until = :lease
                """ + WORK_FENCE + RECOVERABLE_FAILURE), now)
                .bind("lease", now.plusSeconds(45)).fetch().rowsUpdated().filter(changed -> changed == 1)
                .map(changed -> new Work(work.scope(), work.kind(), work.id(), work.sourceVersion(), work.fence() + 1, work.attempts()));
    }

    Mono<Work> claim(Work work, Instant now) {
        if (work.attempts() >= MAX_ATTEMPTS) {
            return workSql(work, """
                    UPDATE arte_article_search_work SET state = 'FAILED', lease_until = NULL, error_code = 'RETRY_LIMIT'
                    """ + WORK_FENCE + " AND state = 'RUNNING' AND lease_until <= :now")
                    .bind("now", now).then().then(Mono.empty());
        }
        return workSql(work, """
                UPDATE arte_article_search_work SET state = 'RUNNING', fencing = fencing + 1, attempts = attempts + 1, lease_until = :lease
                """ + WORK_FENCE + " AND ((state = 'PENDING' AND run_at <= :now) OR (state = 'RUNNING' AND lease_until <= :now))")
                .bind("now", now).bind("lease", now.plusSeconds(45)).fetch().rowsUpdated().filter(count -> count == 1)
                .map(count -> new Work(work.scope(), work.kind(), work.id(), work.sourceVersion(), work.fence() + 1, work.attempts() + 1));
    }

    Mono<Void> finish(Work work, Long version, Instant now, boolean recovering) {
        boolean completed = version != null;
        String state = completed ? "DONE" : work.attempts() >= MAX_ATTEMPTS ? "FAILED" : "PENDING";
        DatabaseClient.GenericExecuteSpec update = workSql(work, """
                UPDATE arte_article_search_work SET state = :state, applied_version = COALESCE(:applied, applied_version),
                    run_at = :run, lease_until = NULL, error_code = :error
                """ + WORK_FENCE + " AND state = :claimedState AND lease_until > :now")
                .bind("claimedState", recovering ? "FAILED" : "RUNNING")
                .bind("state", state).bind("run", completed ? now : retryAt(now, work.attempts())).bind("now", now);
        return (completed ? update.bind("applied", version).bindNull("error", String.class)
                : update.bindNull("applied", Long.class).bind("error", "INDEX_UNAVAILABLE")).then();
    }

    private DatabaseClient.GenericExecuteSpec workSql(Work work, String sql) {
        return scopeSql(work.scope(), sql).bind("kind", work.kind().name()).bind("id", work.id())
                .bind("version", work.sourceVersion()).bind("fence", work.fence());
    }

    private DatabaseClient.GenericExecuteSpec buildSql(Build build, String sql) {
        return scopeSql(build.view().scope(), sql).bind("version", build.view().version()).bind("fence", build.fence());
    }

    private DatabaseClient.GenericExecuteSpec scopeSql(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId());
    }
}
