package com.arte.auth;

import java.nio.file.Files;
import java.time.Duration;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientCredentialsAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.token.JwtEncodingContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 单目录客户端的 SERVICE 主体登记、权威复核及 Client Credentials 签发边界。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Component
final class CatalogServiceAuthorization {
    private static final Logger LOG = LoggerFactory.getLogger(CatalogServiceAuthorization.class);
    private final JdbcClient sql;
    private final TransactionTemplate transaction;
    private final CatalogAuthorizationSettings settings;
    private final String resource;

    CatalogServiceAuthorization(JdbcClient sql, PlatformTransactionManager manager,
            CatalogAuthorizationSettings settings, AuthorizationSettings issuer) {
        this.sql = sql;
        this.settings = settings;
        this.resource = issuer.issuer() + CatalogAuthorizationSettings.PATH;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    boolean enabled() {
        return settings.enabled();
    }

    ApplicationRunner registration(RegisteredClientRepository clients) {
        return args -> {
            if (!enabled()) {
                return;
            }
            if (Files.size(settings.secretFile()) > 256) {
                throw new IllegalArgumentException("Invalid catalog client secret file size");
            }
            String secret = Files.readString(settings.secretFile()).strip();
            if (!secret.matches("[A-Za-z0-9_-]{32,64}")) {
                throw new IllegalArgumentException("Catalog client secret requires 32–64 base64url characters");
            }
            transaction.executeWithoutResult(status -> register(clients, secret));
        };
    }

    private void register(RegisteredClientRepository clients, String secret) {
        String client = CatalogAuthorizationSettings.CLIENT;
        PasswordEncoder encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        TokenSettings tokens = TokenSettings.builder().accessTokenTimeToLive(Duration.ofMinutes(5)).build();
        RegisteredClient prior = clients.findByClientId(client);
        if (prior != null) {
            if (!client.equals(prior.getId()) || prior.getClientSecret() == null
                    || !prior.getRedirectUris().isEmpty() || !prior.getTokenSettings().equals(tokens)
                    || !prior.getClientAuthenticationMethods().equals(Set.of(ClientAuthenticationMethod.CLIENT_SECRET_BASIC))
                    || !prior.getAuthorizationGrantTypes().equals(Set.of(AuthorizationGrantType.CLIENT_CREDENTIALS))
                    || !prior.getScopes().equals(Set.of(CatalogAuthorizationSettings.SCOPE))
                    || !encoder.matches(secret, prior.getClientSecret()) || subject(false) == null) {
                throw new IllegalStateException("Stored catalog registration differs from the configured service");
            }
            return;
        }
        boolean workspaceExists = sql.sql("""
                SELECT w.id FROM arte_platform_workspace w JOIN arte_platform_tenant t ON t.id=w.tenant_id
                WHERE w.tenant_id=:tenant AND w.id=:space AND w.state=0 AND t.state=0 FOR SHARE
                """).param("tenant", settings.tenantId()).param("space", settings.workspaceId())
                .query(String.class).optional().isPresent();
        if (!workspaceExists) {
            throw new IllegalStateException("Catalog service requires an active configured workspace");
        }
        clients.save(RegisteredClient.withId(client).clientId(client).clientName("ARTE catalog check")
                .clientSecret(encoder.encode(secret)).clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS).scope(CatalogAuthorizationSettings.SCOPE)
                .tokenSettings(tokens).build());
        sql.sql("INSERT INTO arte_oauth_client_state (client_id, enabled, disable_epoch) VALUES (:client, TRUE, 0)")
                .param("client", client).update();
        sql.sql("""
                INSERT INTO arte_oauth_catalog_subject (subject_id, client_id, tenant_id, workspace_id, enabled, security_epoch)
                VALUES (:subject, :client, :tenant, :space, TRUE, 0)
                """).param("subject", UUID.randomUUID().toString()).param("client", client)
                .param("tenant", settings.tenantId()).param("space", settings.workspaceId()).update();
    }

    AuthenticationProvider wrap(AuthenticationProvider provider) {
        return new AuthenticationProvider() {
            @Override
            public Authentication authenticate(Authentication input) {
                OAuth2ClientCredentialsAuthenticationToken grant = (OAuth2ClientCredentialsAuthenticationToken) input;
                OAuth2ClientAuthenticationToken client = (OAuth2ClientAuthenticationToken) grant.getPrincipal();
                if (!enabled() || !CatalogAuthorizationSettings.CLIENT.equals(client.getName())
                        || !ClientAuthenticationMethod.CLIENT_SECRET_BASIC.equals(client.getClientAuthenticationMethod())) {
                    throw new OAuth2AuthenticationException(OAuth2ErrorCodes.UNAUTHORIZED_CLIENT);
                }
                if (!resource.equals(grant.getAdditionalParameters().get("resource"))) {
                    throw new OAuth2AuthenticationException("invalid_target");
                }
                if (!Set.of(CatalogAuthorizationSettings.SCOPE).equals(grant.getScopes())) {
                    throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_SCOPE);
                }
                try {
                    Authentication token = transaction.execute(status -> {
                        requireActive();
                        return provider.authenticate(input);
                    });
                    LOG.info("Catalog Client Credentials issued client={}", client.getName());
                    return token;
                } catch (DataAccessException | TransactionException failure) {
                    LOG.warn("Catalog signing authority unavailable type={}", failure.getClass().getSimpleName());
                    throw new OAuth2AuthenticationException(OAuth2ErrorCodes.SERVER_ERROR);
                }
            }

            @Override
            public boolean supports(Class<?> input) {
                return provider.supports(input);
            }
        };
    }

    void claims(JwtEncodingContext context) {
        Subject subject = requireActive();
        context.getClaims().subject(subject.id()).audience(Collections.singletonList(resource)).id(UUID.randomUUID().toString())
                .claim("client_id", CatalogAuthorizationSettings.CLIENT).claim("scope", CatalogAuthorizationSettings.SCOPE)
                .claim("arte_actor_kind", "SERVICE").claim("arte_service_epoch", subject.epoch())
                .claim("arte_client_epoch", subject.clientEpoch()).claim("arte_tenant_id", settings.tenantId())
                .claim("arte_workspace_id", settings.workspaceId());
    }

    private Subject requireActive() {
        Subject subject = subject(true);
        if (subject == null || !subject.active()) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.UNAUTHORIZED_CLIENT);
        }
        return subject;
    }

    private Subject subject(boolean lock) {
        return sql.sql("""
                SELECT s.subject_id, s.security_epoch, c.disable_epoch,
                       s.enabled AND c.enabled AND w.state=0 AND t.state=0 AS active
                FROM arte_oauth_catalog_subject s JOIN arte_oauth_client_state c ON c.client_id=s.client_id
                JOIN arte_platform_workspace w ON w.tenant_id=s.tenant_id AND w.id=s.workspace_id
                JOIN arte_platform_tenant t ON t.id=s.tenant_id
                WHERE s.client_id=:client AND s.tenant_id=:tenant AND s.workspace_id=:workspace
                """ + (lock ? " FOR SHARE" : ""))
                .param("client", CatalogAuthorizationSettings.CLIENT).param("tenant", settings.tenantId())
                .param("workspace", settings.workspaceId())
                .query((row, index) -> new Subject(row.getString(1), row.getLong(2), row.getLong(3), row.getBoolean(4)))
                .optional().orElse(null);
    }

    private record Subject(String id, long epoch, long clientEpoch, boolean active) {}
}
