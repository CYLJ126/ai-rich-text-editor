package com.arte.app.platform.article;

import com.arte.article.application.ArticleDeliveryService;
import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleCollaboration.DeliveredArticle;
import com.arte.article.contract.ArticleCollaboration.DeliveryContent;
import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.spi.ArticlePublicDeliveryQueries;
import com.arte.article.spi.ArticleReadSessionExchange;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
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
import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;

/**
 * 使用 R2DBC 签发匿名阅读会话并读取当前公开交付的正文与附件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:27 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.collaboration", name = "enabled", havingValue = "true")
public final class R2dbcArticleReadSessionExchange implements ArticleReadSessionExchange, ArticlePublicDeliveryQueries {
    private static final Duration SESSION_TTL = Duration.ofMinutes(10);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcArticleDeliveryPolicies policies;
    private final Clock clock;

    public R2dbcArticleReadSessionExchange(DatabaseClient database, PublicTransactionRunner transactions,
                                           @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.clock = clock;
        this.policies = new R2dbcArticleDeliveryPolicies(database);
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
                        ArticleJdbcStore.readRevisionMetadata(row.get("metadata_snapshot", String.class)).title(),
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
                                LEFT JOIN arte_article_folder_membership membership
                                    ON membership.tenant_id = loc.tenant_id AND membership.workspace_id = loc.workspace_id
                                    AND membership.article_id = loc.article_id
                                WHERE loc.tenant_id = item.tenant_id AND loc.workspace_id = item.workspace_id
                                  AND loc.article_id = item.article_id AND loc.folder_id = :source
                                  AND COALESCE(membership.generation, 0) = item.relation_generation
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
