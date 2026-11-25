package com.arte.app.platform.article;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleProjectionService;
import com.arte.article.configuration.ArticleTagConfiguration;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleSearchStore.Build;
import com.arte.article.infrastructure.ArticleSearchStore.Work;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleSearchIndex.Facets;
import com.arte.article.spi.ArticleSearchIndex.Projection;
import com.arte.article.spi.ArticleSearchIndex.Text;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;
import static com.arte.article.domain.ArticleProjectionRetryPolicy.MAX_ATTEMPTS;
import static com.arte.article.domain.ArticleProjectionRetryPolicy.retryAt;
import static com.arte.article.infrastructure.ArticleSearchStore.INITIAL_GENERATION;

/**
 * 用应用 R2DBC 工厂领取增量索引和重建任务，读取投影快照并按租约提交结果。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 10:42 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.platform.workspace.enabled", "arte.article.writing.enabled", "arte.article.organization.enabled",
        "arte.article.collaboration.enabled", "arte.article.search.enabled", "arte.article.search.elasticsearch.enabled"}, havingValue = "true")
public final class R2dbcArticleProjectionWorker implements ArticleProjectionService.ReactiveWork {
    private static final int INCREMENTAL_BATCH = 12;
    private static final int PRIVATE_BATCH_CONCURRENCY = 2;
    private static final int BUILD_BATCH = 20;
    private static final String WORK_FENCE = """
            WHERE tenant_id = :tenant AND workspace_id = :space AND kind = :kind AND resource_id = :id
              AND source_version = :version AND fencing = :fence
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
    private final PublicTransactionRunner transactions;
    private final Clock clock;
    private final boolean publicTags;
    private final R2dbcArticleRevisionProjections revisionProjections;

    @Autowired
    public R2dbcArticleProjectionWorker(DatabaseClient database, PublicTransactionRunner transactions,
                                        @Qualifier("platformWorkspaceClock") Clock clock, Environment environment) {
        this(database, transactions, clock, ArticleTagConfiguration.enabled(environment));
    }

    public R2dbcArticleProjectionWorker(DatabaseClient database, PublicTransactionRunner transactions, Clock clock, boolean publicTags) {
        this.database = database;
        this.transactions = transactions;
        this.clock = clock;
        this.publicTags = publicTags;
        this.revisionProjections = new R2dbcArticleRevisionProjections(database, false, true, false);
    }

    @Override
    public Mono<Void> poll(ArticleSearchIndex index, boolean includePrivateBody) {
        return transactions.readOnly(() -> {
            Instant pollTime = now();
            return due(Kind.PRIVATE, pollTime, INCREMENTAL_BATCH * PRIVATE_BATCH_CONCURRENCY)
                    .concatWith(due(Kind.PUBLIC, pollTime, INCREMENTAL_BATCH)).collectList();
        }).flatMap(rows ->
                Flux.fromIterable(rows).filter(work -> work.kind() == Kind.PRIVATE).buffer(INCREMENTAL_BATCH)
                    .flatMap(batch -> {
                        // 各实例按同一主键顺序获取写锁，选取任务仍使用到期顺序。
                        var ordered = batch.stream().sorted(Comparator.comparing((Work work) -> work.scope().tenantId())
                                .thenComparing(work -> work.scope().workspaceId()).thenComparing(Work::id)).toList();
                        return projectBatch(index, ordered, includePrivateBody);
                    }, PRIVATE_BATCH_CONCURRENCY).thenMany(Flux.fromIterable(rows).filter(work -> work.kind() == Kind.PUBLIC)
                        .concatMap(work -> projectBatch(index, List.of(work), includePrivateBody), 1)).then());
    }

    @Override
    public Mono<Void> rebuild(ArticleSearchIndex index, boolean includePrivateBody, String semanticModel) {
        return Mono.defer(() -> transactions.readOnly(() -> dueBuilds(now()).collectList()))
                .flatMapMany(Flux::fromIterable)
                .concatMap(build -> transactions.required(() -> claimBuild(build, now()))
                        .flatMap(claimed -> rebuild(index, claimed, includePrivateBody, semanticModel)), 1).then();
    }

    private Flux<Build> dueBuilds(Instant now) {
        return database.sql(BUILD_COLUMNS + """
                WHERE state = 'BUILDING' AND run_at <= :now AND (lease_until IS NULL OR lease_until <= :now)
                ORDER BY run_at, tenant_id, workspace_id LIMIT 3
                """).bind("now", now).map((row, metadata) -> build(row)).all();
    }

    private Mono<Build> claimBuild(Build build, Instant now) {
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

    private Mono<Void> rebuild(ArticleSearchIndex index, Build build, boolean includePrivateBody, String semanticModel) {
        var scope = build.view().scope();
        return transactions.readOnly(() -> workspaceState(scope, false)).flatMap(state -> {
            if (!state.equals(WorkspaceStateEnum.ACTIVE.getValue())) return fail(build, "WORKSPACE_NOT_ACTIVE");
            if ("VERIFY".equals(build.view().phase())) return verify(index, build);
            var kind = Kind.valueOf(build.view().phase());
            return transactions.readOnly(() -> rebuildIds(build, kind)).flatMap(ids -> {
                Mono<Void> writes = kind == Kind.PRIVATE
                        ? transactions.readOnly(() -> workspaceState(scope, false).flatMap(current -> Flux.fromIterable(ids)
                                .concatMap(id -> privateProjection(new Work(scope, kind, id, 0, 0, 0), readable(current), includePrivateBody), 1)
                                .collectList())).flatMap(page -> index.putBatch(build.view().buildGeneration(), page))
                        : Flux.fromIterable(ids).concatMap(id -> transactions.readOnly(() ->
                                        projection(new Work(scope, kind, id, 0, 0, 0), includePrivateBody))
                                .flatMap(document -> index.putBatch(build.view().buildGeneration(), List.of(document))), 1).then();
                return writes.then(Mono.defer(() -> checkpointPage(build, kind, ids, semanticModel)));
            });
        }).onErrorResume(RuntimeException.class, failure -> fail(build, "INDEX_UNAVAILABLE"));
    }

    private Mono<List<String>> rebuildIds(Build build, Kind kind) {
        String from = kind == Kind.PRIVATE ? "arte_article_document" : "arte_article_delivery";
        String publication = kind == Kind.PUBLIC ? " AND kind = 'PUBLICATION'" : "";
        return scopeSql(build.view().scope(), "SELECT id FROM " + from + """
                 WHERE tenant_id = :tenant AND workspace_id = :space AND id > :after
                """ + publication + " ORDER BY id LIMIT :limit").bind("after", build.after()).bind("limit", BUILD_BATCH)
                .mapValue(String.class).all().collectList();
    }

    private Mono<Void> checkpointPage(Build build, Kind kind, List<String> ids, String semanticModel) {
        var phase = ids.size() == BUILD_BATCH ? kind.name() : kind == Kind.PRIVATE ? "PUBLIC" : "VERIFY";
        var after = ids.size() == BUILD_BATCH ? ids.getLast() : "";
        return transactions.required(() -> checkpoint(build, phase, after, ids.size(), false).flatMap(changed ->
                changed && semanticModel != null && kind == Kind.PRIVATE
                        ? Flux.fromIterable(ids).concatMap(id -> revisionProjections.semanticBackfill(
                                new Target(build.view().scope(), id), semanticModel, now()), 1).then() : Mono.empty()));
    }

    private Mono<Void> verify(ArticleSearchIndex index, Build build) {
        var scope = build.view().scope();
        return transactions.readOnly(() -> scopeSql(scope, """
                SELECT resource_id FROM arte_article_search_work WHERE tenant_id = :tenant AND workspace_id = :space
                    AND state = 'FAILED' LIMIT 1
                """).mapValue(String.class).one().hasElement()).flatMap(failed -> {
            if (failed) return fail(build, "LIVE_PROJECTION_FAILED");
            return transactions.required(() -> unfinished(scope).flatMap(value -> value ? Mono.empty() : watermark(scope))).singleOptional()
                    .flatMap(mark -> mark.isEmpty() ? transactions.required(() -> checkpoint(build, "VERIFY", "", 0, false)).then()
                            : index.refreshReactive(build.view().buildGeneration())
                                    .then(Mono.defer(() -> publish(build, mark.get()))));
        });
    }

    private Mono<Void> publish(Build build, BigDecimal before) {
        var scope = build.view().scope();
        return transactions.required(() -> workspaceState(scope, true)
                .filter(state -> state.equals(WorkspaceStateEnum.ACTIVE.getValue()))
                .flatMap(state -> scopeSql(scope, BUILD_COLUMNS + """
                         WHERE tenant_id = :tenant AND workspace_id = :space FOR UPDATE
                        """).map((row, metadata) -> build(row)).one())
                .filter(current -> current.fence() == build.fence() && current.view().version() == build.view().version())
                .flatMap(current -> unfinished(scope).flatMap(value -> value ? Mono.just(false) : watermark(scope)
                                .map(after -> before.compareTo(after) == 0))
                        .flatMap(quiet -> checkpoint(build, "VERIFY", "", 0, quiet)))).then();
    }

    private Mono<Boolean> unfinished(Scope scope) {
        return scopeSql(scope, """
                SELECT resource_id FROM arte_article_search_work WHERE tenant_id = :tenant AND workspace_id = :space
                    AND state <> 'DONE' LIMIT 1 FOR UPDATE
                """).mapValue(String.class).one().hasElement();
    }

    private Mono<BigDecimal> watermark(Scope scope) {
        return scopeSql(scope, """
                SELECT COALESCE(SUM(fencing), 0) FROM arte_article_search_work WHERE tenant_id = :tenant AND workspace_id = :space
                """).mapValue(BigDecimal.class).one();
    }

    private Mono<Boolean> checkpoint(Build build, String phase, String after, int count, boolean publish) {
        var now = now();
        var update = buildSql(build, """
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

    private Mono<Void> fail(Build build, String code) {
        boolean terminal = build.attempts() >= MAX_ATTEMPTS || List.of("WORKSPACE_NOT_ACTIVE", "LIVE_PROJECTION_FAILED").contains(code);
        return transactions.required(() -> Mono.defer(() -> {
            var now = now();
            return buildSql(build, """
                    UPDATE arte_article_search_scope SET state = :state, version = version + :bump, error_code = :error,
                        run_at = :run, lease_until = NULL
                    """ + BUILD_FENCE + " AND lease_until > :now").bind("state", terminal ? "FAILED" : "BUILDING")
                    .bind("bump", terminal ? 1 : 0).bind("error", code).bind("run", retryAt(now, build.attempts()))
                    .bind("now", now).then();
        }));
    }

    private static Build build(Row row) {
        var scope = new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class));
        return new Build(R2dbcArticleRevisionProjections.rebuildRow(scope, row), row.get("after_id", String.class),
                row.get("fencing", Long.class), row.get("attempts", Integer.class));
    }

    private Flux<Work> due(Kind kind, Instant now, int limit) {
        return database.sql("""
                SELECT tenant_id, workspace_id, kind, resource_id, source_version, fencing, attempts
                FROM arte_article_search_work
                WHERE kind = :kind AND ((state = 'PENDING' AND run_at <= :now) OR (state = 'RUNNING' AND lease_until <= :now))
                ORDER BY run_at, resource_id LIMIT :limit
                """).bind("kind", kind.name()).bind("now", now).bind("limit", limit).map((row, metadata) -> new Work(
                new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                Kind.valueOf(row.get("kind", String.class)), row.get("resource_id", String.class),
                row.get("source_version", Long.class), row.get("fencing", Long.class), row.get("attempts", Integer.class))).all();
    }

    private Mono<Work> claim(Work work, Instant now) {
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

    private Mono<Void> projectBatch(ArticleSearchIndex index, List<Work> rows, boolean includePrivateBody) {
        return transactions.required(() -> Flux.fromIterable(rows).concatMap(work -> claim(work, now()), 1).collectList())
                .filter(claimed -> !claimed.isEmpty())
                .flatMap(claimed -> transactions.readOnly(() -> prepareProjections(claimed, includePrivateBody).collectList())
                        .onErrorReturn(RuntimeException.class, List.of())
                        .flatMap(prepared -> writeProjections(index, prepared))
                        .flatMap(applied -> transactions.required(() -> Flux.fromIterable(claimed)
                                .concatMap(work -> finish(work, applied.get(work), now()), 1).then())));
    }

    private Flux<PreparedProjection> prepareProjections(List<Work> claimed, boolean includePrivateBody) {
        var byScope = claimed.stream().collect(Collectors.groupingBy(Work::scope));
        return Flux.fromIterable(byScope.entrySet()).concatMap(group -> {
            Scope scope = group.getKey();
            return generations(scope).flatMapMany(generations -> workspaceState(scope, false).flatMapMany(state ->
                    Flux.fromIterable(group.getValue()).concatMap(work -> {
                        var projection = work.kind() == Kind.PRIVATE
                                ? privateProjection(work, readable(state), includePrivateBody) : publicProjection(work, readable(state));
                        return projection.map(value -> new PreparedProjection(work, generations, value))
                                .onErrorResume(RuntimeException.class, failure -> Mono.empty());
                    }, 1))).onErrorResume(RuntimeException.class, failure -> Flux.empty());
        }, 1);
    }

    private Mono<Map<Work, Long>> writeProjections(ArticleSearchIndex index, List<PreparedProjection> prepared) {
        var firstAttempts = prepared.stream().filter(item -> item.work().attempts() == 1)
                .collect(Collectors.groupingBy(PreparedProjection::generations));
        // 失败后的单项重试隔离永久性索引错误，避免一条坏记录耗尽同批其他记录的重试。
        var retries = prepared.stream().filter(item -> item.work().attempts() > 1).toList();
        return Flux.fromIterable(firstAttempts.values()).concatMap(group -> writeProjectionsForGeneration(index, group), 1)
                .concatWith(Flux.fromIterable(retries).concatMap(item -> writeProjectionsForGeneration(index, List.of(item)), 1))
                .collectMap(PreparedProjection::work, item -> item.projection().sourceVersion());
    }

    private Flux<PreparedProjection> writeProjectionsForGeneration(ArticleSearchIndex index, List<PreparedProjection> group) {
        Generations generations = group.getFirst().generations();
        var documents = group.stream().map(PreparedProjection::projection).toList();
        return Mono.defer(() -> index.putBatch(generations.active(), documents))
                .then(Mono.defer(() -> generations.building() == null ? Mono.empty() : index.putBatch(generations.building(), documents)))
                .thenMany(Flux.fromIterable(group))
                .onErrorResume(RuntimeException.class, failure -> Flux.empty());
    }

    private Mono<Void> finish(Work work, Long version, Instant now) {
        boolean completed = version != null;
        String state = completed ? "DONE" : work.attempts() >= MAX_ATTEMPTS ? "FAILED" : "PENDING";
        var update = workSql(work, """
                UPDATE arte_article_search_work SET state = :state, applied_version = COALESCE(:applied, applied_version),
                    run_at = :run, lease_until = NULL, error_code = :error
                """ + WORK_FENCE + " AND state = 'RUNNING' AND lease_until > :now")
                .bind("state", state).bind("run", completed ? now : retryAt(now, work.attempts())).bind("now", now);
        return (completed ? update.bind("applied", version).bindNull("error", String.class)
                : update.bindNull("applied", Long.class).bind("error", "INDEX_UNAVAILABLE")).then();
    }

    private Mono<Generations> generations(Scope scope) {
        return scopeSql(scope, """
                SELECT active_generation, build_generation FROM arte_article_search_scope
                WHERE tenant_id = :tenant AND workspace_id = :space
                """).map((row, metadata) -> new Generations(row.get("active_generation", String.class), row.get("build_generation", String.class)))
                .one().defaultIfEmpty(new Generations(INITIAL_GENERATION, null));
    }

    private Mono<Projection> projection(Work work, boolean includePrivateBody) {
        return workspaceState(work.scope(), false)
                .flatMap(state -> {
                    return work.kind() == Kind.PRIVATE ? privateProjection(work, readable(state), includePrivateBody) : publicProjection(work, readable(state));
                });
    }

    private Mono<Integer> workspaceState(Scope scope, boolean lock) {
        return scopeSql(scope, "SELECT state FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :space" + (lock ? " FOR UPDATE" : ""))
                .mapValue(Integer.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE)));
    }

    private static boolean readable(Integer state) {
        return state.equals(WorkspaceStateEnum.ACTIVE.getValue()) || state.equals(WorkspaceStateEnum.ARCHIVED.getValue());
    }

    private Mono<Projection> privateProjection(Work work, boolean readable, boolean includeBody) {
        return scopeSql(work.scope(), """
                SELECT d.state, d.title, d.version, d.current_revision, d.author_display, d.updated_at, d.created_at,
                       r.revision_no, r.plain_text, r.metadata_snapshot
                FROM arte_article_document d
                LEFT JOIN arte_article_revision r ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id
                  AND r.article_id = d.id AND r.revision_no = d.current_revision AND d.state = 'ACTIVE' AND :readable
                WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :id
                """).bind("id", work.id()).bind("readable", readable).map((row, metadata) ->
                        new PrivateHead(row.get("state", String.class), row.get("title", String.class),
                                row.get("version", Long.class), row.get("current_revision", Long.class),
                                row.get("author_display", String.class), row.get("updated_at", Instant.class), row.get("created_at", Instant.class),
                                row.get("revision_no", Long.class) == null ? null
                                        : new RevisionText(row.get("plain_text", String.class), row.get("metadata_snapshot", String.class)))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(head -> {
                    if (head.version() < work.sourceVersion()) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    if (!readable || !"ACTIVE".equals(head.state())) {
                        return Mono.just(new Projection(work.scope(), work.kind(), work.id(), head.version(), head.revision(), List.of(), null, publicTags));
                    }
                    var text = head.text();
                    if (text == null) {
                        return Mono.error(new ArticleFailure(NOT_FOUND));
                    }
                    return facets(work, head, text.body()).map(facets ->
                            new Projection(work.scope(), work.kind(), work.id(), head.version(), head.revision(),
                                    List.of(text.view(head.title(), includeBody)), facets, publicTags));
                });
    }

    private Mono<Facets> facets(Work work, PrivateHead head, String body) {
        String relation = publicTags ? "arte_platform_resource_tag" : "arte_article_document_tag";
        String dictionary = publicTags ? "arte_platform_tag" : "arte_article_tag";
        String resource = publicTags ? "dt.resource_id = d.id AND dt.resource_type = 'article'" : "dt.article_id = d.id";
        return scopeSql(work.scope(), """
                SELECT l.folder_id, t.id, t.name, %s AS tag_version FROM arte_article_document d
                LEFT JOIN arte_article_location l ON l.tenant_id = d.tenant_id AND l.workspace_id = d.workspace_id AND l.article_id = d.id
                LEFT JOIN %s dt ON dt.tenant_id = d.tenant_id AND dt.workspace_id = d.workspace_id AND %s
                LEFT JOIN %s t ON t.tenant_id = dt.tenant_id AND t.workspace_id = dt.workspace_id AND t.id = dt.tag_id
                WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :id ORDER BY t.normalized_name, t.id
                """.formatted(publicTags ? "t.version" : "0", relation, resource, dictionary)).bind("id", work.id())
                .map((row, metadata) -> new TagRow(row.get("folder_id", String.class), row.get("id", String.class),
                        row.get("name", String.class), row.get("tag_version", Long.class))).all().collectList()
                .publishOn(Schedulers.boundedElastic()).map(tags -> new Facets(head.author(), tags.getFirst().folder(),
                        ArticleDocumentCodec.characterCount(body), tags.stream().map(TagRow::id).filter(Objects::nonNull).toList(),
                        tags.stream().map(TagRow::name).filter(Objects::nonNull).toList(), head.updated(), head.created(),
                        publicTags ? tags.stream().map(TagRow::version).filter(Objects::nonNull).reduce(0L, Math::addExact) : null));
    }

    private Mono<Projection> publicProjection(Work work, boolean readable) {
        return scopeSql(work.scope(), """
                SELECT state, version, content_generation FROM arte_article_delivery
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id AND kind = 'PUBLICATION'
                """).bind("id", work.id()).map((row, metadata) -> new PublicHead(row.get("state", String.class),
                row.get("version", Long.class), row.get("content_generation", Long.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(head -> {
                    if (head.version() < work.sourceVersion()) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    return (readable && "ACTIVE".equals(head.state()) ? publicationItems(work, head.generation()) : Mono.just(List.<Text>of()))
                            .map(items -> new Projection(work.scope(), work.kind(), work.id(), head.version(), head.generation(), items));
                });
    }

    private Mono<List<Text>> publicationItems(Work work, long generation) {
        return scopeSql(work.scope(), """
                SELECT r.plain_text, r.metadata_snapshot FROM arte_article_delivery_item i
                LEFT JOIN arte_article_revision r ON r.tenant_id = i.tenant_id AND r.workspace_id = i.workspace_id
                    AND r.article_id = i.article_id AND r.revision_no = i.revision_no
                WHERE i.tenant_id = :tenant AND i.workspace_id = :space AND i.delivery_id = :id
                    AND i.content_generation = :generation AND i.revoked = FALSE ORDER BY i.position_no
                """).bind("id", work.id()).bind("generation", generation)
                .map((row, metadata) -> new RevisionText(row.get("plain_text", String.class), row.get("metadata_snapshot", String.class)))
                .all().publishOn(Schedulers.boundedElastic()).map(text -> text.view(null, true)).collectList();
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

    private Instant now() {
        return PlatformTimes.businessNow(clock);
    }

    /**
     * 增量写入目标的活动与重建代次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:42 ✾
     */
    private record Generations(String active, String building) {
    }

    /**
     * 当前读取快照中的投影内容和提交所需的任务租约。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/25 14:35 ✾
     */
    private record PreparedProjection(Work work, Generations generations, Projection projection) {
    }

    /**
     * 站内文章的当前版本和筛选元数据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:42 ✾
     */
    private record PrivateHead(String state, String title, long version, long revision, String author, Instant updated, Instant created,
                               RevisionText text) {
    }

    /**
     * 发布记录的当前版本和固定内容代次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:42 ✾
     */
    private record PublicHead(String state, long version, long generation) {
    }

    /**
     * 正式修订的索引文本与固定元数据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:42 ✾
     */
    private record RevisionText(String body, String metadata) {
        Text view(String title, boolean includeBody) {
            var snapshot = ArticleDocumentCodec.readRevisionMetadata(metadata);
            return new Text(Objects.requireNonNullElse(title, snapshot.title()), includeBody ? Objects.toString(body, "") : "",
                    snapshot.metadata().summary());
        }
    }

    /**
     * 目录及一条有序标签关联的索引字段。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:42 ✾
     */
    private record TagRow(String folder, String id, String name, Long version) {
    }
}
