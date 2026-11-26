package com.arte.app.config;

import com.arte.app.config.bean.LoginProperties;
import com.arte.app.config.bean.WebSecurityProperties;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.webflux.autoconfigure.WebHttpHandlerBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UserDetailsRepositoryReactiveAuthenticationManager;
import org.springframework.security.core.userdetails.ReactiveUserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.util.concurrent.Queues;
import tools.jackson.databind.json.JsonMapper;

import java.util.concurrent.Semaphore;


/**
 * Web 配置
 *
 * @author zhangsc
 * @since 2024/7/12 10:57
 */
@Configuration(proxyBeanMethods = false)
public class WebConfig implements WebFluxConfigurer {

    private static final int MULTIPART_REQUESTS = 6;
    private static final String MULTIPART_PREFIX = "multipart/";

    private final Semaphore multipartRequests = new Semaphore(MULTIPART_REQUESTS);
    // 为每个已接入请求预留 WebFlux 并行删除 Part 的任务以及解析、写盘和读盘任务。
    private final Scheduler multipartIo = Schedulers.newBoundedElastic(
            2, MULTIPART_REQUESTS * (Queues.SMALL_BUFFER_SIZE + 4), "multipart-io");

    @Resource
    private JsonMapper objectMapper;

    @Bean
    @ConfigurationProperties(prefix = "login")
    public LoginProperties loginProperties() {
        return new LoginProperties();
    }

    @Bean
    @ConfigurationProperties(prefix = "jwt")
    public WebSecurityProperties securityProperties() {
        return new WebSecurityProperties();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        // 密码加密方式
        return new BCryptPasswordEncoder();
    }

    @Bean
    public ReactiveAuthenticationManager reactiveAuthenticationManager(ReactiveUserDetailsService users, PasswordEncoder encoder) {
        var manager = new UserDetailsRepositoryReactiveAuthenticationManager(users);
        manager.setPasswordEncoder(encoder);
        return manager;
    }

    @Bean
    WebHttpHandlerBuilderCustomizer multipartAdmission() {
        return builder -> builder.httpHandlerDecorator(handler -> (request, response) -> {
            if (!isMultipart(request.getHeaders())) {
                return handler.handle(request, response);
            }
            // 绑定 HTTP 处理周期，让成功和错误响应在 Spring 完成文件清理后释放工作位。
            return Mono.defer(() -> {
                if (!multipartRequests.tryAcquire()) {
                    response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                    return response.setComplete();
                }
                return Mono.using(() -> multipartRequests, ignored -> handler.handle(request, response), Semaphore::release);
            });
        });
    }

    @Bean
    WebFilter cleanupCancelledMultipart() {
        return (exchange, chain) -> {
            if (!isMultipart(exchange.getRequest().getHeaders())) {
                return chain.filter(exchange);
            }
            // 正常完成与异常响应由 WebFlux 清理，连接取消需要单独归还已解析的 Part。
            return Mono.usingWhen(Mono.just(exchange), chain::filter,
                    ignored -> Mono.empty(), (ignored, failure) -> Mono.empty(), ServerWebExchange::cleanupMultipart);
        };
    }

    @Override
    public void configureHttpMessageCodecs(ServerCodecConfigurer configurer) {
        configurer.defaultCodecs().jacksonJsonDecoder(new JacksonJsonDecoder(objectMapper));
        configurer.defaultCodecs().jacksonJsonEncoder(new JacksonJsonEncoder(objectMapper));
        configurer.defaultCodecs().configureDefaultCodec(codec -> {
            if (codec instanceof DefaultPartHttpMessageReader reader) {
                reader.setBlockingOperationScheduler(multipartIo);
            }
        });
    }

    @PreDestroy
    void disposeMultipartIo() {
        multipartIo.dispose();
    }

    private static boolean isMultipart(HttpHeaders headers) {
        String contentType = headers.getFirst(HttpHeaders.CONTENT_TYPE);
        return contentType != null
                && contentType.stripLeading().regionMatches(true, 0, MULTIPART_PREFIX, 0, MULTIPART_PREFIX.length());
    }
}
