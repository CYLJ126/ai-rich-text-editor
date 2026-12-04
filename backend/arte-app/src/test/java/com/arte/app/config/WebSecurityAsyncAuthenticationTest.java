package com.arte.app.config;

import com.arte.app.api.rbac.TokenService;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.service.rbac.TokenServiceImpl;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.UserOnlineInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.client.RedisException;
import org.springframework.boot.web.context.reactive.AnnotationConfigReactiveWebApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.config.EnableWebFlux;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证真实 WebFlux 安全链在普通响应和事件流上的身份传播，签名与会话存储使用测试替身。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/22 16:51 ✾
 */
class WebSecurityAsyncAuthenticationTest {
    private AnnotationConfigReactiveWebApplicationContext context;
    private WebTestClient http;
    private Calls calls;

    @BeforeEach
    void setup() {
        context = new AnnotationConfigReactiveWebApplicationContext();
        context.register(TestConfiguration.class, ReactiveWebSecurityConfig.class, AsyncController.class);
        context.refresh();
        calls = context.getBean(Calls.class);
        http = WebTestClient.bindToApplicationContext(context).configureClient().responseTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void cleanup() {
        context.close();
    }

    @Test
    void monoRetainsIdentityAcrossThreadsWithoutCreatingSession() {
        http.post().uri("/secured-async/result").headers(headers -> headers.setBearerAuth("valid-token"))
                .exchange().expectStatus().isOk().expectHeader().doesNotExist(HttpHeaders.SET_COOKIE)
                .expectBody(String.class).isEqualTo("tester");
        assertEquals(1, calls.verifications.get());
        assertEquals(1, calls.renewals.get());
        assertEquals(1, calls.controller.get());
    }

    @Test
    void sseRetainsIdentityInsideDelayedBody() {
        Flux<ServerSentEvent<String>> events = http.post().uri("/secured-async/stream").accept(MediaType.TEXT_EVENT_STREAM)
                .headers(headers -> headers.setBearerAuth("valid-token"))
                .exchange().expectStatus().isOk().expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                .expectHeader().doesNotExist(HttpHeaders.SET_COOKIE)
                .returnResult(new ParameterizedTypeReference<ServerSentEvent<String>>() {}).getResponseBody();
        StepVerifier.create(events.map(ServerSentEvent::data)).expectNext("tester").verifyComplete();
        assertEquals(1, calls.verifications.get());
        assertEquals(1, calls.renewals.get());
        assertEquals(1, calls.controller.get());
    }

    @Test
    void missingOrInvalidTokenCannotReachProtectedController() {
        assertSecurityFailure(http.post().uri("/secured-async/result").exchange(), HttpStatus.UNAUTHORIZED, "PLATFORM_UNAUTHENTICATED");
        assertSecurityFailure(http.post().uri("/secured-async/result").headers(headers -> headers.setBearerAuth("invalid-token"))
                .exchange(), HttpStatus.UNAUTHORIZED, "PLATFORM_UNAUTHENTICATED");
        assertEquals(0, calls.controller.get());
        assertEquals(0, calls.renewals.get());
    }

    @Test
    void authenticationDoesNotCarryOverToAnotherRequest() {
        http.post().uri("/secured-async/result").headers(headers -> headers.setBearerAuth("valid-token"))
                .exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("tester");
        assertSecurityFailure(http.post().uri("/secured-async/result").exchange(), HttpStatus.UNAUTHORIZED, "PLATFORM_UNAUTHENTICATED");
        assertEquals(1, calls.controller.get());
    }

    @Test
    void methodAuthorizationStillEnforcesAuthorities() {
        assertSecurityFailure(http.post().uri("/secured-async/restricted").headers(headers -> headers.setBearerAuth("valid-token"))
                .exchange(), HttpStatus.FORBIDDEN, "PLATFORM_ACCESS_DENIED");
        assertEquals(0, calls.controller.get());
    }

    @Test
    void noticeReadUsesJson401AndCanResumeWithValidLogin() {
        assertSecurityFailure(http.get().uri("/secured-async/events").exchange(), HttpStatus.UNAUTHORIZED, "PLATFORM_UNAUTHENTICATED");
        assertEquals(0, calls.controller.get());
        http.get().uri("/secured-async/events").headers(headers -> headers.setBearerAuth("valid-token"))
                .exchange().expectStatus().isOk().expectHeader().doesNotExist(HttpHeaders.SET_COOKIE)
                .expectBody(String.class).isEqualTo("notices");
        assertEquals(1, calls.controller.get());
    }

    @Test
    void unavailableSessionStoreReturns503BeforeReachingTheProtectedController() {
        calls.sessionFailure = new RedisException("session store unavailable");
        assertSecurityFailure(http.post().uri("/secured-async/result").headers(headers -> headers.setBearerAuth("valid-token"))
                .exchange(), HttpStatus.SERVICE_UNAVAILABLE, "PLATFORM_AUTHORITY_UNAVAILABLE");
        assertEquals(0, calls.renewals.get());
        assertEquals(0, calls.controller.get());
    }

    @Test
    void disabledIdentityCannotReachControllerOrRenewToken() {
        calls.status = StatusEnum.CLOSED;
        assertSecurityFailure(http.post().uri("/secured-async/result").headers(headers -> headers.setBearerAuth("valid-token"))
                .exchange(), HttpStatus.UNAUTHORIZED, "PLATFORM_UNAUTHENTICATED");
        assertEquals(0, calls.renewals.get());
        assertEquals(0, calls.controller.get());
    }

    @Test
    void malformedBearerHeaderDoesNotTriggerVerification() {
        assertSecurityFailure(http.post().uri("/secured-async/result").header(HttpHeaders.AUTHORIZATION, "Bearer ")
                .exchange(), HttpStatus.UNAUTHORIZED, "PLATFORM_UNAUTHENTICATED");
        assertEquals(0, calls.verifications.get());
    }

    private static void assertSecurityFailure(WebTestClient.ResponseSpec response, HttpStatus status, String code) {
        response.expectStatus().isEqualTo(status)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.SET_COOKIE)
                .expectBody().jsonPath("$.success").isEqualTo(false).jsonPath("$.code").isEqualTo(code)
                .jsonPath("$.desc").isNotEmpty();
    }

    /**
     * 记录测试会话的认证、续期和控制器调用。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/22 16:51 ✾
     */
    static final class Calls {
        StatusEnum status = StatusEnum.DOING;
        RuntimeException sessionFailure;
        final AtomicInteger verifications = new AtomicInteger();
        final AtomicInteger renewals = new AtomicInteger();
        final AtomicInteger controller = new AtomicInteger();
    }

    /**
     * 提供内存会话并使用应用实际 Bearer 解析器的 WebFlux 测试装配。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/22 16:51 ✾
     */
    @Configuration(proxyBeanMethods = false)
    @EnableWebFlux
    static class TestConfiguration {
        @Bean
        Calls calls() {
            return new Calls();
        }

        @Bean
        TokenService tokenService(Calls calls) {
            var properties = new WebSecurityProperties();
            properties.setHeader(HttpHeaders.AUTHORIZATION);
            properties.setTokenStartWith("Bearer");
            var parser = new TokenServiceImpl();
            ReflectionTestUtils.setField(parser, "webSecurityProperties", properties);
            return (TokenService) Proxy.newProxyInstance(TokenService.class.getClassLoader(),
                    new Class<?>[]{TokenService.class}, (proxy, method, arguments) -> switch (method.getName()) {
                        case "getToken" -> parser.getToken((HttpHeaders) arguments[0]);
                        case "verifyToken" -> {
                            calls.verifications.incrementAndGet();
                            yield "valid-token".equals(arguments[0]);
                        }
                        case "getUserDetailsByToken" -> calls.sessionFailure != null ? Mono.error(calls.sessionFailure)
                                : Mono.just(new JwtUserDto(new UserOnlineInfo().setId(1L).setUserName("tester")
                                        .setStatus(calls.status).setMenuOperations(List.of("ROLE_USER"))));
                        case "renewal" -> {
                            calls.renewals.incrementAndGet();
                            yield Mono.just(true);
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }
    }

    /**
     * 提供切线程后才读取响应式认证的普通接口和 SSE 接口。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/22 16:51 ✾
     */
    @RestController
    @RequestMapping("/secured-async")
    @PreAuthorize("isAuthenticated()")
    public static class AsyncController {
        private final Calls calls;

        AsyncController(Calls calls) {
            this.calls = calls;
        }

        @GetMapping("/events")
        public Mono<String> events() {
            calls.controller.incrementAndGet();
            return Mono.just("notices");
        }

        @PostMapping("/result")
        public Mono<String> result() {
            calls.controller.incrementAndGet();
            return verifiedName();
        }

        @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        public Flux<ServerSentEvent<String>> stream() {
            calls.controller.incrementAndGet();
            return verifiedName().map(name -> ServerSentEvent.builder(name).id("1").event("invocation").build()).flux();
        }

        @PostMapping("/restricted")
        @PreAuthorize("hasAuthority('SPECIAL')")
        public Mono<String> restricted() {
            calls.controller.incrementAndGet();
            return Mono.just("must-not-be-returned");
        }

        private Mono<String> verifiedName() {
            return Mono.delay(Duration.ofMillis(10)).then(ReactiveSecurityContextHolder.getContext())
                    .map(security -> security.getAuthentication().getName());
        }
    }
}
