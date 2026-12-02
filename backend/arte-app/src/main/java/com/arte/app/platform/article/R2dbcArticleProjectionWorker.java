package com.arte.app.platform.article;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleProjectionService;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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

import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.article.domain.ArticleProjectionRetryPolicy.MAX_ATTEMPTS;
import static com.arte.article.infrastructure.ArticleSearchStore.INITIAL_GENERATION;

/**
 * 用应用 R2DBC 工厂领取增量索引和重建任务，读取投影快照并按租约提交结果。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 10:42 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.article.search.elasticsearch.enabled"}, havingValue = "true")
public final class R2dbcArticleProjectionWorker implements ArticleProjectionService.ReactiveWork {
    private static final int INCREMENTAL_BATCH = 12;
    private static final int PRIVATE_BATCH_CONCURRENCY = 2;
    private static final int PUBLIC_RECOVERY_BATCH = 4;
    private static final int BUILD_BATCH = 20;
    private final DatabaseClient database;
    private final R2dbcArticleProjectionWorkStore workStore;
    private final PublicTransactionRunner transactions;
    private final Clock clock;
    private final boolean publicTags;
    private final R2dbcArticleRevisionProjections revisionProjections;

    @Autowired
    public R2dbcArticleProjectionWorker(DatabaseClient database, PublicTransactionRunner transactions,
                                        @Qualifier("platformWorkspaceClock") Clock clock) {
        this(database, transactions, clock, true);
    }

    public R2dbcArticleProjectionWorker(DatabaseClient database, PublicTransactionRunner transactions, Clock clock, boolean publicTags) {
        this.database = database;
        this.workStore = new R2dbcArticleProjectionWorkStore(database);
        this.transactions = transactions;
        this.clock = clock;
        this.publicTags = publicTags;
        this.revisionProjections = new R2dbcArticleRevisionProjections(database, false, false, true, false);
    }

    @Override
    public Mono<Void> poll(ArticleSearchIndex index, boolean includePrivateBody) {
        return poll(index, includePrivateBody, false).then(Mono.defer(() -> poll(index, includePrivateBody, true)));
    }

    private Mono<Void> poll(ArticleSearchIndex index, boolean includePrivateBody, boolean recovering) {
        return transactions.readOnly(() -> {
            Instant pollTime = now();
            if (recovering) {
                return workStore.dueFailures(Kind.PRIVATE, pollTime, INCREMENTAL_BATCH)
                        .concatWith(workStore.dueFailures(Kind.PUBLIC, pollTime, PUBLIC_RECOVERY_BATCH)).collectList();
            }
            return workStore.due(Kind.PRIVATE, pollTime, INCREMENTAL_BATCH * PRIVATE_BATCH_CONCURRENCY)
                    .concatWith(workStore.due(Kind.PUBLIC, pollTime, INCREMENTAL_BATCH)).collectList();
        }).flatMap(rows ->
                Flux.fromIterable(rows).filter(work -> work.kind() == Kind.PRIVATE).buffer(INCREMENTAL_BATCH)
                    .flatMap(batch -> {
                        // 各实例按同一主键顺序获取写锁，选取任务仍使用到期顺序。
                        List<Work> ordered = batch.stream().sorted(Comparator.comparing((Work work) -> work.scope().tenantId())
                                .thenComparing(work -> work.scope().workspaceId()).thenComparing(Work::id)).toList();
                        return projectBatch(index, ordered, includePrivateBody, recovering);
                    }, PRIVATE_BATCH_CONCURRENCY).thenMany(Flux.fromIterable(rows).filter(work -> work.kind() == Kind.PUBLIC)
                        .concatMap(work -> projectBatch(index, List.of(work), includePrivateBody, recovering), 1)).then());
    }

    @Override
    public Mono<Void> rebuild(ArticleSearchIndex index, boolean includePrivateBody, String semanticModel) {
        return Mono.defer(() -> transactions.readOnly(() -> workStore.dueBuilds(now()).collectList()))
                .flatMapMany(Flux::fromIterable)
                .concatMap(build -> transactions.required(() -> workStore.claimBuild(build, now()))
                        .flatMap(claimed -> rebuild(index, claimed, includePrivateBody, semanticModel)), 1).then();
    }

    private Mono<Void> rebuild(ArticleSearchIndex index, Build build, boolean includePrivateBody, String semanticModel) {
        var scope = build.view().scope();
        return transactions.readOnly(() -> workspaceState(scope, false)).flatMap(state -> {
            if (!state.equals(WorkspaceStateEnum.ACTIVE.getValue())) return fail(build, "WORKSPACE_NOT_ACTIVE");
            if ("VERIFY".equals(build.view().phase())) return verify(index, build);
            var kind = Kind.valueOf(build.view().phase());
            return transactions.readOnly(() -> workStore.rebuildIds(build, kind, BUILD_BATCH)).flatMap(ids -> {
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

    private Mono<Void> checkpointPage(Build build, Kind kind, List<String> ids, String semanticModel) {
        var phase = ids.size() == BUILD_BATCH ? kind.name() : kind == Kind.PRIVATE ? "PUBLIC" : "VERIFY";
        var after = ids.size() == BUILD_BATCH ? ids.getLast() : "";
        return transactions.required(() -> workStore.checkpoint(build, phase, after, ids.size(), false, now()).flatMap(changed ->
                changed && semanticModel != null && kind == Kind.PRIVATE
                        ? Flux.fromIterable(ids).concatMap(id -> revisionProjections.semanticBackfill(
                                new Target(build.view().scope(), id), semanticModel, now()), 1).then() : Mono.empty()));
    }

    private Mono<Void> verify(ArticleSearchIndex index, Build build) {
        var scope = build.view().scope();
        return transactions.readOnly(() -> workStore.hasFailed(scope)).flatMap(failed -> {
            if (failed) return fail(build, "LIVE_PROJECTION_FAILED");
            return transactions.required(() -> workStore.unfinished(scope).flatMap(value -> value ? Mono.empty() : workStore.watermark(scope))).singleOptional()
                    .flatMap(mark -> mark.isEmpty() ? transactions.required(() -> workStore.checkpoint(build, "VERIFY", "", 0, false, now())).then()
                            : index.refreshReactive(build.view().buildGeneration())
                                    .then(Mono.defer(() -> publish(build, mark.get()))));
        });
    }

    private Mono<Void> publish(Build build, BigDecimal before) {
        var scope = build.view().scope();
        return transactions.required(() -> workspaceState(scope, true)
                .filter(state -> state.equals(WorkspaceStateEnum.ACTIVE.getValue()))
                .flatMap(state -> workStore.lockBuild(scope))
                .filter(current -> current.fence() == build.fence() && current.view().version() == build.view().version())
                .flatMap(current -> workStore.unfinished(scope).flatMap(value -> value ? Mono.just(false) : workStore.watermark(scope)
                                .map(after -> before.compareTo(after) == 0))
                        .flatMap(quiet -> workStore.checkpoint(build, "VERIFY", "", 0, quiet, now())))).then();
    }

    private Mono<Void> fail(Build build, String code) {
        boolean terminal = build.attempts() >= MAX_ATTEMPTS || List.of("WORKSPACE_NOT_ACTIVE", "LIVE_PROJECTION_FAILED").contains(code);
        return transactions.required(() -> Mono.defer(() -> workStore.fail(build, code, terminal, now())));
    }

    private Mono<Void> projectBatch(ArticleSearchIndex index, List<Work> rows, boolean includePrivateBody, boolean recovering) {
        return transactions.required(() -> Flux.fromIterable(rows)
                        .concatMap(work -> recovering ? workStore.claimFailure(work, now()) : workStore.claim(work, now()), 1).collectList())
                .filter(claimed -> !claimed.isEmpty())
                .flatMap(claimed -> transactions.readOnly(() -> prepareProjections(claimed, includePrivateBody).collectList())
                        .onErrorReturn(RuntimeException.class, List.of())
                        .flatMap(prepared -> writeProjections(index, prepared))
                        .flatMap(applied -> transactions.required(() -> Flux.fromIterable(claimed)
                                .concatMap(work -> workStore.finish(work, applied.get(work), now(), recovering), 1).then())));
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
                .onErrorResume(Exception.class, failure -> Flux.empty());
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
        return scopeSql(work.scope(), """
                SELECT l.folder_id, t.id, t.name, t.version AS tag_version FROM arte_article_document d
                LEFT JOIN arte_article_location l ON l.tenant_id = d.tenant_id AND l.workspace_id = d.workspace_id AND l.article_id = d.id
                LEFT JOIN arte_platform_resource_tag dt ON dt.tenant_id = d.tenant_id AND dt.workspace_id = d.workspace_id
                    AND dt.resource_type = 'article' AND dt.resource_id = d.id
                LEFT JOIN arte_platform_tag t ON t.tenant_id = dt.tenant_id AND t.workspace_id = dt.workspace_id AND t.id = dt.tag_id
                WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :id ORDER BY t.normalized_name, t.id
                """).bind("id", work.id())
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
