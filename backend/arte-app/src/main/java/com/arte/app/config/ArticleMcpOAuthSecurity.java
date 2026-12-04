package com.arte.app.config;

import com.arte.app.platform.article.ArticleMcpGrants;
import com.arte.app.platform.article.ArticleCatalogAuthority;
import com.arte.app.platform.article.ArticleMcpOAuthProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.server.authentication.ServerBearerTokenAuthenticationConverter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.OrServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.PathPatternParserServerWebExchangeMatcher;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import static com.arte.app.platform.article.ArticleMcpOAuthProperties.METADATA_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.CATALOG_METADATA_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.CATALOG_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.CATALOG_SCOPE;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.READ_SCOPE;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.TOOL_CLIENT;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.TOOL_METADATA_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.TOOL_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.TOOL_SCOPE;

/**
 * 在站点令牌链之前处理独立文章 MCP 的 OAuth 访问令牌和发现响应。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@EnableConfigurationProperties(ArticleMcpOAuthProperties.class)
public class ArticleMcpOAuthSecurity {
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);
    private static final Duration KEY_TIMEOUT = Duration.ofSeconds(4);
    private static final String UNAVAILABLE = "temporarily_unavailable";
    private static final String SCOPE_PREFIX = "SCOPE_";

    @Bean
    @Order(0)
    SecurityWebFilterChain articleMcpOAuthChain(ServerHttpSecurity http, ArticleMcpOAuthProperties settings,
            ObjectProvider<ArticleMcpGrants> grants) {
        return chain(http, settings, PATH, METADATA_PATH, READ_SCOPE, settings.enabled(),
                settings.enabled() ? grants.getObject()::authenticate : null, ArticleMcpOAuthSecurity::interactiveClaims);
    }

    @Bean
    @Order(0)
    SecurityWebFilterChain articleCatalogMcpOAuthChain(ServerHttpSecurity http, ArticleMcpOAuthProperties settings,
            ObjectProvider<ArticleCatalogAuthority> catalog) {
        return chain(http, settings, CATALOG_PATH, CATALOG_METADATA_PATH, CATALOG_SCOPE, settings.catalogEnabled(),
                settings.catalogEnabled() ? catalog.getObject()::authenticate : null, ArticleCatalogAuthority::validClaims);
    }

    @Bean
    @Order(0)
    SecurityWebFilterChain toolMcpOAuthChain(ServerHttpSecurity http, ArticleMcpOAuthProperties settings,
            ObjectProvider<ArticleMcpGrants> grants) {
        return chain(http, settings, TOOL_PATH, TOOL_METADATA_PATH, TOOL_SCOPE, settings.toolsEnabled(),
                settings.toolsEnabled() ? grants.getObject()::authenticate : null,
                jwt -> interactiveClaims(jwt) && TOOL_CLIENT.equals(jwt.getClaimAsString("client_id"))
                        && jwt.getExpiresAt().isAfter(Instant.now()));
    }

    private static boolean interactiveClaims(Jwt jwt) {
        return !jwt.hasClaim("arte_actor_kind") && jwt.getClaims().get("arte_grant_id") instanceof String id && id.matches("[a-f0-9-]{36}");
    }

    private static SecurityWebFilterChain chain(ServerHttpSecurity http, ArticleMcpOAuthProperties settings,
            String resourcePath, String metadataPath, String scope, boolean enabled,
            Function<Jwt, Mono<?>> authority, Predicate<Jwt> identityClaims) {
        http.securityMatcher(new OrServerWebExchangeMatcher(new PathPatternParserServerWebExchangeMatcher(resourcePath),
                        new PathPatternParserServerWebExchangeMatcher(resourcePath + "/**"), new PathPatternParserServerWebExchangeMatcher(metadataPath)))
                .csrf(ServerHttpSecurity.CsrfSpec::disable).httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable).logout(ServerHttpSecurity.LogoutSpec::disable)
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .addFilterAt((exchange, chain) -> {
                    String path = exchange.getRequest().getPath().pathWithinApplication().value();
                    HttpMethod method = exchange.getRequest().getMethod();
                    boolean allowed = resourcePath.equals(path) && (method == HttpMethod.POST || method == HttpMethod.GET || method == HttpMethod.DELETE)
                            || metadataPath.equals(path) && (method == HttpMethod.GET || method == HttpMethod.HEAD);
                    return enabled && allowed ? chain.filter(exchange) : status(exchange, HttpStatus.NOT_FOUND);
                }, SecurityWebFiltersOrder.FIRST);
        if (!enabled) {
            return http.authorizeExchange(routes -> routes.anyExchange().denyAll()).build();
        }
        ReactiveAuthenticationManager manager = manager(settings, resourcePath, authority, identityClaims);
        ServerBearerTokenAuthenticationConverter bearer = new ServerBearerTokenAuthenticationConverter();
        String challenge = challengeValue(settings, metadataPath, scope);
        return http.authorizeExchange(routes -> routes.pathMatchers(metadataPath).permitAll()
                        .anyExchange().hasAuthority(SCOPE_PREFIX + scope))
                .exceptionHandling(errors -> errors.authenticationEntryPoint((exchange, error) -> challenge(exchange, challenge, error))
                        .accessDeniedHandler((exchange, error) -> forbidden(exchange, challenge)))
                .oauth2ResourceServer(oauth -> oauth.authenticationManagerResolver(exchange -> Mono.just(manager))
                        .bearerTokenConverter(exchange -> metadataPath.equals(exchange.getRequest().getPath().pathWithinApplication().value())
                                ? Mono.empty() : bearer.convert(exchange))
                        .authenticationEntryPoint((exchange, error) -> challenge(exchange, challenge, error))
                        .accessDeniedHandler((exchange, error) -> forbidden(exchange, challenge)))
                .build();
    }

    private static ReactiveAuthenticationManager manager(ArticleMcpOAuthProperties settings, String path,
            Function<Jwt, Mono<?>> authority, Predicate<Jwt> identityClaims) {
        WebClient web = WebClient.builder().clientConnector(new ReactorClientHttpConnector(HttpClient.create().responseTimeout(KEY_TIMEOUT)))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(64 * 1024)).build();
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withJwkSetUri(settings.jwkSetUri().toString())
                .jwsAlgorithm(SignatureAlgorithm.RS256).validateType(false).webClient(web).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(CLOCK_SKEW),
                new JwtIssuerValidator(settings.issuer().toString()), jwt -> validClaims(jwt, settings.resource(path)) && identityClaims.test(jwt)
                        ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"))));
        return input -> {
            String value = ((BearerTokenAuthenticationToken) input).getToken();
            if (value.length() > 8192) {
                return Mono.error(new InvalidBearerTokenException("Invalid access token"));
            }
            return decoder.decode(value).timeout(KEY_TIMEOUT)
                    .onErrorMap(BadJwtException.class, error -> new InvalidBearerTokenException("Invalid access token"))
                    .onErrorMap(error -> !(error instanceof AuthenticationException), error -> unavailable())
                    .flatMap(jwt -> authority.apply(jwt).map(principal -> (Authentication)
                            UsernamePasswordAuthenticationToken.authenticated(principal, null,
                                    List.of(new SimpleGrantedAuthority(SCOPE_PREFIX + jwt.getClaimAsString("scope"))))))
                    .switchIfEmpty(Mono.error(() -> new InvalidBearerTokenException("Invalid access token")))
                    .onErrorMap(ArticleMcpGrants.AuthorityUnavailable.class, error -> unavailable());
        };
    }

    private static boolean validClaims(Jwt jwt, String resource) {
        Instant issued = jwt.getIssuedAt();
        Instant expires = jwt.getExpiresAt();
        return "at+jwt".equals(jwt.getHeaders().get("typ")) && bounded(jwt.getHeaders().get("kid"), 256)
                && List.of(resource).equals(jwt.getAudience()) && bounded(jwt.getClaims().get("sub"), 256)
                && bounded(jwt.getClaims().get("client_id"), 100) && bounded(jwt.getClaims().get("jti"), 256)
                && jwt.getClaims().get("scope") instanceof String scope && scope.matches("[A-Za-z0-9_.:-]{1,100}")
                && issued != null && expires != null && !issued.isAfter(Instant.now().plus(CLOCK_SKEW))
                && expires.isAfter(issued) && !expires.isAfter(issued.plusSeconds(300));
    }

    private static boolean bounded(Object claim, int length) {
        return claim instanceof String value && !value.isBlank() && value.length() <= length;
    }

    private static OAuth2AuthenticationException unavailable() {
        return new OAuth2AuthenticationException(UNAVAILABLE);
    }

    private static Mono<Void> challenge(ServerWebExchange exchange, String challenge, AuthenticationException failure) {
        if (failure instanceof OAuth2AuthenticationException oauth && UNAVAILABLE.equals(oauth.getError().getErrorCode())) {
            return status(exchange, HttpStatus.SERVICE_UNAVAILABLE);
        }
        String error = failure instanceof OAuth2AuthenticationException ? ", error=\"invalid_token\"" : "";
        exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, challenge + error);
        return status(exchange, HttpStatus.UNAUTHORIZED);
    }

    private static Mono<Void> forbidden(ServerWebExchange exchange, String challenge) {
        exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, challenge + ", error=\"insufficient_scope\"");
        return status(exchange, HttpStatus.FORBIDDEN);
    }

    static String challengeValue(ArticleMcpOAuthProperties settings, String metadataPath, String scope) {
        return "Bearer resource_metadata=\"" + settings.issuer() + metadataPath + "\", scope=\"" + scope + "\"";
    }

    private static Mono<Void> status(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        return exchange.getResponse().setComplete();
    }
}
