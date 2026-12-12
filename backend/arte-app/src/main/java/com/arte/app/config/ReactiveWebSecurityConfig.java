package com.arte.app.config;

import com.arte.app.api.rbac.TokenService;
import com.arte.app.web.controller.rbac.AccountSessionReadinessController;
import com.arte.core.annotations.AnonymousAccess;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.security.RequestSessionAuthority;
import com.arte.core.serialize.SerializerFactory;
import lombok.extern.slf4j.Slf4j;
import org.redisson.client.RedisException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.config.annotation.method.configuration.EnableReactiveMethodSecurity;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.header.XFrameOptionsServerHttpHeadersWriter;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.PathPatternParserServerWebExchangeMatcher;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import static com.arte.core.enums.platform.PlatformErrorCodeEnum.*;

/**
 * WebFlux 的 Bearer 认证、路由授权和方法安全。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/22 07:35 ✾
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@EnableWebFluxSecurity
@EnableReactiveMethodSecurity
public class ReactiveWebSecurityConfig {
    private static final Duration AUTHORITY_LOOKUP_TIMEOUT = Duration.ofSeconds(4);
    private static final Duration SESSION_RENEWAL_TIMEOUT = Duration.ofSeconds(2);

    private static final tools.jackson.databind.json.JsonMapper SECURITY_JSON = SerializerFactory.buildJsonMapperWithoutTypeProperty();

    @Bean
    SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http, TokenService tokens,
            @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings) {
        return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .authorizeExchange(routes -> {
                    routes.pathMatchers(HttpMethod.GET, "/", "/*.html", "/article-covers/**").permitAll()
                            .pathMatchers("/auth/login", "/webSocket/**", "/user/register").permitAll()
                            .pathMatchers(HttpMethod.OPTIONS, "/**").permitAll();
                    var anonymous = new ArrayList<PathPatternParserServerWebExchangeMatcher>();
                    var unclassified = new ArrayList<PathPatternParserServerWebExchangeMatcher>();
                    mappings.getHandlerMethods().forEach((mapping, handler) -> {
                        boolean open = handler.hasMethodAnnotation(AnonymousAccess.class);
                        boolean guarded = handler.hasMethodAnnotation(PreAuthorize.class)
                                || AnnotatedElementUtils.hasAnnotation(handler.getBeanType(), PreAuthorize.class);
                        if (!open && guarded) return;
                        var selected = open ? anonymous : unclassified;
                        var methods = mapping.getMethodsCondition().getMethods();
                        for (var pattern : mapping.getPatternsCondition().getPatterns()) {
                            if (methods.isEmpty()) selected.add(new PathPatternParserServerWebExchangeMatcher(pattern.getPatternString()));
                            else for (var method : methods) {
                                selected.add(new PathPatternParserServerWebExchangeMatcher(pattern.getPatternString(), method.asHttpMethod()));
                                if (method.asHttpMethod() == HttpMethod.GET)
                                    selected.add(new PathPatternParserServerWebExchangeMatcher(pattern.getPatternString(), HttpMethod.HEAD));
                            }
                        }
                    });
                    anonymous.forEach(matcher -> routes.matchers(matcher).permitAll());
                    unclassified.forEach(matcher -> routes.matchers(matcher).denyAll());
                    routes.anyExchange().authenticated();
                }).headers(headers -> headers.cache(ServerHttpSecurity.HeaderSpec.CacheSpec::disable)
                        .frameOptions(frame -> frame.mode(XFrameOptionsServerHttpHeadersWriter.Mode.SAMEORIGIN)))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((exchange, failure) -> failure(exchange, HttpStatus.UNAUTHORIZED, UNAUTHENTICATED))
                        .accessDeniedHandler((exchange, failure) -> failure(exchange, HttpStatus.FORBIDDEN, ACCESS_DENIED)))
                .addFilterAt((exchange, chain) -> authenticate(exchange, chain, tokens), SecurityWebFiltersOrder.AUTHENTICATION)
                .build();
    }

    private static Mono<Void> authenticate(ServerWebExchange exchange, WebFilterChain chain, TokenService tokens) {
        var request = exchange.getRequest();
        String path = request.getPath().pathWithinApplication().value();
        if ((request.getMethod() == HttpMethod.POST && ("/auth/getPubKey".equals(path) || "/auth/login".equals(path)))
                || (request.getMethod() == HttpMethod.GET && AccountSessionReadinessController.PATH.equals(path))) {
            // 公钥、凭据登录和本地就绪探针不读取请求可能附带的旧会话。
            return chain.filter(exchange);
        }
        String token = tokens.getToken(request.getHeaders());
        if (token.isEmpty() || !tokens.verifyToken(token)) return chain.filter(exchange);
        long lookupStarted = System.nanoTime();
        return tokens.getUserDetailsByToken(token)
                .timeout(AUTHORITY_LOOKUP_TIMEOUT)
                .filter(user -> user.isEnabled() && user.userOnlineInfo().getId() != null)
                .flatMap(user -> tokens.renewal(token).timeout(SESSION_RENEWAL_TIMEOUT).onErrorResume(error -> {
                            log.warn("Token renewal failed, type={}", error.getClass().getSimpleName());
                            return Mono.empty();
                        }).thenReturn((Authentication) UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities())))
                .materialize().flatMap(result -> {
                    if (result.isOnError()) {
                        Throwable error = result.getThrowable();
                        if (error instanceof DataAccessException || error instanceof RedisException
                                || error instanceof CannotCreateTransactionException || error instanceof TimeoutException) {
                            log.warn("Session authority unavailable, requestId={}, traceId={}, method={}, path={}, elapsedMs={}, type={}, rootType={}",
                                    request.getId(), exchange.getResponse().getHeaders().getFirst("X-Arte-Trace-Id"),
                                    request.getMethod(), path, (System.nanoTime() - lookupStarted) / 1_000_000,
                                    error.getClass().getName(), NestedExceptionUtils.getMostSpecificCause(error).getClass().getName());
                            return failure(exchange, HttpStatus.SERVICE_UNAVAILABLE, AUTHORITY_UNAVAILABLE);
                        }
                        return Mono.error(error);
                    }
                    if (!result.hasValue()) return chain.filter(exchange);
                    return chain.filter(exchange).contextWrite(ReactiveSecurityContextHolder.withAuthentication(result.get()))
                            .contextWrite(context -> RequestSessionAuthority.bind(context,
                                    Mono.defer(() -> tokens.getUserDetailsByToken(token)).timeout(AUTHORITY_LOOKUP_TIMEOUT)
                                            .filter(user -> user.isEnabled() && user.userOnlineInfo().getId() != null)
                                            .switchIfEmpty(Mono.error(() -> new CredentialsExpiredException("Online session no longer valid")))
                                            .then()));
                });
    }

    private static Mono<Void> failure(ServerWebExchange exchange, HttpStatus status, PlatformErrorCodeEnum code) {
        var response = exchange.getResponse();
        if (response.isCommitted()) return Mono.error(new IllegalStateException("Security response already committed"));
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().setCacheControl("no-store");
        Map<String, Object> payload = Map.of("success", false, "code", "PLATFORM_" + code.name(), "desc", code.getDescription());
        var request = exchange.getRequest();
        if (code == AUTHORITY_UNAVAILABLE && request.getMethod() == HttpMethod.POST
                && "/auth/changePassword".equals(request.getPath().pathWithinApplication().value())) {
            payload = Map.of("success", false, "code", "PLATFORM_" + code.name(), "desc", code.getDescription(),
                    "data", Map.of("commitStatus", "NOT_COMMITTED", "retryableWithSameKey", false));
        }
        byte[] body = SECURITY_JSON.writeValueAsBytes(payload);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }
}
