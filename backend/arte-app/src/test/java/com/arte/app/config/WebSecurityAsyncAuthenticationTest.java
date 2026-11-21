package com.arte.app.config;

import com.arte.app.api.rbac.OnlineService;
import com.arte.app.api.rbac.TokenService;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.web.filter.AuthenticationTokenFilter;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.UserContext;
import com.arte.core.pojo.UserOnlineInfo;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * 真实 SecurityFilterChain + JWT 过滤器 + MVC Mono 异步分发；身份服务使用内存替身。
 */
class WebSecurityAsyncAuthenticationTest {
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;
    private Calls calls;

    @BeforeEach
    void setup() {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(TestConfiguration.class);
        context.refresh();
        calls = context.getBean(Calls.class);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        UserContext.clear();
        if (context != null) context.close();
    }

    @Test
    void authenticatedMonoResponseRetainsIdentityAcrossAsyncDispatchWithoutSession() throws Exception {
        var pending = mvc.perform(post("/secured-async/result")
                .header("Authorization", "Bearer valid-token")).andReturn();
        assertTrue(pending.getRequest().isAsyncStarted());
        pending.getAsyncResult(5000);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        assertNull(pending.getRequest().getSession(false));
        SecurityContextHolder.clearContext();
        // ASYNC must restore the saved request context rather than revalidate JWT.
        pending.getRequest().removeHeader("Authorization");
        var completed = mvc.perform(asyncDispatch(pending)).andReturn();
        assertEquals(DispatcherType.ASYNC, completed.getRequest().getDispatcherType());
        assertEquals("authenticated-result", completed.getResponse().getContentAsString());
        assertNull(completed.getRequest().getSession(false));
        assertEquals(1, calls.verifications.get());
        assertEquals(1, calls.renewals.get());
        assertEquals(1, calls.controller.get());
    }

    @Test
    void authenticatedSseRetainsIdentityAcrossBothAsyncDispatches() throws Exception {
        var pending = mvc.perform(post("/secured-async/stream").accept(MediaType.TEXT_EVENT_STREAM)
                .header("Authorization", "Bearer valid-token")).andReturn();
        pending.getAsyncResult(5000);
        pending.getRequest().removeHeader("Authorization");
        SecurityContextHolder.clearContext();
        var stream = mvc.perform(asyncDispatch(pending)).andReturn();
        stream.getAsyncResult(5000);
        SecurityContextHolder.clearContext();
        var completed = mvc.perform(asyncDispatch(stream)).andReturn();
        assertEquals(200, completed.getResponse().getStatus());
        assertTrue(completed.getResponse().getContentType().startsWith("text/event-stream"));
        assertTrue(completed.getResponse().getContentAsString().contains("data:completed"));
        assertNull(completed.getRequest().getSession(false));
        assertEquals(1, calls.verifications.get());
        assertEquals(1, calls.renewals.get());
        assertEquals(1, calls.controller.get());
    }

    @Test
    void missingOrInvalidTokenCannotReachProtectedController() throws Exception {
        var missing = mvc.perform(post("/secured-async/result")).andReturn();
        assertFalse(missing.getRequest().isAsyncStarted());
        assertSecurityFailure(missing, 401, "PLATFORM_UNAUTHENTICATED");
        var invalid = mvc.perform(post("/secured-async/result")
                .header("Authorization", "Bearer invalid-token")).andReturn();
        assertFalse(invalid.getRequest().isAsyncStarted());
        assertSecurityFailure(invalid, 401, "PLATFORM_UNAUTHENTICATED");
        assertEquals(0, calls.controller.get());
    }

    @Test
    void authenticationDoesNotCarryOverToAnotherRequest() throws Exception {
        var pending = mvc.perform(post("/secured-async/result")
                .header("Authorization", "Bearer valid-token")).andReturn();
        pending.getAsyncResult(5000);
        var completed = mvc.perform(asyncDispatch(pending)).andReturn();
        assertEquals("authenticated-result", completed.getResponse().getContentAsString());
        var next = mvc.perform(post("/secured-async/result")).andReturn();
        assertFalse(next.getRequest().isAsyncStarted());
        assertSecurityFailure(next, 401, "PLATFORM_UNAUTHENTICATED");
        assertNull(next.getRequest().getSession(false));
        assertEquals(1, calls.controller.get());
    }

    @Test
    void asyncDispatchWithoutSavedAuthenticationIsStillDenied() throws Exception {
        var result = mvc.perform(post("/secured-async/result").with(request -> {
            request.setDispatcherType(DispatcherType.ASYNC);
            return request;
        })).andReturn();
        assertSecurityFailure(result, 401, "PLATFORM_UNAUTHENTICATED");
        assertEquals(0, calls.controller.get());
    }

    @Test
    void methodAuthorizationStillEnforcesAuthorities() throws Exception {
        var result = mvc.perform(post("/secured-async/restricted")
                .header("Authorization", "Bearer valid-token")).andReturn();
        assertSecurityFailure(result, 403, "PLATFORM_ACCESS_DENIED");
        assertEquals(0, calls.controller.get());
    }

    private static void assertSecurityFailure(MvcResult result, int status, String code) throws Exception {
        assertEquals(status, result.getResponse().getStatus());
        assertTrue(result.getResponse().getContentType().startsWith("application/json"));
        assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
        var body = JsonMapper.builder().build().readTree(result.getResponse().getContentAsString());
        assertFalse(body.path("success").asBoolean(true));
        assertEquals(code, body.path("code").asText());
        assertFalse(body.path("desc").asText().isBlank());
    }

    @Test
    void synchronousNoticeReadUsesJson401AndCanResumeWithValidLogin() throws Exception {
        var rejected = mvc.perform(get("/secured-async/events")).andReturn();
        assertSecurityFailure(rejected, 401, "PLATFORM_UNAUTHENTICATED");
        assertEquals(0, calls.controller.get());
        var accepted = mvc.perform(get("/secured-async/events")
                .header("Authorization", "Bearer valid-token")).andReturn();
        assertEquals(200, accepted.getResponse().getStatus());
        assertEquals("notices", accepted.getResponse().getContentAsString());
        assertEquals(1, calls.controller.get());
        assertNull(accepted.getRequest().getSession(false));
    }

    @Test
    void unavailableSessionStoreReturns503BeforeReachingTheProtectedController() throws Exception {
        calls.sessionFailure = new org.redisson.client.RedisException("session store unavailable");
        var response = mvc.perform(post("/secured-async/result").header("Authorization", "Bearer valid-token")).andReturn();
        assertEquals(503, response.getResponse().getStatus());
        assertFalse(response.getRequest().isAsyncStarted());
        assertEquals(0, calls.renewals.get());
        assertEquals(0, calls.controller.get());
    }

    static final class Calls {
        StatusEnum status = StatusEnum.DOING;
        RuntimeException sessionFailure;
        final AtomicInteger verifications = new AtomicInteger();
        final AtomicInteger renewals = new AtomicInteger();
        final AtomicInteger controller = new AtomicInteger();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(WebSecurityConfig.class)
    static class TestConfiguration {
        @Bean
        Calls calls() {
            return new Calls();
        }

        @Bean
        AuthenticationTokenFilter authenticationTokenFilter() {
            return new AuthenticationTokenFilter();
        }

        @Bean
        WebSecurityProperties webSecurityProperties() {
            var properties = new WebSecurityProperties();
            properties.setHeader("Authorization");
            properties.setTokenStartWith("Bearer");
            return properties;
        }

        @Bean
        TokenService tokenService(Calls calls) {
            return stub(TokenService.class, (proxy, method, arguments) -> switch (method.getName()) {
                case "verifyToken" -> {
                    calls.verifications.incrementAndGet();
                    yield "valid-token".equals(arguments[0]);
                }
                case "getUserDetailsByToken" -> calls.sessionFailure != null ? Mono.error(calls.sessionFailure) : Mono.just(new JwtUserDto(new UserOnlineInfo().setId(1L).setUserName("tester")
                        .setStatus(calls.status).setMenuOperations(java.util.List.of("ROLE_USER"))));
                case "renewal" -> {
                    calls.renewals.incrementAndGet();
                    yield Mono.just(true);
                }
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }

        @Bean
        OnlineService onlineService() {
            return stub(OnlineService.class, (proxy, method, arguments) -> {
                if (method.getName().equals("getOnlineInfo")) return Mono.just(new UserOnlineInfo().setUserName("tester"));
                throw new UnsupportedOperationException(method.getName());
            });
        }

        @Bean
        AsyncController asyncController(Calls calls) {
            return new AsyncController(calls);
        }

        private static <T> T stub(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, arguments) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "toString" -> "test-" + type.getSimpleName();
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == arguments[0];
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                }
                return handler.invoke(proxy, method, arguments);
            }));
        }
    }

    @Test
    void disabledIdentityCannotReachControllerOrRenewToken() throws Exception {
        calls.status = StatusEnum.CLOSED;
        var result = mvc.perform(post("/secured-async/result").header("Authorization", "Bearer valid-token")).andReturn();
        assertSecurityFailure(result, 401, "PLATFORM_UNAUTHENTICATED");
        assertEquals(0, calls.renewals.get());
        assertEquals(0, calls.controller.get());
        assertFalse(UserContext.hasUserOnlineInfo());
    }

    @Test
    void malformedBearerHeaderDoesNotFailWithServerError() throws Exception {
        var result = mvc.perform(post("/secured-async/result").header("Authorization", "Bearer ")).andReturn();
        assertSecurityFailure(result, 401, "PLATFORM_UNAUTHENTICATED");
        assertEquals(0, calls.verifications.get());
    }

    @RestController
    @RequestMapping("/secured-async")
    @PreAuthorize("isAuthenticated()")
    public static class AsyncController {
        private final Calls calls;

        AsyncController(Calls calls) {
            this.calls = calls;
        }

        @GetMapping("/events")
        public String events() {
            calls.controller.incrementAndGet();
            return "notices";
        }

        @PostMapping("/result")
        public Mono<String> result() {
            calls.controller.incrementAndGet();
            return Mono.delay(Duration.ofMillis(10)).map(ignored -> "authenticated-result");
        }

        @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        public Mono<ResponseEntity<Flux<ServerSentEvent<String>>>> stream() {
            calls.controller.incrementAndGet();
            var body = Flux.just(ServerSentEvent.builder("accepted").id("1").event("invocation").build(),
                            ServerSentEvent.builder("completed").id("2").event("invocation").build())
                    .delayElements(Duration.ofMillis(20));
            return Mono.just(ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(body));
        }

        @PostMapping("/restricted")
        @PreAuthorize("hasAuthority('SPECIAL')")
        public Mono<String> restricted() {
            calls.controller.incrementAndGet();
            return Mono.just("must-not-be-returned");
        }
    }
}
