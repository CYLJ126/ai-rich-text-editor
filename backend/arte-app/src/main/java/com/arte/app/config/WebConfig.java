package com.arte.app.config;

import com.arte.app.config.bean.LoginProperties;
import com.arte.app.config.bean.WebSecurityProperties;
import jakarta.annotation.Resource;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UserDetailsRepositoryReactiveAuthenticationManager;
import org.springframework.security.core.userdetails.ReactiveUserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;


/**
 * Web 配置
 *
 * @author zhangsc
 * @since 2024/7/12 10:57
 */
@Configuration(proxyBeanMethods = false)
public class WebConfig implements WebFluxConfigurer {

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
    WebFilter cleanupCancelledMultipart() {
        return (exchange, chain) -> {
            String contentType = exchange.getRequest().getHeaders().getFirst(HttpHeaders.CONTENT_TYPE);
            String multipart = "multipart/";
            if (contentType == null || !contentType.stripLeading().regionMatches(true, 0, multipart, 0, multipart.length())) {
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
    }
}
