package com.arte.auth;

import java.time.Duration;
import java.util.Set;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.JdbcRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 装配框架 JDBC 持久化及启动时的固定客户端预注册。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Configuration(proxyBeanMethods = false)
class AuthorizationPersistence {
    @Bean
    ApplicationRunner registerCatalogClient(RegisteredClientRepository clients, CatalogServiceAuthorization catalog) {
        return catalog.registration(clients);
    }

    @Bean
    RegisteredClientRepository registeredClients(JdbcOperations jdbc) {
        return new JdbcRegisteredClientRepository(jdbc);
    }

    @Bean
    OAuth2AuthorizationConsentService authorizationConsents(JdbcOperations jdbc, RegisteredClientRepository clients) {
        return new JdbcOAuth2AuthorizationConsentService(jdbc, clients);
    }

    @Bean
    OAuth2AuthorizationService authorizations(JdbcOperations jdbc, RegisteredClientRepository clients, OAuthGrants grants) {
        return new JdbcOAuth2AuthorizationService(jdbc, clients) {
            @Override
            public OAuth2Authorization findById(String id) {
                try {
                    return super.findById(id);
                } catch (IllegalArgumentException invalidRecord) {
                    throw new DataRetrievalFailureException("OAuth authorization record is unreadable", invalidRecord);
                }
            }

            @Override
            public OAuth2Authorization findByToken(String token, OAuth2TokenType type) {
                if (type != null && OAuth2ParameterNames.CODE.equals(type.getValue())) {
                    String id = grants.authorizationForCode(token);
                    return id == null ? null : findById(id);
                }
                return super.findByToken(token, type);
            }
        };
    }

    @Bean
    ApplicationRunner registerInspector(RegisteredClientRepository clients, AuthorizationSettings settings,
            JdbcClient sql, OAuthGrants grants, AccountAuthority accounts, PlatformTransactionManager manager) {
        return args -> new TransactionTemplate(manager).executeWithoutResult(status -> {
            accounts.verifyTimeZone();
            for (AuthorizationSettings.InteractiveResource resource : settings.resources()) {
                registerInspectorResource(clients, settings, sql, grants, resource);
            }
        });
    }

    private static void registerInspectorResource(RegisteredClientRepository clients, AuthorizationSettings settings,
            JdbcClient sql, OAuthGrants grants, AuthorizationSettings.InteractiveResource resource) {
        RegisteredClient expected = RegisteredClient.withId(resource.client())
                .clientId(resource.client()).clientName("MCP Inspector")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(settings.callback().toString()).scope(resource.scope())
                .clientSettings(ClientSettings.builder().requireProofKey(true).requireAuthorizationConsent(true).build())
                .tokenSettings(TokenSettings.builder().authorizationCodeTimeToLive(Duration.ofSeconds(60))
                        .accessTokenTimeToLive(Duration.ofMinutes(5)).build())
                .build();
        RegisteredClient prior = clients.findByClientId(resource.client());
        if (prior == null) {
            clients.save(expected);
            sql.sql("INSERT INTO arte_oauth_client_state (client_id, enabled, disable_epoch) VALUES (:id, true, 0)")
                    .param("id", expected.getClientId()).update();
            return;
        }
        if (!prior.getId().equals(expected.getId()) || !prior.getRedirectUris().equals(expected.getRedirectUris())
                || !prior.getScopes().equals(expected.getScopes()) || prior.getClientSecret() != null
                || !prior.getClientAuthenticationMethods().equals(Set.of(ClientAuthenticationMethod.NONE))
                || !prior.getAuthorizationGrantTypes().equals(Set.of(AuthorizationGrantType.AUTHORIZATION_CODE))
                || !prior.getClientSettings().equals(expected.getClientSettings())
                || !prior.getTokenSettings().equals(expected.getTokenSettings())
                || grants.client(prior.getClientId(), false) == null) {
            throw new IllegalStateException("Stored OAuth client differs from the authorized registration");
        }
    }
}
