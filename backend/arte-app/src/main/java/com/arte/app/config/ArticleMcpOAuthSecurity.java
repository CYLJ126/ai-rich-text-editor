package com.arte.app.config;

import com.arte.app.platform.article.ArticleMcpGrants;
import com.arte.app.platform.article.ArticleMcpOAuthProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.READ_SCOPE;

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
        http.securityMatcher(new OrServerWebExchangeMatcher(new PathPatternParserServerWebExchangeMatcher(PATH),
                        new PathPatternParserServerWebExchangeMatcher(PATH + "/**"), new PathPatternParserServerWebExchangeMatcher(METADATA_PATH)))
                .csrf(ServerHttpSecurity.CsrfSpec::disable).httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable).logout(ServerHttpSecurity.LogoutSpec::disable)
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .addFilterAt((exchange, chain) -> {
                    String path = exchange.getRequest().getPath().pathWithinApplication().value();
                    HttpMethod method = exchange.getRequest().getMethod();
                    boolean allowed = PATH.equals(path) && (method == HttpMethod.POST || method == HttpMethod.GET || method == HttpMethod.DELETE)
                            || METADATA_PATH.equals(path) && (method == HttpMethod.GET || method == HttpMethod.HEAD);
                    return settings.enabled() && allowed ? chain.filter(exchange) : status(exchange, HttpStatus.NOT_FOUND);
                }, SecurityWebFiltersOrder.FIRST);
        if (!settings.enabled()) {
            return http.authorizeExchange(routes -> routes.anyExchange().denyAll()).build();
        }
        ReactiveAuthenticationManager manager = manager(settings, grants.getObject());
        ServerBearerTokenAuthenticationConverter bearer = new ServerBearerTokenAuthenticationConverter();
        return http.authorizeExchange(routes -> routes.pathMatchers(METADATA_PATH).permitAll()
                        .anyExchange().hasAuthority(SCOPE_PREFIX + READ_SCOPE))
                .exceptionHandling(errors -> errors.authenticationEntryPoint((exchange, error) -> challenge(exchange, settings, error))
                        .accessDeniedHandler((exchange, error) -> forbidden(exchange, settings)))
                .oauth2ResourceServer(oauth -> oauth.authenticationManagerResolver(exchange -> Mono.just(manager))
                        .bearerTokenConverter(exchange -> METADATA_PATH.equals(exchange.getRequest().getPath().pathWithinApplication().value())
                                ? Mono.empty() : bearer.convert(exchange))
                        .authenticationEntryPoint((exchange, error) -> challenge(exchange, settings, error))
                        .accessDeniedHandler((exchange, error) -> forbidden(exchange, settings)))
                .build();
    }

    private static ReactiveAuthenticationManager manager(ArticleMcpOAuthProperties settings, ArticleMcpGrants grants) {
        WebClient web = WebClient.builder().clientConnector(new ReactorClientHttpConnector(HttpClient.create().responseTimeout(KEY_TIMEOUT)))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(64 * 1024)).build();
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withJwkSetUri(settings.jwkSetUri().toString())
                .jwsAlgorithm(SignatureAlgorithm.RS256).validateType(false).webClient(web).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(CLOCK_SKEW),
                new JwtIssuerValidator(settings.issuer().toString()), jwt -> validClaims(jwt, settings.resource())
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
                    .flatMap(grants::authenticate)
                    .switchIfEmpty(Mono.error(() -> new InvalidBearerTokenException("Invalid access token")))
                    .onErrorMap(ArticleMcpGrants.AuthorityUnavailable.class, error -> unavailable())
                    .map(grant -> (Authentication) UsernamePasswordAuthenticationToken.authenticated(grant, null,
                            List.of(new SimpleGrantedAuthority(SCOPE_PREFIX + grant.facts().scope()))));
        };
    }

    private static boolean validClaims(Jwt jwt, String resource) {
        Instant issued = jwt.getIssuedAt();
        Instant expires = jwt.getExpiresAt();
        return "at+jwt".equals(jwt.getHeaders().get("typ")) && bounded(jwt.getHeaders().get("kid"), 256)
                && List.of(resource).equals(jwt.getAudience()) && bounded(jwt.getClaims().get("sub"), 256)
                && bounded(jwt.getClaims().get("client_id"), 100) && bounded(jwt.getClaims().get("jti"), 256)
                && jwt.getClaims().get("arte_grant_id") instanceof String id && id.matches("[a-f0-9-]{36}")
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

    private static Mono<Void> challenge(ServerWebExchange exchange, ArticleMcpOAuthProperties settings, AuthenticationException failure) {
        if (failure instanceof OAuth2AuthenticationException oauth && UNAVAILABLE.equals(oauth.getError().getErrorCode())) {
            return status(exchange, HttpStatus.SERVICE_UNAVAILABLE);
        }
        String error = failure instanceof OAuth2AuthenticationException ? ", error=\"invalid_token\"" : "";
        exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, challengeValue(settings) + error);
        return status(exchange, HttpStatus.UNAUTHORIZED);
    }

    private static Mono<Void> forbidden(ServerWebExchange exchange, ArticleMcpOAuthProperties settings) {
        exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, challengeValue(settings) + ", error=\"insufficient_scope\"");
        return status(exchange, HttpStatus.FORBIDDEN);
    }

    static String challengeValue(ArticleMcpOAuthProperties settings) {
        return "Bearer resource_metadata=\"" + settings.metadata() + "\", scope=\"" + READ_SCOPE + "\"";
    }

    private static Mono<Void> status(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        return exchange.getResponse().setComplete();
    }
}
