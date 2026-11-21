package com.arte.app.config;

import com.arte.app.config.bean.LoginProperties;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.web.interceptor.ValidateInterceptor;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.*;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UserDetailsRepositoryReactiveAuthenticationManager;
import org.springframework.security.core.userdetails.ReactiveUserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

/**
 * Web 配置
 *
 * @author zhangsc
 * @since 2024/7/12 10:57
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class WebConfig implements WebMvcConfigurer {

    @Resource
    private ValidateInterceptor validateInterceptor;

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

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 权限校验 目前只为adminController服务
        registry.addInterceptor(validateInterceptor)
                .addPathPatterns("/**");
    }


    @Override
    public void configureMessageConverters(HttpMessageConverters.ServerBuilder builder) {
        log.info("添加自定义 HttpMessageConverter");
        builder.addCustomConverter(new StringHttpMessageConverter(StandardCharsets.UTF_8));
        builder.addCustomConverter(new ByteArrayHttpMessageConverter());
        builder.addCustomConverter(new ResourceHttpMessageConverter());
        builder.addCustomConverter(new FormHttpMessageConverter());
        // Jackson3 放最后做兜底 JSON 序列化
        builder.addCustomConverter(new JacksonJsonHttpMessageConverter(objectMapper));
    }

}
