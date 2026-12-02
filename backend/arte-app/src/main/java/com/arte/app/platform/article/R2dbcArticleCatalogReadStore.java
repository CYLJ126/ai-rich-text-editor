package com.arte.app.platform.article;

import com.arte.article.application.ArticleFeedCursor.CatalogCursor;
import com.arte.article.application.ArticleOrganizationService;
import com.arte.article.application.ArticleReadData;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.FeedView;
import com.arte.article.contract.ArticleOrganization.Folder;
import com.arte.article.contract.ArticleSearch.Filters;
import com.arte.article.contract.ArticleSearch.TagSelection;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleOrganizationStore.CatalogCandidate;
import com.arte.core.pojo.platform.Scope;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;

/**
 * 读取目录、个人视图与文章定位的候选记录，供应用层复核当前权限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:15 ✾
 */
final class R2dbcArticleCatalogReadStore {
    private static final String SEARCH_CATALOG = """
             AND EXISTS (SELECT 1 FROM arte_article_location l WHERE l.tenant_id = d.tenant_id AND l.workspace_id = d.workspace_id
                         AND l.article_id = d.id AND l.folder_id = :catalog)
            """;

    private final DatabaseClient database;
    private final boolean publicTags;

    R2dbcArticleCatalogReadStore(DatabaseClient database, boolean publicTags) {
        this.database = database;
        this.publicTags = publicTags;
    }

    Mono<Target> locate(String articleId) {
        return database.sql("""
                        SELECT tenant_id, workspace_id FROM arte_article_document WHERE id = :article
                        """).bind("article", articleId).map((row, metadata) ->
                        new Target(new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)), articleId)).one();
    }

    Mono<List<FeedCandidate>> feed(List<Scope> scopes, FeedView view, String subject, String tag, TagSelection selection,
                                                     Filters filters, ArticleReadData.Cursor after, int limit, Set<Target> targets) {
        String order = switch (view) {
            case RECENT -> "p.read_at";
            case FAVORITES -> "p.favorite_at";
            default -> "d.updated_at";
        };
        boolean personal = view == FeedView.RECENT || view == FeedView.FAVORITES;
        StringBuilder sql = new StringBuilder("""
                SELECT d.id, d.tenant_id, d.workspace_id, d.title, d.author_display, d.updated_by, d.version, d.current_revision,
                       d.updated_at,
                """).append(order).append(" AS feed_time FROM arte_article_document d");
        if (personal) {
            sql.append(" JOIN arte_article_personal p ON p.tenant_id = d.tenant_id AND p.workspace_id = d.workspace_id")
                    .append(" AND p.article_id = d.id AND p.subject_id = :actor AND ").append(order).append(" IS NOT NULL");
        }
        sql.append(" WHERE d.state = 'ACTIVE'");
        if (view == FeedView.CREATED) {
            sql.append(" AND d.created_by = :actor");
        }
        if (view == FeedView.SHARED) {
            sql.append(" AND d.created_by <> :actor");
        }
        if (selection != null) {
            sql.append(" AND d.tenant_id = :tagTenant AND d.workspace_id = :tagWorkspace").append(feedTagPredicate("t.id = :tagId"));
        }
        if (tag != null) {
            sql.append(feedTagPredicate("t.normalized_name = :tagName"));
        }
        String author = filters == null ? null : filters.author();
        String catalog = filters == null ? null : filters.catalogId();
        if (author != null) {
            sql.append(" AND d.author_display = :author");
        }
        if (catalog != null) {
            sql.append(SEARCH_CATALOG);
        }
        Map<String, String> tags = publicTags ? searchTagFilters(sql, filters, false) : Map.<String, String>of();
        if (!scopes.isEmpty()) {
            sql.append(" AND (d.tenant_id, d.workspace_id) IN (:scopes)");
        }
        if (!targets.isEmpty()) {
            sql.append(" AND (d.tenant_id, d.workspace_id, d.id) IN (:targets)");
        }
        if (after != null) {
            sql.append(" AND (").append(order).append(" < :time OR (")
                    .append(order).append(" = :time AND d.id < :afterId))");
        }
        sql.append(" ORDER BY ").append(order).append(" DESC, d.id DESC LIMIT :limit");
        DatabaseClient.GenericExecuteSpec statement = database.sql(sql.toString()).bind("limit", limit);
        if (personal || view == FeedView.CREATED || view == FeedView.SHARED) {
            statement = statement.bind("actor", subject);
        }
        if (selection != null) {
            statement = statement.bind("tagTenant", selection.scope().tenantId()).bind("tagWorkspace", selection.scope().workspaceId())
                    .bind("tagId", selection.tagId());
        }
        if (tag != null) {
            statement = statement.bind("tagName", tag);
        }
        if (author != null) {
            statement = statement.bind("author", author);
        }
        if (catalog != null) {
            statement = statement.bind("catalog", catalog);
        }
        if (!tags.isEmpty()) {
            statement = statement.bindValues(tags);
        }
        if (!scopes.isEmpty()) {
            statement = statement.bind("scopes", scopes.stream()
                    .map(scope -> new Object[]{scope.tenantId(), scope.workspaceId()}).toList());
        }
        if (!targets.isEmpty()) {
            statement = statement.bind("targets", targets.stream()
                    .map(target -> new Object[]{target.scope().tenantId(), target.scope().workspaceId(), target.articleId()}).toList());
        }
        if (after != null) {
            statement = statement.bind("time", after.updatedAt()).bind("afterId", after.articleId());
        }
        return statement.map((row, metadata) -> new FeedCandidate(new Summary(
                new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)), row.get("id", String.class),
                row.get("title", String.class), row.get("author_display", String.class), row.get("updated_by", String.class),
                row.get("version", Long.class), row.get("current_revision", Long.class), row.get("updated_at", Instant.class), null),
                row.get("feed_time", Instant.class))).all().collectList();
    }

    Mono<List<CatalogCandidate>> catalogCandidates(CatalogCursor cursor, int limit) {
        String sql = cursor.articles() ? """
                SELECT d.tenant_id, d.workspace_id, d.id, l.folder_id AS parent_id, l.article_id AS placed_id
                FROM arte_article_document d LEFT JOIN arte_article_location l ON l.tenant_id = d.tenant_id
                  AND l.workspace_id = d.workspace_id AND l.article_id = d.id
                WHERE d.id > :after AND d.state = 'ACTIVE' ORDER BY d.id LIMIT :limit
                """ : """
                SELECT tenant_id, workspace_id, id, parent_id, id AS placed_id FROM arte_article_folder
                WHERE id > :after AND state = 'ACTIVE' ORDER BY id LIMIT :limit
                """;
        return database.sql(sql).bind("after", cursor.id()).bind("limit", limit).map((row, metadata) ->
                new CatalogCandidate(new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                        row.get("id", String.class), row.get("parent_id", String.class), row.get("placed_id", String.class) != null))
                .all().collectList();
    }

    Mono<Folder> catalogFolder(Target target) {
        return scoped(target, """
                        SELECT name, sort_rank, version FROM arte_article_folder
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                        """).map((row, metadata) -> new Folder(target.scope(), target.articleId(), null, row.get("name", String.class),
                        row.get("sort_rank", Long.class), row.get("version", Long.class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Summary> catalogSummary(Target target) {
        return scoped(target, """
                        SELECT title, author_display, updated_by, version, current_revision, updated_at FROM arte_article_document
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                        """).map((row, metadata) -> new Summary(target.scope(), target.articleId(), row.get("title", String.class),
                        row.get("author_display", String.class), row.get("updated_by", String.class), row.get("version", Long.class),
                        row.get("current_revision", Long.class), row.get("updated_at", Instant.class), null))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<List<String>> authorCandidates(List<Scope> scopes, String catalog, String after, int limit) {
        StringBuilder sql = new StringBuilder("SELECT DISTINCT d.author_display FROM arte_article_document d WHERE d.state = 'ACTIVE' AND d.author_display <> ''");
        if (catalog != null) {
            sql.append(SEARCH_CATALOG);
        }
        if (!scopes.isEmpty()) {
            sql.append(" AND (d.tenant_id, d.workspace_id) IN (:scopes)");
        }
        if (after != null) {
            sql.append(" AND d.author_display > :after");
        }
        DatabaseClient.GenericExecuteSpec query = database.sql(sql.append(" ORDER BY d.author_display LIMIT :limit").toString()).bind("limit", limit);
        if (catalog != null) {
            query = query.bind("catalog", catalog);
        }
        if (!scopes.isEmpty()) {
            query = query.bind("scopes", scopes.stream().map(scope -> new Object[]{scope.tenantId(), scope.workspaceId()}).toList());
        }
        if (after != null) {
            query = query.bind("after", after);
        }
        return query.mapValue(String.class).all().collectList();
    }

    Map<String, String> searchTagFilters(StringBuilder sql, Filters filters, boolean exact) {
        if (filters == null) {
            return Map.of();
        }
        Map<String, String> parameters = new LinkedHashMap<String, String>();
        for (String id : filters.tagIds()) {
            String parameter = "facet" + parameters.size();
            sql.append(feedTagPredicate(exact ? "CAST(t.id AS BINARY) = CAST(:" + parameter + " AS BINARY)" : "t.id = :" + parameter));
            parameters.put(parameter, id);
        }
        for (String name : filters.tagNames()) {
            String parameter = "facet" + parameters.size();
            String field = publicTags ? "t.normalized_name" : "t.name";
            sql.append(feedTagPredicate(exact ? "CAST(" + field + " AS BINARY) = CAST(:" + parameter + " AS BINARY)" : field + " = :" + parameter));
            parameters.put(parameter, publicTags ? ArticleOrganizationService.normalizeTag(name) : name);
        }
        return parameters;
    }

    private static String feedTagPredicate(String filter) {
        return " " + """
                 AND EXISTS (SELECT 1 FROM arte_platform_resource_tag dt JOIN arte_platform_tag t
                 ON t.tenant_id = dt.tenant_id AND t.workspace_id = dt.workspace_id AND t.id = dt.tag_id
                 WHERE dt.tenant_id = d.tenant_id AND dt.workspace_id = d.workspace_id
                   AND dt.resource_id = d.id AND dt.resource_type = 'article' AND
                 """ + filter + ")";
    }

    /**
     * 文章候选与当前视图采用的排序时间。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 12:38 ✾
     */
    record FeedCandidate(Summary summary, Instant time) { }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }
}
