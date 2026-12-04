package com.arte.app.platform.article;

import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.PublicTransactionRunner;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.dao.DataAccessException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import reactor.core.publisher.Mono;

/**
 * 从权威 MySQL 读取文章 OAuth 授权和当前身份，交付前重新核验同一笔授权。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Component
@ConditionalOnExpression("${arte.article.mcp.oauth.enabled:false} || ${arte.article.mcp.oauth.tools-enabled:false}")
public final class ArticleMcpGrants {
    private static final Logger LOG = LoggerFactory.getLogger(ArticleMcpGrants.class);
    private static final Duration LOOKUP_TIMEOUT = Duration.ofSeconds(4);
    private final DatabaseClient sql;
    private final PublicTransactionRunner transactions;

    public ArticleMcpGrants(DatabaseClient sql, PublicTransactionRunner transactions) {
        this.sql = sql;
        this.transactions = transactions;
    }

    public Mono<Grant> authenticate(Jwt token) {
        return current(new TokenFacts(token.getClaimAsString("arte_grant_id"), token.getSubject(),
                token.getClaimAsString("client_id"), token.getAudience().getFirst(), token.getClaimAsString("scope"),
                token.getExpiresAt()));
    }

    public Mono<Grant> current(TokenFacts facts) {
        return lookup(facts).timeout(LOOKUP_TIMEOUT).onErrorMap(ArticleMcpGrants::authorityFailure, this::unavailable);
    }

    <T> Mono<T> read(Grant earlier, Function<Grant, Mono<T>> work) {
        return transactions.readOnly(() -> current(earlier.facts())
                .filter(current -> current.scope().equals(earlier.scope()))
                .switchIfEmpty(Mono.error(InvalidGrant::new)).flatMap(work))
                .onErrorMap(ArticleMcpGrants::authorityFailure, this::unavailable);
    }

    private Mono<Grant> lookup(TokenFacts facts) {
        return sql.sql("""
                SELECT g.tenant_id, g.workspace_id, g.expires_at, u.user_name
                FROM arte_oauth_grant g
                JOIN arte_oauth_client_state c ON c.client_id = g.client_id
                JOIN arte_platform_principal_identity p ON p.subject_id = g.subject_id AND p.provider = 'arte-rbac'
                JOIN arte_rbac_user u ON u.id = CAST(p.external_user_id AS UNSIGNED)
                     AND p.external_user_id = CAST(u.id AS CHAR CHARACTER SET ascii) AND p.external_created_at = u.create_time
                JOIN arte_platform_tenant t ON t.id = g.tenant_id
                JOIN arte_platform_workspace w ON w.tenant_id = g.tenant_id AND w.id = g.workspace_id
                JOIN arte_platform_tenant_member tm ON tm.tenant_id = g.tenant_id AND tm.subject_id = g.subject_id
                JOIN arte_platform_workspace_member wm ON wm.tenant_id = g.tenant_id AND wm.workspace_id = g.workspace_id
                     AND wm.subject_id = g.subject_id
                WHERE g.grant_id = :id AND g.subject_id = :subject AND g.client_id = :client
                  AND g.resource = :resource AND g.granted_scope = :scope AND g.state = 'ACTIVE'
                  AND g.expires_at > CURRENT_TIMESTAMP(6) AND c.enabled = TRUE AND c.disable_epoch = g.client_epoch
                  AND p.retired_at IS NULL AND u.status = '1' AND u.security_epoch = g.account_epoch
                  AND t.state = 0 AND w.state = 0 AND tm.state = 0 AND wm.state = 0
                  AND tm.generation = g.tenant_generation AND wm.generation = g.workspace_generation
                """).bind("id", facts.id()).bind("subject", facts.subject()).bind("client", facts.client())
                .bind("resource", facts.resource()).bind("scope", facts.scope())
                .map((row, metadata) -> new AuthorityRow(new Scope(row.get("tenant_id", String.class),
                        row.get("workspace_id", String.class)), row.get("expires_at", Instant.class), row.get("user_name", String.class))).one()
                .filter(row -> !facts.expiresAt().isAfter(row.expiresAt()) && facts.expiresAt().plusSeconds(30).isAfter(Instant.now()))
                .map(row -> new Grant(facts, row.scope(), new TrustedActor(
                        new Principal(facts.subject(), PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE), Instant.now()), row.accountName()));
    }

    private static boolean authorityFailure(Throwable failure) {
        return failure instanceof DataAccessException || failure instanceof TransactionException || failure instanceof TimeoutException;
    }

    private AuthorityUnavailable unavailable(Throwable failure) {
        LOG.warn("Article MCP grant authority unavailable type={}", failure.getClass().getSimpleName());
        return new AuthorityUnavailable();
    }

    private record AuthorityRow(Scope scope, Instant expiresAt, String accountName) {}

    public record TokenFacts(String id, String subject, String client, String resource, String scope, Instant expiresAt) {}

    public record Grant(TokenFacts facts, Scope scope, TrustedActor actor, String accountName) {}

    public static final class InvalidGrant extends RuntimeException {
        public InvalidGrant() {
            super("OAuth authorization is no longer active");
        }
    }

    public static final class AuthorityUnavailable extends RuntimeException {
        public AuthorityUnavailable() {
            super("OAuth authorization authority unavailable");
        }
    }
}
