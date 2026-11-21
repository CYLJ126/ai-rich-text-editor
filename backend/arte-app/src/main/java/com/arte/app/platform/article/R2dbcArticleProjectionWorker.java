package com.arte.app.platform.article;

import com.arte.article.application.ArticleProjectionService;
import com.arte.article.configuration.ArticleTagConfiguration;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.infrastructure.ArticleJdbcStore;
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
import org.springframework.core.env.Environment;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuples;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;
import static com.arte.article.infrastructure.ArticleSearchStore.INITIAL_GENERATION;
import static com.arte.article.infrastructure.ArticleSearchStore.MAX_ATTEMPTS;
import static com.arte.article.infrastructure.ArticleSearchStore.retryAt;

/**
 * 用应用 R2DBC 工厂领取增量索引任务、读取投影快照并按租约提交结果。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 10:42 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.platform.workspace.enabled", "arte.article.writing.enabled", "arte.article.organization.enabled",
        "arte.article.collaboration.enabled", "arte.article.search.enabled", "arte.article.search.elasticsearch.enabled"}, havingValue = "true")
public final class R2dbcArticleProjectionWorker implements ArticleProjectionService.ReactiveWork {
    private static final String WORK_FENCE = """
            WHERE tenant_id = :tenant AND workspace_id = :space AND kind = :kind AND resource_id = :id
              AND source_version = :version AND fencing = :fence
            """;

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final Clock clock;
    private final boolean publicTags;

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
    }

    @Override
    public Mono<Void> poll(ArticleSearchIndex index, boolean includePrivateBody) {
        return Mono.defer(() -> transactions.readOnly(() -> due(now()).collectList()))
                .flatMapMany(Flux::fromIterable)
                .concatMap(work -> transactions.required(() -> claim(work, now()))
                        .flatMap(claimed -> project(index, claimed, includePrivateBody)), 1).then();
    }

    private Flux<Work> due(Instant now) {
        return database.sql("""
                SELECT tenant_id, workspace_id, kind, resource_id, source_version, fencing, attempts
                FROM arte_article_search_work
                WHERE (state = 'PENDING' AND run_at <= :now) OR (state = 'RUNNING' AND lease_until <= :now)
                ORDER BY run_at, kind, resource_id LIMIT 12
                """).bind("now", now).map((row, metadata) -> new Work(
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

    private Mono<Void> project(ArticleSearchIndex index, Work work, boolean includePrivateBody) {
        return transactions.readOnly(() -> generations(work.scope()).flatMap(generations ->
                        projection(work, includePrivateBody).map(value -> Tuples.of(generations, value))))
                .flatMap(result -> Mono.fromCallable(() -> {
                    Generations generations = result.getT1();
                    Projection snapshot = result.getT2();
                    index.put(generations.active(), snapshot);
                    if (generations.building() != null) index.put(generations.building(), snapshot);
                    return snapshot.sourceVersion();
                }).subscribeOn(Schedulers.boundedElastic()))
                .onErrorResume(RuntimeException.class, failure -> Mono.empty()).singleOptional()
                .flatMap(version -> transactions.required(() -> finish(work, version.orElse(null), now())));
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
        return scopeSql(work.scope(), "SELECT state FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :space")
                .mapValue(Integer.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE)))
                .flatMap(state -> {
                    boolean readable = state.equals(WorkspaceStateEnum.ACTIVE.getValue()) || state.equals(WorkspaceStateEnum.ARCHIVED.getValue());
                    return work.kind() == Kind.PRIVATE ? privateProjection(work, readable, includePrivateBody) : publicProjection(work, readable);
                });
    }

    private Mono<Projection> privateProjection(Work work, boolean readable, boolean includeBody) {
        return scopeSql(work.scope(), """
                SELECT state, title, version, current_revision, author_display, updated_at, created_at FROM arte_article_document
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id
                """).bind("id", work.id()).map((row, metadata) -> new PrivateHead(row.get("state", String.class), row.get("title", String.class),
                row.get("version", Long.class), row.get("current_revision", Long.class), row.get("author_display", String.class),
                row.get("updated_at", Instant.class), row.get("created_at", Instant.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(head -> {
                    if (head.version() < work.sourceVersion()) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    if (!readable || !"ACTIVE".equals(head.state())) {
                        return Mono.just(new Projection(work.scope(), work.kind(), work.id(), head.version(), head.revision(), List.of(), null, publicTags));
                    }
                    return scopeSql(work.scope(), """
                            SELECT plain_text, metadata_snapshot FROM arte_article_revision
                            WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :id AND revision_no = :revision
                            """).bind("id", work.id()).bind("revision", head.revision())
                            .map((row, metadata) -> new RevisionText(row.get("plain_text", String.class), row.get("metadata_snapshot", String.class)))
                            .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                            .flatMap(text -> facets(work, head, text.body()).map(facets ->
                                    new Projection(work.scope(), work.kind(), work.id(), head.version(), head.revision(),
                                            List.of(text.view(head.title(), includeBody)), facets, publicTags)));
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
                        ArticleJdbcStore.characterCount(body), tags.stream().map(TagRow::id).filter(Objects::nonNull).toList(),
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
     * 站内文章的当前版本和筛选元数据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:42 ✾
     */
    private record PrivateHead(String state, String title, long version, long revision, String author, Instant updated, Instant created) {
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
            var snapshot = ArticleJdbcStore.readRevisionMetadata(metadata);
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
