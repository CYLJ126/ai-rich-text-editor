package com.arte.app.platform.article;

import com.arte.article.application.ArticleDeliveryService;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.spi.ArticleDeliveryPolicy.EffectiveRules;
import com.arte.article.spi.ArticleDeliveryPolicy.Rule;
import com.arte.article.spi.ArticleReadSessionExchange;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;

/**
 * 使用 R2DBC 签发匿名文章阅读会话并批量清理过期会话。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:27 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.collaboration", name = "enabled", havingValue = "true")
public final class R2dbcArticleReadSessionExchange implements ArticleReadSessionExchange {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration SESSION_TTL = Duration.ofMinutes(10);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final Clock clock = Clock.systemUTC();

    public R2dbcArticleReadSessionExchange(DatabaseClient database, PublicTransactionRunner transactions) {
        this.database = database;
        this.transactions = transactions;
    }

    @Override
    public Mono<SessionToken> exchange(String deliveryId, String secret) {
        if (!ArticleDeliveryService.validSecret(secret)) return Mono.error(unavailable());
        return transactions.required(() -> Mono.defer(() -> {
            ArticleContracts.resourceId(deliveryId);
            return database.sql("""
                            SELECT tenant_id, workspace_id, source_kind, source_id, content_generation,
                                   credential_generation, secret_digest, expires_at
                            FROM arte_article_delivery WHERE id = :id AND kind = 'LINK' AND state = 'ACTIVE' FOR UPDATE
                            """).bind("id", deliveryId).map((row, metadata) -> new Link(deliveryId,
                            new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                            row.get("source_kind", String.class), row.get("source_id", String.class),
                            row.get("content_generation", Long.class), row.get("credential_generation", Long.class),
                            row.get("secret_digest", String.class), row.get("expires_at", Instant.class))).one()
                    .filter(link -> link.secretHash() != null && MessageDigest.isEqual(
                            ArticleDeliveryService.digest(secret).getBytes(StandardCharsets.US_ASCII),
                            link.secretHash().getBytes(StandardCharsets.US_ASCII)))
                    .switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable))
                    .flatMap(link -> currentScope(link.scope()).then(Mono.defer(() -> requirePolicy(link)))
                            .then(Mono.defer(() -> requireSource(link)))
                            .then(Mono.defer(() -> requireDeliverableItem(link)))
                            .then(Mono.defer(() -> sign(link))));
        }));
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

    private Mono<Void> requirePolicy(Link link) {
        Scope scope = link.scope();
        return database.sql("""
                        SELECT policy_kind, rules_json FROM arte_article_delivery_policy WHERE tenant_id = :tenant
                        AND ((policy_kind = 'TENANT' AND workspace_id = '')
                            OR (policy_kind = 'WORKSPACE' AND workspace_id = :workspace))
                        """)
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .map((row, metadata) -> Map.entry(row.get("policy_kind", String.class),
                        JSON.readValue(row.get("rules_json", String.class), Rule.class)))
                .all().collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .flatMap(policies -> {
                    var rules = EffectiveRules.intersect(policies.get("TENANT"), policies.get("WORKSPACE")).shareLinks();
                    boolean allowed = rules != null && (link.expiresAt() == null
                            ? rules.allowNoExpiry() : link.expiresAt().isAfter(PlatformTimes.businessNow(clock)));
                    return allowed ? Mono.empty() : Mono.error(unavailable());
                });
    }

    private Mono<Void> requireSource(Link link) {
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

    private Mono<Void> requireDeliverableItem(Link link) {
        return database.sql("""
                        SELECT 1 FROM arte_article_delivery_item item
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
                        LIMIT 1
                        """).bind("tenant", link.scope().tenantId()).bind("workspace", link.scope().workspaceId())
                .bind("id", link.id()).bind("generation", link.contentGeneration()).bind("kind", link.sourceKind())
                .bind("source", link.sourceId()).mapValue(Integer.class).one()
                .switchIfEmpty(Mono.error(R2dbcArticleReadSessionExchange::unavailable)).then();
    }

    private Mono<SessionToken> sign(Link link) {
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
     * 签发时锁定的交付地址、内容代次与凭据代次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 15:27 ✾
     */
    private record Link(String id, Scope scope, String sourceKind, String sourceId, long contentGeneration,
                        long credentialGeneration, String secretHash, Instant expiresAt) {
    }
}
