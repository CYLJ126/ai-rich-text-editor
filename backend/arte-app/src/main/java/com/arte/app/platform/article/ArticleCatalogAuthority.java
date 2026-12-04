package com.arte.app.platform.article;

import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import reactor.core.publisher.Mono;

/**
 * 逐请求核验目录 SERVICE 主体、客户端代次和唯一授权空间。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.mcp.oauth", name = "catalog-enabled", havingValue = "true")
public final class ArticleCatalogAuthority {
    private static final String CLIENT = "arte-catalog-check";
    private final DatabaseClient sql;
    private final PublicTransactionRunner transactions;

    public ArticleCatalogAuthority(DatabaseClient sql, PublicTransactionRunner transactions) {
        this.sql = sql;
        this.transactions = transactions;
    }

    public static boolean validClaims(Jwt jwt) {
        return CLIENT.equals(jwt.getClaims().get("client_id")) && "SERVICE".equals(jwt.getClaims().get("arte_actor_kind"))
                && !jwt.hasClaim("arte_grant_id") && epoch(jwt, "arte_service_epoch") != null && epoch(jwt, "arte_client_epoch") != null
                && validIdentifier(jwt.getClaims().get("arte_tenant_id")) && validIdentifier(jwt.getClaims().get("arte_workspace_id"));
    }

    private static boolean validIdentifier(Object value) {
        return value instanceof String id && !id.isBlank() && id.length() <= 256 && id.equals(id.strip());
    }

    private static Long epoch(Jwt jwt, String claim) {
        Object value = jwt.getClaims().get(claim);
        if (value instanceof Integer number && number >= 0) {
            return number.longValue();
        }
        return value instanceof Long number && number >= 0 ? number : null;
    }

    public Mono<Access> authenticate(Jwt jwt) {
        if (!ArticleMcpOAuthProperties.CATALOG_SCOPE.equals(jwt.getClaimAsString("scope"))) {
            return Mono.empty();
        }
        Access access = new Access(new Principal(jwt.getSubject(), PrincipalKindEnum.SERVICE, PrincipalStatusEnum.ACTIVE),
                new Scope(jwt.getClaimAsString("arte_tenant_id"), jwt.getClaimAsString("arte_workspace_id")),
                epoch(jwt, "arte_service_epoch"), epoch(jwt, "arte_client_epoch"), jwt.getExpiresAt());
        return current(access);
    }

    <T> Mono<T> read(Access access, Supplier<Mono<T>> work) {
        return transactions.readOnly(() -> current(access).switchIfEmpty(Mono.error(ArticleMcpGrants.InvalidGrant::new))
                .then(Mono.defer(work))).onErrorMap(ArticleCatalogAuthority::unavailable, error -> new ArticleMcpGrants.AuthorityUnavailable());
    }

    private Mono<Access> current(Access access) {
        if (!access.expiresAt().plusSeconds(30).isAfter(Instant.now())) {
            return Mono.empty();
        }
        return sql.sql("""
                SELECT 1 FROM arte_oauth_catalog_subject s
                JOIN arte_oauth_client_state c ON c.client_id=s.client_id
                JOIN arte_platform_workspace w ON w.tenant_id=s.tenant_id AND w.id=s.workspace_id
                JOIN arte_platform_tenant t ON t.id=s.tenant_id
                WHERE s.subject_id=:subject AND s.client_id=:client AND s.tenant_id=:tenant AND s.workspace_id=:space
                  AND s.enabled=TRUE AND c.enabled=TRUE AND w.state=0 AND t.state=0
                  AND s.security_epoch=:subjectEpoch AND c.disable_epoch=:clientEpoch
                """).bind("subject", access.principal().subjectId()).bind("client", CLIENT)
                .bind("tenant", access.scope().tenantId()).bind("space", access.scope().workspaceId())
                .bind("subjectEpoch", access.serviceEpoch()).bind("clientEpoch", access.clientEpoch())
                .mapValue(Integer.class).one().map(ignored -> access)
                .timeout(Duration.ofSeconds(4)).onErrorMap(ArticleCatalogAuthority::unavailable, error -> new ArticleMcpGrants.AuthorityUnavailable());
    }

    private static boolean unavailable(Throwable error) {
        return error instanceof DataAccessException || error instanceof TransactionException || error instanceof TimeoutException;
    }

    public record Access(Principal principal, Scope scope, long serviceEpoch, long clientEpoch, Instant expiresAt) {}
}
