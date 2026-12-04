package com.arte.app.platform.article;

import com.arte.article.application.ArticleDeliveryService;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleFeedCursor;
import com.arte.article.application.ArticleReadData.Cursor;
import com.arte.article.application.ArticleReadData.KeywordRevision;
import com.arte.article.application.ArticleSearchService;
import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleCollaboration.DeliveredArticle;
import com.arte.article.contract.ArticleCollaboration.DeliveryContent;
import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch;
import com.arte.article.contract.ArticleSearch.PublicMatch;
import com.arte.article.contract.ArticleSearch.PublicResults;
import com.arte.article.spi.ArticlePublicDeliveryQueries;
import com.arte.article.spi.ArticleReadSessionExchange;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleSearchIndex.Ref;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.article.infrastructure.ArticleSearchStore.INITIAL_GENERATION;

/**
 * 使用 R2DBC 签发匿名阅读会话并读取当前公开交付的正文与附件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:27 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
public final class R2dbcArticleReadSessionExchange implements ArticleReadSessionExchange, ArticlePublicDeliveryQueries {
    private static final Duration SESSION_TTL = Duration.ofMinutes(10);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcArticleDeliveryPolicies policies;
    private final Clock clock;
    private final ArticleFeedCursor publicCursors;
    private final ObjectProvider<ArticleSearchIndex> searchIndexes;

    public R2dbcArticleReadSessionExchange(DatabaseClient database, PublicTransactionRunner transactions, Clock clock) {
        this(database, transactions, clock, false, null, null);
    }

    public R2dbcArticleReadSessionExchange(DatabaseClient database, PublicTransactionRunner transactions, Clock clock,
                                           boolean searchEnabled, String cursorKey) {
        this(database, transactions, clock, searchEnabled, cursorKey, null);
    }

    @Autowired
    public R2dbcArticleReadSessionExchange(DatabaseClient database, PublicTransactionRunner transactions,
                                           @Qualifier("platformWorkspaceClock") Clock clock,
                                           @Value("${arte.article.search.cursor-key:}") String cursorKey,
                                           ObjectProvider<ArticleSearchIndex> searchIndexes) {
        this(database, transactions, clock, true, cursorKey, searchIndexes);
    }

    public R2dbcArticleReadSessionExchange(DatabaseClient database, PublicTransactionRunner transactions, Clock clock,
                                           boolean searchEnabled, String cursorKey, ObjectProvider<ArticleSearchIndex> searchIndexes) {
        this.database = database;
        this.transactions = transactions;
        this.clock = clock;
        this.policies = new R2dbcArticleDeliveryPolicies(database);
        this.publicCursors = new ArticleFeedCursor(searchEnabled ? cursorKey : null);
        this.searchIndexes = searchIndexes;
    }

    @Override
    public Mono<PublicResults> searchPublic(String keyword, String cursor, int limit) {
        return searchPublic(keyword, cursor, limit, false);
    }

    @Override
    public Mono<PublicResults> searchPublic(String keyword, String cursor, int limit, boolean indexed) {
        return Mono.defer(() -> {
            var checked = ArticleSearch.checkedKeyword(keyword);
            var index = indexed && searchIndexes != null ? searchIndexes.getIfAvailable() : null;
            return listPublic(checked, cursor, limit, index).onErrorResume(ArticleFailure.class,
                    failure -> index != null && failure.code() == INDEX_NOT_READY ? listPublic(checked, cursor, limit, null) : Mono.error(failure));
        });
    }

    @Override
    public Mono<PublicResults> recentPublic(String cursor, int limit) {
        return Mono.defer(() -> listPublic(null, cursor, limit, null));
    }

    private Mono<PublicResults> listPublic(String keyword, String cursor, int limit, ArticleSearchIndex index) {
        if (limit < 1 || limit > 50) return Mono.error(new IllegalArgumentException("invalid public search limit"));
        String binding = DefaultCommandExecutor.digest(keyword == null ? List.of("public-recent", Integer.toString(limit))
                : List.of("public", keyword, Integer.toString(limit)));
        var after = publicCursors.decode(cursor, binding, List.of());
        var selected = new ArrayList<PublicMatch>();
        return index == null ? transactions.readOnly(() -> publicPage(keyword, binding, after, limit, 0, selected, null))
                : publicPage(keyword, binding, after, limit, 0, selected, index);
    }

    private Mono<PublicResults> publicPage(String keyword, String binding, Cursor after, int limit, int batch,
                                           List<PublicMatch> selected, ArticleSearchIndex index) {
        boolean recent = keyword == null;
        int window = recent ? 50 : 20;
        int maxBatches = recent ? 8 : 4;
        var rows = index == null ? publicationCandidates(recent, after, window, false)
                : transactions.readOnly(() -> publicationCandidates(false, after, window, true));
        return rows.flatMap(candidates -> {
            if (candidates.isEmpty()) return Mono.just(new PublicResults(List.copyOf(selected), null, false));
            var verified = index == null ? Mono.just(Set.<Ref>of()) : indexMatches(index, candidates, keyword);
            return verified.flatMap(indexed -> {
                Supplier<Mono<List<Map.Entry<Cursor, PublicMatch>>>> page = () -> Flux.fromIterable(candidates)
                        .filter(position -> index == null || indexed.contains(new Ref(position.cursor().articleId(), position.contentGeneration())))
                        .concatMap(position -> publicMatch(position, keyword).map(match -> Map.entry(position.cursor(), match)), 1)
                        .take(limit - selected.size()).collectList();
                return index == null ? page.get() : transactions.readOnly(page);
            }).flatMap(matches -> {
                matches.forEach(match -> selected.add(match.getValue()));
                boolean filled = selected.size() == limit;
                boolean fullBatch = candidates.size() == window;
                var lastCandidate = candidates.getLast().cursor();
                var last = filled ? matches.getLast().getKey() : lastCandidate;
                if (!filled && fullBatch && batch + 1 < maxBatches) {
                    return publicPage(keyword, binding, last, limit, batch + 1, selected, index);
                }
                boolean hasMore = fullBatch || filled && !last.equals(lastCandidate);
                String next = hasMore ? publicCursors.encode(last, binding, List.of()) : null;
                return Mono.just(new PublicResults(List.copyOf(selected), next, !filled && fullBatch));
            });
        });
    }

    private Mono<List<PublicationPosition>> publicationCandidates(boolean recent, Cursor after, int limit, boolean indexed) {
        var sql = new StringBuilder(indexed ? """
                SELECT d.id, d.published_at, d.tenant_id, d.workspace_id, d.content_generation, s.active_generation
                FROM arte_article_delivery d LEFT JOIN arte_article_search_scope s ON s.tenant_id = d.tenant_id AND s.workspace_id = d.workspace_id
                """ : "SELECT d.id, d.published_at FROM arte_article_delivery d ");
        sql.append("WHERE d.kind = 'PUBLICATION' AND d.state = 'ACTIVE'");
        if (recent) {
            sql.append(" AND d.published_at IS NOT NULL");
            if (after != null) sql.append(" AND (d.published_at < :time OR (d.published_at = :time AND d.id < :after))");
            sql.append(" ORDER BY d.published_at DESC, d.id DESC");
        } else {
            sql.append(" AND d.id > :after ORDER BY d.id");
        }
        var statement = database.sql(sql.append(" LIMIT :limit").toString()).bind("limit", limit);
        if (!recent || after != null) statement = statement.bind("after", after == null ? "" : after.articleId());
        if (recent && after != null) statement = statement.bind("time", after.updatedAt());
        return statement.map((row, metadata) -> {
            var cursor = new Cursor(recent ? row.get("published_at", Instant.class) : Instant.EPOCH, row.get("id", String.class));
            if (!indexed) return new PublicationPosition(cursor, null, 0, null);
            var scope = new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class));
            var active = row.get("active_generation", String.class);
            return new PublicationPosition(cursor, scope, row.get("content_generation", Long.class),
                    active == null ? INITIAL_GENERATION : active);
        }).all().collectList();
    }

    private Mono<Set<Ref>> indexMatches(ArticleSearchIndex index, List<PublicationPosition> candidates, String keyword) {
        return Mono.defer(() -> {
            var byScope = candidates.stream().collect(Collectors.groupingBy(PublicationPosition::indexedScope));
            if (byScope.size() > 8) throw new ArticleFailure(INDEX_NOT_READY);
            return Flux.fromIterable(byScope.entrySet()).concatMap(group -> {
                var positions = group.getValue();
                return index.matchReactive(positions.getFirst().activeIndex(), ArticleSearch.Kind.PUBLIC, group.getKey(),
                        positions.stream().map(item -> item.cursor().articleId()).toList(), keyword);
            }, 1).flatMapIterable(matches -> matches).collect(Collectors.toSet());
        }).onErrorMap(RuntimeException.class, failure -> new ArticleFailure(INDEX_NOT_READY));
    }

    private Mono<PublicMatch> publicMatch(PublicationPosition position, String keyword) {
        var publication = position.cursor().articleId();
        return authorizedDelivery(DeliveryKind.PUBLICATION, publication, null).filter(delivery -> position.indexedScope() == null
                || (position.indexedScope().equals(delivery.scope()) && position.contentGeneration() == delivery.contentGeneration())).flatMap(delivery -> {
            if (keyword == null) {
                return visibleItems(delivery, null, true).singleOrEmpty().flatMap(item -> publicRevision(delivery, item, ""))
                        .map(revision -> ArticleSearchService.publicMatch(publication, revision));
            }
            var normalized = keyword.toLowerCase(Locale.ROOT);
            return visibleItems(delivery, null, false).collectList().flatMapMany(Flux::fromIterable)
                    .concatMap(item -> publicRevision(delivery, item, keyword), 1)
                    .filter(revision -> revision.bodyOffset() > 0 || revision.title().toLowerCase(Locale.ROOT).contains(normalized))
                    .next().map(revision -> ArticleSearchService.publicMatch(publication, revision));
        }).onErrorResume(ArticleFailure.class, failure -> failure.code() == NOT_FOUND || failure.code() == ACCESS_DENIED
                ? Mono.empty() : Mono.error(failure));
    }

    /**
     * 公开检索排序位置及索引候选的空间和内容代次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 11:04 ✾
     */
    private record PublicationPosition(Cursor cursor, Scope indexedScope, long contentGeneration, String activeIndex) {
    }

    private Mono<KeywordRevision> publicRevision(DeliveryRow delivery, VisibleItem item, String keyword) {
        return database.sql("""
                SELECT metadata_snapshot, LOCATE(LOWER(:keyword), LOWER(COALESCE(plain_text, ''))) AS matched_at,
                       SUBSTRING(plain_text, GREATEST(1, LOCATE(LOWER(:keyword), LOWER(plain_text)) - 35), 150) AS excerpt
                FROM arte_article_revision WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article AND revision_no = :revision
                """).bind("keyword", keyword).bind("tenant", delivery.scope().tenantId()).bind("workspace", delivery.scope().workspaceId())
                .bind("article", item.articleId()).bind("revision", item.revisionNo())
                .map((row, metadata) -> new KeywordRevision(item.articleId(), item.revisionNo(),
                        ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class)).title(),
                        row.get("matched_at", Integer.class), row.get("excerpt", String.class))).one();
    }

    @Override
    public Mono<SessionToken> exchange(String deliveryId, String secret) {
        if (!ArticleDeliveryService.validSecret(secret)) return Mono.error(unavailable());
        return transactions.required(() -> activeDelivery(DeliveryKind.LINK, deliveryId, true)
                .filter(link -> link.secretHash() != null && MessageDigest.isEqual(
                        ArticleDeliveryService.digest(secret).getBytes(StandardCharsets.US_ASCII),
                        link.secretHash().getBytes(StandardCharsets.US_ASCII)))
                .switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable))
                .flatMap(link -> requireLive(link).thenMany(visibleItems(link, null, true)).singleOrEmpty()
                        .switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable))
                        .then(Mono.defer(() -> sign(link)))));
    }

    @Override
    public Mono<DeliveryContent> content(DeliveryKind kind, String id, String token) {
        return transactions.readOnly(() -> authorizedDelivery(kind, id, token).flatMap(delivery ->
                visibleItems(delivery, null, false).collectList().filter(items -> !items.isEmpty())
                        .switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable))
                        .flatMapMany(Flux::fromIterable).concatMap(item -> render(delivery, item), 1).collectList()
                        .map(items -> new DeliveryContent(id, delivery.contentGeneration(), items, delivery.allowCopy()))));
    }

    Mono<CatalogPage> catalogPage(Scope scope, String binding, int limit, String cursor) {
        Cursor after = publicCursors.decode(cursor, binding, List.of(scope));
        return catalogEgress(scope).filter(Boolean::booleanValue).flatMapMany(ignored -> database.sql("""
                        SELECT MAX(d.id) AS publication_id, d.source_id
                        FROM arte_article_delivery d JOIN arte_article_delivery_item i ON i.tenant_id=d.tenant_id
                             AND i.workspace_id=d.workspace_id AND i.delivery_id=d.id AND i.content_generation=d.content_generation
                             AND i.article_id=d.source_id AND i.revoked=FALSE
                        WHERE d.tenant_id=:tenant AND d.workspace_id=:workspace AND d.source_kind='article'
                          AND d.kind='PUBLICATION' AND d.state='ACTIVE' AND d.source_id > :after
                        GROUP BY d.source_id ORDER BY d.source_id LIMIT 200
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .bind("after", after == null ? "" : after.articleId())
                .map(row -> row.get("publication_id", String.class)).all())
                .concatMap(id -> catalogItem(scope, id), 1).take(limit + 1L).collectList().map(items -> {
                    List<CatalogItem> page = List.copyOf(items.subList(0, Math.min(items.size(), limit)));
                    String next = items.size() > limit ? publicCursors.encode(new Cursor(Instant.EPOCH, page.getLast().articleId()),
                            binding, List.of(scope)) : null;
                    return new CatalogPage(page, next, List.copyOf(items));
                });
    }

    Mono<Void> requireCatalogDelivery(Scope scope, List<CatalogItem> visible) {
        if (visible.isEmpty()) {
            return Mono.empty();
        }
        return catalogEgress(scope).filter(Boolean::booleanValue).switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable))
                .thenMany(Flux.fromIterable(visible).concatMap(item -> catalogItem(scope, item.publication())
                        .filter(item::equals).switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable)), 1)).then();
    }

    private Mono<Boolean> catalogEgress(Scope scope) {
        return database.sql("""
                SELECT 1 FROM arte_platform_tenant_policy t JOIN arte_platform_workspace_policy w ON w.tenant_id=t.tenant_id
                WHERE t.tenant_id=:tenant AND w.workspace_id=:workspace
                  AND JSON_CONTAINS(t.rules, JSON_QUOTE('article'), '$.egressTypes')
                  AND JSON_CONTAINS(w.rules, JSON_QUOTE('article'), '$.egressTypes')
                """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .mapValue(Integer.class).one().hasElement();
    }

    private Mono<CatalogItem> catalogItem(Scope scope, String publication) {
        return authorizedDelivery(DeliveryKind.PUBLICATION, publication, null)
                .filter(delivery -> scope.equals(delivery.scope()) && "article".equals(delivery.sourceKind()))
                .flatMap(delivery -> visibleItems(delivery, delivery.sourceId(), true).singleOrEmpty()
                        .flatMap(item -> database.sql("""
                                SELECT metadata_snapshot FROM arte_article_revision
                                WHERE tenant_id=:tenant AND workspace_id=:workspace AND article_id=:id AND revision_no=:revision
                                """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                                .bind("id", item.articleId()).bind("revision", item.revisionNo()).mapValue(String.class).one()
                                .map(metadata -> new CatalogItem(publication, delivery.contentGeneration(), item.articleId(),
                                        ArticleDocumentCodec.readRevisionMetadata(metadata).title()))))
                .onErrorResume(ArticleFailure.class, failure -> failure.code() == NOT_FOUND || failure.code() == ACCESS_DENIED
                        ? Mono.empty() : Mono.error(failure));
    }

    record CatalogItem(String publication, long generation, String articleId, String title) {}

    record CatalogPage(List<CatalogItem> entries, String nextCursor, List<CatalogItem> visible) {}

    @Override
    public Mono<Binary> publicAttachment(DeliveryKind kind, String id, String token, long generation,
                                        String articleId, String attachmentId) {
        return transactions.readOnly(() -> authorizedDelivery(kind, id, token).flatMap(delivery -> {
            if (delivery.contentGeneration() != generation) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
            return visibleItems(delivery, articleId, true).singleOrEmpty()
                    .switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable))
                    .then(Mono.defer(() -> assets(delivery, articleId, """
                                    SELECT media_type, payload FROM arte_article_delivery_asset
                                    WHERE delivery_id = :id AND content_generation = :generation
                                      AND article_id = :article AND attachment_id = :attachment
                                    """).bind("attachment", attachmentId)
                            .map((row, metadata) -> new Binary("article-image", row.get("media_type", String.class), row.get("payload", byte[].class)))
                            .one().switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable))));
        }));
    }

    private Mono<DeliveryRow> authorizedDelivery(DeliveryKind kind, String id, String token) {
        return activeDelivery(kind, id, false).flatMap(delivery -> requireLive(delivery)
                .then(Mono.defer(() -> authorizeSession(delivery, token))).thenReturn(delivery));
    }

    private Mono<DeliveryRow> activeDelivery(DeliveryKind kind, String id, boolean lock) {
        ArticleContracts.resourceId(id);
        return database.sql("""
                        SELECT tenant_id, workspace_id, source_kind, source_id, content_generation,
                               credential_generation, secret_digest, expires_at, allow_copy
                        FROM arte_article_delivery WHERE id = :id AND kind = :kind AND state = 'ACTIVE'
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", id).bind("kind", kind.name())
                .map((row, metadata) -> new DeliveryRow(id, kind,
                        new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                        row.get("source_kind", String.class), row.get("source_id", String.class),
                        row.get("content_generation", Long.class), row.get("credential_generation", Long.class),
                        row.get("secret_digest", String.class), row.get("expires_at", Instant.class),
                        Boolean.TRUE.equals(row.get("allow_copy", Boolean.class)))).one()
                .switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable));
    }

    private Mono<Void> requireLive(DeliveryRow delivery) {
        return currentScope(delivery.scope()).then(Mono.defer(() -> requirePolicy(delivery)))
                .then(Mono.defer(() -> requireSource(delivery)));
    }

    private Mono<Void> authorizeSession(DeliveryRow delivery, String token) {
        if (delivery.kind() == DeliveryKind.PUBLICATION) return Mono.empty();
        if (!ArticleDeliveryService.validSecret(token)) return Mono.error(unavailable());
        return database.sql("""
                        SELECT 1 FROM arte_article_link_session WHERE delivery_id = :id AND token_digest = :digest
                          AND credential_generation = :generation AND expires_at > :now
                        """).bind("id", delivery.id()).bind("digest", ArticleDeliveryService.digest(token))
                .bind("generation", delivery.credentialGeneration()).bind("now", PlatformTimes.businessNow(clock))
                .mapValue(Integer.class).one().switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable)).then();
    }

    private Mono<DeliveredArticle> render(DeliveryRow delivery, VisibleItem item) {
        return database.sql("""
                        SELECT canonical_json, metadata_snapshot FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article AND revision_no = :revision
                        """).bind("tenant", delivery.scope().tenantId()).bind("workspace", delivery.scope().workspaceId())
                .bind("article", item.articleId()).bind("revision", item.revisionNo())
                .map((row, metadata) -> new DeliveredArticle(item.articleId(), item.revisionNo(),
                        ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class)).title(),
                        item.author(), row.get("canonical_json", String.class), List.of())).one()
                .switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable))
                .flatMap(snapshot -> assets(delivery, item.articleId(), """
                                SELECT attachment_id FROM arte_article_delivery_asset
                                WHERE delivery_id = :id AND content_generation = :generation AND article_id = :article ORDER BY attachment_id
                                """).mapValue(String.class).all().collectList()
                        .map(attachments -> new DeliveredArticle(snapshot.articleId(), snapshot.revisionNo(), snapshot.title(),
                                snapshot.author(), snapshot.canonicalJson(), attachments)));
    }

    private DatabaseClient.GenericExecuteSpec assets(DeliveryRow delivery, String article, String sql) {
        return database.sql(sql).bind("id", delivery.id()).bind("generation", delivery.contentGeneration()).bind("article", article);
    }

    @Scheduled(fixedDelay = 60000)
    public Mono<Void> cleanSessions() {
        return transactions.required(() -> database.sql("""
                        DELETE FROM arte_article_link_session WHERE expires_at <= :cutoff LIMIT 200
                        """).bind("cutoff", PlatformTimes.businessNow(clock)).then());
    }

    private Mono<Void> currentScope(Scope scope) {
        return database.sql("""
                        SELECT 1 FROM arte_platform_workspace workspace
                        JOIN arte_platform_tenant tenant ON tenant.id = workspace.tenant_id
                        WHERE workspace.tenant_id = :tenant AND workspace.id = :workspace
                          AND tenant.state = :tenantState AND workspace.state IN (:workspaceStates)
                        """)
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .bind("tenantState", TenantStateEnum.ACTIVE.getValue())
                .bind("workspaceStates", List.of(WorkspaceStateEnum.ACTIVE.getValue(), WorkspaceStateEnum.ARCHIVED.getValue()))
                .mapValue(Integer.class).one().switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable)).then();
    }

    private Mono<Void> requirePolicy(DeliveryRow link) {
        return policies.read(link.scope(), false)
                .flatMap(current -> {
                    if (link.kind() == DeliveryKind.PUBLICATION) {
                        return link.expiresAt() == null && current.effective().publicPublication()
                                ? Mono.empty() : Mono.error(unavailable());
                    }
                    var rules = current.effective().shareLinks();
                    boolean allowed = rules != null && (link.expiresAt() == null
                            ? rules.allowNoExpiry() : link.expiresAt().isAfter(PlatformTimes.businessNow(clock)));
                    return allowed ? Mono.empty() : Mono.error(unavailable());
                });
    }

    private Mono<Void> requireSource(DeliveryRow link) {
        String select = switch (link.sourceKind()) {
            case "article" -> """
                    SELECT 1 FROM arte_article_document WHERE tenant_id = :tenant AND workspace_id = :workspace
                    AND id = :source AND state = 'ACTIVE' AND access_restriction_mode = 'UNRESTRICTED'
                    """;
            case "article-folder" -> """
                    SELECT 1 FROM arte_article_folder WHERE tenant_id = :tenant AND workspace_id = :workspace
                    AND id = :source AND state = 'ACTIVE'
                    """;
            case "collection" -> """
                    SELECT 1 FROM arte_article_collection WHERE tenant_id = :tenant AND workspace_id = :workspace
                    AND id = :source AND state = 'ACTIVE'
                    """;
            default -> throw unavailable();
        };
        return database.sql(select).bind("tenant", link.scope().tenantId()).bind("workspace", link.scope().workspaceId())
                .bind("source", link.sourceId()).mapValue(Integer.class).one()
                .switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable)).then();
    }

    private Flux<VisibleItem> visibleItems(DeliveryRow link, String articleId, boolean single) {
        var selection = database.sql("""
                        SELECT item.article_id, item.revision_no, article.author_display FROM arte_article_delivery_item item
                        JOIN arte_article_document article ON article.id = item.article_id
                            AND article.tenant_id = item.tenant_id AND article.workspace_id = item.workspace_id
                        WHERE item.tenant_id = :tenant AND item.workspace_id = :workspace
                          AND item.delivery_id = :id AND item.content_generation = :generation AND item.revoked = FALSE
                          AND article.state = 'ACTIVE' AND article.access_restriction_mode = 'UNRESTRICTED'
                          AND (item.relation_generation IS NULL OR
                            (:kind = 'article-folder' AND EXISTS (
                                SELECT 1 FROM arte_article_location loc
                                WHERE loc.tenant_id = item.tenant_id AND loc.workspace_id = item.workspace_id
                                  AND loc.article_id = item.article_id AND loc.folder_id = :source
                                  AND loc.membership_generation = item.relation_generation
                            )) OR
                            (:kind <> 'article-folder' AND EXISTS (
                                SELECT 1 FROM arte_article_collection_item relation
                                JOIN arte_article_collection collection
                                  ON collection.id = relation.collection_id AND collection.tenant_id = relation.tenant_id
                                  AND collection.workspace_id = relation.workspace_id AND collection.state = 'ACTIVE'
                                WHERE relation.tenant_id = item.tenant_id AND relation.workspace_id = item.workspace_id
                                  AND relation.article_id = item.article_id AND relation.collection_id = :source
                                  AND relation.active_slot = 1 AND relation.relation_generation = item.relation_generation
                            )))
                        """ + (articleId == null ? "" : " AND item.article_id = :article")
                        + " ORDER BY item.position_no, item.article_id" + (single ? " LIMIT 1" : ""))
                .bind("tenant", link.scope().tenantId()).bind("workspace", link.scope().workspaceId())
                .bind("id", link.id()).bind("generation", link.contentGeneration()).bind("kind", link.sourceKind())
                .bind("source", link.sourceId());
        if (articleId != null) selection = selection.bind("article", articleId);
        return selection.map((row, metadata) -> new VisibleItem(
                        row.get("article_id", String.class), row.get("revision_no", Long.class), row.get("author_display", String.class))).all();
    }

    private Mono<SessionToken> sign(DeliveryRow link) {
        Instant now = PlatformTimes.businessNow(clock);
        Instant until = now.plus(SESSION_TTL);
        if (link.expiresAt() != null && link.expiresAt().isBefore(until)) until = link.expiresAt();
        if (!until.isAfter(now)) return Mono.error(unavailable());
        String token = ArticleDeliveryService.randomSecret();
        return database.sql("""
                        INSERT INTO arte_article_link_session (token_digest, delivery_id, credential_generation, expires_at)
                        VALUES (:digest, :id, :generation, :expires)
                        """).bind("digest", ArticleDeliveryService.digest(token)).bind("id", link.id())
                .bind("generation", link.credentialGeneration()).bind("expires", until).fetch().rowsUpdated()
                .filter(count -> count == 1).switchIfEmpty(Mono.error(() -> new IllegalStateException("Reading session was not stored")))
                .thenReturn(new SessionToken(token, Duration.between(now, until)));
    }

    private static ArticleFailure unavailable() {
        return new ArticleFailure(NOT_FOUND);
    }

    /**
     * 当前快照的交付地址、内容代次与凭据代次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 17:27 ✾
     */
    private record DeliveryRow(String id, DeliveryKind kind, Scope scope, String sourceKind, String sourceId, long contentGeneration,
                               long credentialGeneration, String secretHash, Instant expiresAt, boolean allowCopy) {
    }

    /**
     * 通过交付范围及来源代次校验的文章条目。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 17:27 ✾
     */
    private record VisibleItem(String articleId, long revisionNo, String author) {
    }
}
