package com.arte.auth;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.oauth2.server.authorization.OAuth2AuthorizationServerConfigurer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationContext;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationException;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationValidator;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationConsentAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientCredentialsAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.ClientSecretAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationConsentAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.PublicClientAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.token.JwtEncodingContext;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenCustomizer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

/**
 * 将 Spring 授权服务器限制在首期授权码协议、独立会话及预注册客户端。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Configuration(proxyBeanMethods = false)
class AuthorizationSecurity {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(AuthorizationSecurity.class);
    private static final String AUTHORIZE = "/oauth2/authorize";
    private static final String LOGIN = "/oauth2/login";
    private static final String CONSENT = "/oauth2/consent";
    private static final String TOKEN = "/oauth2/token";
    private static final String METADATA = "/.well-known/oauth-authorization-server";
    private static final String JWKS = "/oauth2/jwks";

    @Bean
    @Order(1)
    SecurityFilterChain authorizationEndpoints(HttpSecurity http, AuthorizationSettings settings, AccountAuthority accounts,
            OAuthGrants grants, AuthorizationTransactions transactions, CatalogServiceAuthorization catalog) throws Exception {
        OAuth2AuthorizationServerConfigurer server = new OAuth2AuthorizationServerConfigurer();
        CsrfFilter consentCsrf = new CsrfFilter(new HttpSessionCsrfTokenRepository());
        consentCsrf.setRequireCsrfProtectionMatcher(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, AUTHORIZE));
        http.securityMatcher(AUTHORIZE, TOKEN, METADATA, JWKS)
                .authorizeHttpRequests(routes -> routes.requestMatchers(HttpMethod.GET, METADATA, JWKS).permitAll()
                        .requestMatchers(HttpMethod.POST, TOKEN).permitAll().anyRequest().authenticated())
                .exceptionHandling(exception -> exception.authenticationEntryPoint(new LoginUrlAuthenticationEntryPoint(LOGIN)))
                .requestCache(cache -> cache.requestCache(requestCache()))
                .addFilterAfter(freshBrowser(accounts), SecurityContextHolderFilter.class)
                .addFilterBefore(consentCsrf, CsrfFilter.class)
                .with(server, endpoints -> endpoints
                        .authorizationServerMetadataEndpoint(metadata -> metadata.authorizationServerMetadataCustomizer(builder ->
                                builder.claims(claims -> {
                                    claims.put("grant_types_supported", catalog.enabled()
                                            ? List.of("authorization_code", "client_credentials") : List.of("authorization_code"));
                                    claims.put("token_endpoint_auth_methods_supported", catalog.enabled()
                                            ? List.of("none", "client_secret_basic") : List.of("none"));
                                    List<String> scopes = new java.util.ArrayList<>(settings.resources().stream()
                                            .map(AuthorizationSettings.InteractiveResource::scope).toList());
                                    if (catalog.enabled()) {
                                        scopes.add(CatalogAuthorizationSettings.SCOPE);
                                    }
                                    claims.put("scopes_supported", scopes);
                                    claims.put("authorization_response_iss_parameter_supported", true);
                                    claims.keySet().removeAll(Set.of("revocation_endpoint", "revocation_endpoint_auth_methods_supported",
                                            "introspection_endpoint", "introspection_endpoint_auth_methods_supported",
                                            "tls_client_certificate_bound_access_tokens", "dpop_signing_alg_values_supported"));
                                })))
                        .authorizationEndpoint(authorize -> authorize.consentPage(CONSENT)
                                .authorizationCodeRequestAuthenticationValidator(context -> validateStart(context, settings, grants))
                                .authenticationProviders(providers -> providers.replaceAll(provider -> {
                                    if (provider instanceof OAuth2AuthorizationCodeRequestAuthenticationProvider code) {
                                        code.setAuthorizationConsentRequired(context -> true);
                                    }
                                    if (provider instanceof OAuth2AuthorizationConsentAuthenticationProvider consent) {
                                        consent.setAuthorizationConsentCustomizer(context -> {
                                            OAuth2AuthorizationConsentAuthenticationToken request = context.getAuthentication();
                                            if (request.getScopes().isEmpty()) {
                                                context.getAuthorizationConsent().authorities(Set::clear);
                                            }
                                        });
                                        return transactions.wrapConsent(consent);
                                    }
                                    return provider;
                                }))
                                .authorizationResponseHandler((request, response, authentication) ->
                                        callback(response, settings, (OAuth2AuthorizationCodeRequestAuthenticationToken) authentication, null))
                                .errorResponseHandler((request, response, error) -> {
                                    OAuth2AuthorizationCodeRequestAuthenticationException failure =
                                            (OAuth2AuthorizationCodeRequestAuthenticationException) error;
                                    callback(response, settings, failure.getAuthorizationCodeRequestAuthentication(),
                                            failure.getError().getErrorCode());
                                }))
                        .clientAuthentication(client -> client.authenticationProviders(providers -> providers.replaceAll(provider -> {
                            if (provider instanceof ClientSecretAuthenticationProvider secret) {
                                secret.setPasswordEncoder(PasswordEncoderFactories.createDelegatingPasswordEncoder());
                            }
                            return provider instanceof PublicClientAuthenticationProvider || provider instanceof ClientSecretAuthenticationProvider
                                    ? protectClientLookup(provider) : provider;
                        })))
                        .tokenEndpoint(token -> token.authenticationProviders(providers -> providers.replaceAll(provider -> {
                            if (provider instanceof OAuth2AuthorizationCodeAuthenticationProvider) {
                                return transactions.wrapExchange(provider);
                            }
                            if (provider instanceof OAuth2ClientCredentialsAuthenticationProvider) {
                                return catalog.wrap(provider);
                            }
                            return provider;
                        }))));
        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain browserEndpoints(HttpSecurity http, AccountAuthority accounts) throws Exception {
        http.authorizeHttpRequests(routes -> routes.requestMatchers(HttpMethod.GET, LOGIN).permitAll()
                        .requestMatchers(HttpMethod.GET, CONSENT, "/oauth2/grants").authenticated()
                        .requestMatchers(HttpMethod.POST, "/oauth2/grants/revoke").authenticated().anyRequest().denyAll())
                .requestCache(cache -> cache.requestCache(requestCache()))
                .addFilterAfter(freshBrowser(accounts), SecurityContextHolderFilter.class)
                .authenticationProvider(new AuthenticationProvider() {
                    @Override
                    public Authentication authenticate(Authentication authentication) {
                        try {
                            return accounts.login(authentication);
                        } catch (DataAccessException unavailable) {
                            LOG.warn("OAuth login authority unavailable type={}", unavailable.getClass().getSimpleName());
                            throw new AuthenticationServiceException("OAuth login temporarily unavailable");
                        }
                    }

                    @Override
                    public boolean supports(Class<?> type) {
                        return UsernamePasswordAuthenticationToken.class.isAssignableFrom(type);
                    }
                })
                .formLogin(login -> login.loginPage(LOGIN).loginProcessingUrl(LOGIN)
                        .defaultSuccessUrl("/oauth2/grants").failureHandler((request, response, error) -> {
                            if (error instanceof AuthenticationServiceException) {
                                response.setStatus(503);
                            } else {
                                response.setStatus(303);
                                response.setHeader("Location", LOGIN + "?error");
                            }
                        }).permitAll())
                .logout(logout -> logout.logoutUrl("/oauth2/logout").logoutSuccessUrl(LOGIN));
        return http.build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    AuthorizationServerSettings serverSettings(AuthorizationSettings settings) {
        return AuthorizationServerSettings.builder().issuer(settings.issuer().toString()).build();
    }

    @Bean
    JWKSource<SecurityContext> signingKeys(AuthorizationSettings settings) throws Exception {
        JWKSet keys = JWKSet.load(settings.signingJwk().toFile());
        if (keys.getKeys().size() != 1 || !(keys.getKeys().getFirst() instanceof RSAKey key)
                || !key.isPrivate() || key.size() < 2048 || !JWSAlgorithm.RS256.equals(key.getAlgorithm())
                || !KeyUse.SIGNATURE.equals(key.getKeyUse()) || key.getKeyID() == null || key.getKeyID().isBlank()) {
            throw new IllegalArgumentException("Configure one private RS256 signing JWK with a key ID");
        }
        return new ImmutableJWKSet<>(keys);
    }

    @Bean
    OAuth2TokenCustomizer<JwtEncodingContext> accessClaims(OAuthGrants grants, CatalogServiceAuthorization catalog) {
        return context -> {
            if (OAuth2TokenType.ACCESS_TOKEN.equals(context.getTokenType())) {
                context.getJwsHeader().type("at+jwt");
                if (AuthorizationGrantType.CLIENT_CREDENTIALS.equals(context.getAuthorizationGrantType())) {
                    catalog.claims(context);
                    return;
                }
                OAuthGrants.Grant grant = grants.byAuthorization(context.getAuthorization().getId());
                if (grant == null || !"PENDING".equals(grant.state())) {
                    throw new IllegalStateException("Access token requires a pending business grant");
                }
                // 框架 JDBC 会持久化签发声明。使用其安全反序列化支持的集合类型。
                context.getClaims().subject(grant.subject()).audience(Collections.singletonList(grant.resource()))
                        .id(UUID.randomUUID().toString()).claim("client_id", grant.client())
                        .claim("scope", grant.scope()).claim("arte_grant_id", grant.id());
            }
        };
    }

    private static AuthenticationProvider protectClientLookup(AuthenticationProvider delegate) {
        return new AuthenticationProvider() {
            @Override
            public Authentication authenticate(Authentication authentication) {
                try {
                    return delegate.authenticate(authentication);
                } catch (DataAccessException unavailable) {
                    LOG.warn("OAuth client authority unavailable type={}", unavailable.getClass().getSimpleName());
                    throw new OAuth2AuthenticationException(OAuth2ErrorCodes.SERVER_ERROR);
                }
            }

            @Override
            public boolean supports(Class<?> type) {
                return delegate.supports(type);
            }
        };
    }

    private static void validateStart(OAuth2AuthorizationCodeRequestAuthenticationContext context,
            AuthorizationSettings settings, OAuthGrants grants) {
        OAuth2AuthorizationCodeRequestAuthenticationToken request = context.getAuthentication();
        if (!settings.callback().toString().equals(request.getRedirectUri())) {
            throw AuthorizationTransactions.consentError(OAuth2ErrorCodes.INVALID_REQUEST);
        }
        new OAuth2AuthorizationCodeRequestAuthenticationValidator().accept(context);
        if (settings.resource(request.getClientId(), request.getAdditionalParameters().get("resource"), request.getScopes()) == null
                || !"S256".equals(request.getAdditionalParameters().get("code_challenge_method"))
                || request.getState() == null || request.getState().length() > 256) {
            throw AuthorizationTransactions.consentError(OAuth2ErrorCodes.INVALID_REQUEST);
        }
        try {
            OAuthGrants.Client client = grants.client(request.getClientId(), false);
            if (client == null || !client.enabled()) {
                throw AuthorizationTransactions.consentError(OAuth2ErrorCodes.UNAUTHORIZED_CLIENT);
            }
        } catch (DataAccessException unavailable) {
            throw AuthorizationTransactions.consentError(OAuth2ErrorCodes.SERVER_ERROR);
        }
    }

    private static void callback(HttpServletResponse response, AuthorizationSettings settings,
            OAuth2AuthorizationCodeRequestAuthenticationToken request, String error) throws IOException {
        if (request == null || !settings.callback().toString().equals(request.getRedirectUri())) {
            response.setStatus(OAuth2ErrorCodes.SERVER_ERROR.equals(error) ? 503 : 400);
            return;
        }
        UriComponentsBuilder target = UriComponentsBuilder.fromUri(settings.callback())
                .queryParam("iss", UriUtils.encode(settings.issuer().toString(), StandardCharsets.UTF_8));
        if (error == null) {
            target.queryParam(OAuth2ParameterNames.CODE, request.getAuthorizationCode().getTokenValue());
        } else {
            target.queryParam(OAuth2ParameterNames.ERROR, UriUtils.encode(error, StandardCharsets.UTF_8));
        }
        if (request.getState() != null) {
            target.queryParam(OAuth2ParameterNames.STATE, UriUtils.encode(request.getState(), StandardCharsets.UTF_8));
        }
        response.setStatus(303);
        response.setHeader("Location", target.build(true).toUriString());
    }

    private static HttpSessionRequestCache requestCache() {
        HttpSessionRequestCache cache = new HttpSessionRequestCache();
        cache.setRequestMatcher(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, AUTHORIZE));
        return cache;
    }

    private static OncePerRequestFilter freshBrowser(AccountAuthority accounts) {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                String path = request.getServletPath();
                if (TOKEN.equals(path) || METADATA.equals(path) || JWKS.equals(path)) {
                    if (TOKEN.equals(path) && request.getHeader("DPoP") != null) {
                        response.setStatus(400);
                    } else {
                        chain.doFilter(request, response);
                    }
                    return;
                }
                Authentication principal = SecurityContextHolder.getContext().getAuthentication();
                long epoch = accounts.epoch(principal);
                if (epoch >= 0) {
                    HttpSession session = request.getSession(false);
                    try {
                        if (session == null || !accounts.freshSession(session.getCreationTime())
                                || !accounts.current(principal.getName(), epoch, false)) {
                            SecurityContextHolder.clearContext();
                            if (session != null) {
                                session.invalidate();
                            }
                            response.setStatus(401);
                            return;
                        }
                    } catch (DataAccessException unavailable) {
                        LOG.warn("OAuth browser authority unavailable");
                        response.setStatus(503);
                        return;
                    }
                }
                chain.doFilter(request, response);
            }
        };
    }
}
