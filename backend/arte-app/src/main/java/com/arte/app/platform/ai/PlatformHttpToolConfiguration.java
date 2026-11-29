package com.arte.app.platform.ai;

import com.arte.ai.api.control.ConnectionManager;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.config.AiHttpProperties;
import com.arte.ai.infrastructure.http.HttpConnectionRuntime;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.infrastructure.http.HttpHealthToolAdapter;
import com.arte.ai.infrastructure.http.HttpJsonGetTransport;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.app.platform.ai.tool.HttpHealthToolProperties;
import com.arte.core.pojo.reference.DefinitionRef;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;

/**
 * HTTP 工具隔离装配；无启动外联、不自动发现／发布／建绑，不借用模型预算或模型连接资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/21 12:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({HttpHealthToolProperties.class, AiHttpProperties.class})
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public class PlatformHttpToolConfiguration {

    private static ConnectionDefinition connection(HttpHealthToolProperties properties) {
        return new ConnectionDefinition(new DefinitionRef("connection", "arte-http-health", properties.version()), "arte-http-health", HttpJsonGetTransport.PROTOCOL,
                properties.endpoint(), null, ConnectionDefinition.State.ENABLED, Duration.ofSeconds(3), Duration.ofSeconds(5), 65536);
    }

    @Bean(name = "aiToolHttpRuntime", destroyMethod = "close")
    @ConditionalOnProperty(name = "arte.ai-tool-http.endpoint")
    HttpConnectionRuntime runtime(HttpHealthToolProperties properties, AiHttpProperties http, PlatformToolManagementAccess platform,
                                  AdmissionAuthorization authorization, @Qualifier("aiClock") Clock clock) {
        var definition = connection(properties);
        // 受理资格不冻结授权；获取连接及真正发送前再次复核当前平台身份、空间、AI 资格和工具使用权。
        ConnectionManager connections = (reference, context) -> {
            if (!reference.equals(definition.definition()) || context.budgetRef() != null)
                return Mono.error(new org.springframework.security.access.AccessDeniedException("HTTP connection denied"));
            return platform.authorizeConnectionUse(context).thenReturn(definition);
        };
        return new HttpConnectionRuntime(connections, authorization,
                (reference, context) -> Mono.error(new IllegalStateException("HTTP tool credentials unsupported")),
                http.toolHttp(), clock, new HttpEgressPolicy(properties::allowedOrigins));
    }

    @Bean
    @ConditionalOnProperty(name = "arte.ai-tool-http.endpoint")
    HttpHealthToolAdapter httpHealthTool(HttpHealthToolProperties properties, @Qualifier("aiToolHttpRuntime") HttpConnectionRuntime runtime) {
        return new HttpHealthToolAdapter(connection(properties), new HttpJsonGetTransport(runtime));
    }
}
