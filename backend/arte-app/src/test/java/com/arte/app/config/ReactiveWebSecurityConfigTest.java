package com.arte.app.config;

import com.arte.app.api.rbac.TokenService;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.UserOnlineInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 WebFlux Bearer 入口在依赖故障和续期超时时的响应及身份边界。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/22 16:11 ✾
 */
class ReactiveWebSecurityConfigTest {
    private final MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/protected"));
    private Mono<JwtUserDto> lookup;
    private Mono<Boolean> renewal;

    @ParameterizedTest
    @ValueSource(strings = {"/getPubKey", "/login"})
    void credentialEndpointsIgnoreAnExistingBearer(String endpoint) {
        var credentials = MockServerWebExchange.from(MockServerHttpRequest.post("/arte/auth" + endpoint)
                .contextPath("/arte").header("Authorization", "Bearer old-token"));
        var tokens = (TokenService) Proxy.newProxyInstance(TokenService.class.getClassLoader(),
                new Class<?>[]{TokenService.class}, (proxy, method, arguments) -> {
                    throw new AssertionError("Unexpected token operation " + method.getName());
                });
        AtomicInteger calls = new AtomicInteger();
        WebFilterChain chain = current -> Mono.fromRunnable(calls::incrementAndGet);

        Mono<Void> result = ReflectionTestUtils.invokeMethod(ReactiveWebSecurityConfig.class, "authenticate",
                credentials, chain, tokens);
        result.block(Duration.ofSeconds(1));
        assertEquals(1, calls.get());
    }

    @Test
    void authenticationTransactionCannotOpen() {
        lookup = Mono.error(new CannotCreateTransactionException("Unavailable"));

        assertAuthorityUnavailable();
    }

    @Test
    void authenticationLookupDoesNotComplete() {
        lookup = Mono.never();

        assertAuthorityUnavailable();
    }

    @Test
    void renewalTimeoutKeepsVerifiedIdentity() {
        var user = new JwtUserDto(new UserOnlineInfo().setId(1L).setUserName("verified").setStatus(StatusEnum.DOING));
        lookup = Mono.just(user);
        renewal = Mono.never();

        authenticate(current -> ReactiveSecurityContextHolder.getContext()
                .doOnNext(context -> {
                    assertTrue(context.getAuthentication().isAuthenticated());
                    assertEquals(user, context.getAuthentication().getPrincipal());
                })
                .switchIfEmpty(Mono.error(new AssertionError("Missing verified identity"))).then())
                .block(Duration.ofSeconds(5));
    }

    @Test
    void deferredDeliveryRechecksTheOriginalSessionInsteadOfReusingAuthentication() {
        lookup = Mono.just(new JwtUserDto(new UserOnlineInfo().setId(1L).setUserName("verified").setStatus(StatusEnum.DOING)));
        renewal = Mono.just(true);
        var delivered = new AtomicInteger();
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.security.authentication.CredentialsExpiredException.class,
                () -> authenticate(current -> com.arte.core.security.RequestSessionAuthority.recheck()
                        .then(Mono.fromRunnable(() -> {
                            delivered.incrementAndGet();
                            lookup = Mono.empty();
                        }))
                        .then(com.arte.core.security.RequestSessionAuthority.recheck())
                        .then(Mono.fromRunnable(delivered::incrementAndGet))).block(Duration.ofSeconds(5)));
        assertEquals(1, delivered.get());
    }

    private void assertAuthorityUnavailable() {
        authenticate(ignored -> Mono.error(new AssertionError("Unexpected downstream request")))
                .block(Duration.ofSeconds(7));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
        assertTrue(exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(1))
                .contains("PLATFORM_AUTHORITY_UNAVAILABLE"));
    }

    private Mono<Void> authenticate(WebFilterChain chain) {
        var tokens = (TokenService) Proxy.newProxyInstance(TokenService.class.getClassLoader(),
                new Class<?>[]{TokenService.class}, (proxy, method, arguments) -> switch (method.getName()) {
                    case "getToken" -> "token";
                    case "verifyToken" -> true;
                    case "getUserDetailsByToken" -> lookup;
                    case "renewal" -> renewal;
                    default -> throw new AssertionError(method.getName());
                });
        return ReflectionTestUtils.invokeMethod(ReactiveWebSecurityConfig.class, "authenticate", exchange, chain, tokens);
    }
}
