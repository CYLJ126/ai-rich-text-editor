package com.arte.app.platform.persistence;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.web.advice.GlobalExceptionHandler;
import com.arte.app.web.advice.PlatformExceptionHandler;
import com.arte.app.web.aspect.WebAspect;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.serialize.SerializerFactory;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * WebFlux HTTP 绑定、Bean Validation、Web 切面与公共错误契约，供模型和 ACL 验收复用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/31 15:00 ✾
 */
final class ManagementHttpHarness implements AutoCloseable {

    private static final String PRINCIPAL_KEY = "X-Test-Principal";
    private final ConcurrentMap<String, Authentication> principals = new ConcurrentHashMap<>();
    private final WebTestClient client;
    final LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();

    ManagementHttpHarness(Object... controllers) {
        this(platformControllers(controllers));
    }

    ManagementHttpHarness(WebTestClient.ControllerSpec specification) {
        validator.afterPropertiesSet();
        client = specification.validator(validator)
                .webFilter((exchange, chain) -> {
                    String principalKey = exchange.getRequest().getHeaders().getFirst(PRINCIPAL_KEY);
                    Authentication principal = principalKey == null ? null : principals.get(principalKey);
                    if (principal == null) {
                        return chain.filter(exchange);
                    }
                    return chain.filter(exchange.mutate().principal(Mono.just(principal)).build())
                            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(principal));
                })
                .configureClient().responseTimeout(Duration.ofSeconds(15)).build();
    }

    private static WebTestClient.ControllerSpec platformControllers(Object[] controllers) {
        Object[] proxies = new Object[controllers.length];
        for (int i = 0; i < controllers.length; i++) {
            AspectJProxyFactory factory = new AspectJProxyFactory(controllers[i]);
            factory.setProxyTargetClass(true);
            factory.addAspect(new WebAspect());
            proxies[i] = factory.getProxy();
        }
        var mapper = SerializerFactory.buildJsonMapperWithoutTypeProperty();
        return WebTestClient.bindToController(proxies)
                .httpMessageCodecs(codecs -> {
                    codecs.defaultCodecs().jacksonJsonDecoder(new JacksonJsonDecoder(mapper));
                    codecs.defaultCodecs().jacksonJsonEncoder(new JacksonJsonEncoder(mapper));
                })
                .controllerAdvice(new PlatformExceptionHandler(), new GlobalExceptionHandler());
    }

    static Authentication login(AiR2dbcTestDatabase database, long id, String name) {
        var createdAt = database.scalar("SELECT create_time FROM arte_rbac_user WHERE id=?", LocalDateTime.class, id);
        if (createdAt == null) throw new IllegalStateException("Missing test account " + id);
        return login(id, name, createdAt);
    }

    static Authentication login(long id, String name, LocalDateTime createdAt) {
        UserOnlineInfo online = new UserOnlineInfo().setId(id).setUserName(name).setAccountCreatedAt(createdAt);
        return UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(online), null, List.of());
    }

    EntityExchangeResult<String> execute(String path, String body, String key, Authentication auth) {
        String principalKey = UUID.randomUUID().toString();
        WebTestClient.RequestBodySpec request = client.post().uri(path).contentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (auth != null) {
            principals.put(principalKey, auth);
            request.header(PRINCIPAL_KEY, principalKey);
        }
        try {
            if (body != null) {
                return request.bodyValue(body).exchange().expectBody(String.class).returnResult();
            }
            return request.exchange().expectBody(String.class).returnResult();
        } finally {
            principals.remove(principalKey);
        }
    }

    JSONObject ok(String path, String body, String key, Authentication auth) {
        EntityExchangeResult<String> result = execute(path, body, key, auth);
        String contents = result.getResponseBody();
        assertEquals(200, result.getStatus().value(), contents);
        JSONObject value = JSONUtil.parseObj(contents);
        assertTrue(value.getBool("success"), contents);
        return value;
    }

    void rejected(String path, String body, String key, Authentication auth, int status, String code) {
        EntityExchangeResult<String> result = execute(path, body, key, auth);
        String contents = result.getResponseBody();
        assertEquals(status, result.getStatus().value(), contents);
        JSONObject value = JSONUtil.parseObj(contents);
        assertFalse(value.getBool("success"), contents);
        assertEquals("PLATFORM_" + code, value.getStr("code"), contents);
        assertNotNull(result.getResponseHeaders().getFirst("X-Trace-Id"));
    }

    @Override
    public void close() {
        validator.close();
    }
}
