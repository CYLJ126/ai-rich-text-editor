package com.arte.app.platform.ai;

import com.arte.ai.api.control.ConnectionManager;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.config.AiHttpProperties;
import com.arte.ai.infrastructure.http.*;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.app.platform.ai.tool.McpHealthToolProperties;
import com.arte.core.pojo.reference.DefinitionRef;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * MCP 工具隔离装配；无启动外联、不自动发现／发布／建绑，不借用模型预算或模型连接资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/21 12:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({McpHealthToolProperties.class, AiHttpProperties.class})
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public class PlatformMcpToolConfiguration {

    private static ConnectionDefinition connection(McpHealthToolProperties properties) {
        return new ConnectionDefinition(new DefinitionRef("connection", "arte-mcp-health", properties.version()), "arte-mcp-health", com.arte.ai.pojo.tool.ToolDefinitionRevision.MCP_PROTOCOL,
                properties.endpoint(), null, ConnectionDefinition.State.ENABLED, Duration.ofSeconds(3), Duration.ofSeconds(5), 65536);
    }

    @Bean(name = "aiToolMcpRuntime", destroyMethod = "close")
    HttpConnectionRuntime runtime(McpHealthToolProperties properties, AiHttpProperties http, PlatformToolManagementAccess platform,
                                  AdmissionAuthorization authorization, @Qualifier("aiClock") Clock clock) {
        var bing = ModelScopeBingToolAdapter.connectionDefinition();
        var definitions = new HashMap<DefinitionRef, ConnectionDefinition>();
        definitions.put(bing.definition(), bing);
        var origins = new ArrayList<>(properties.allowedOrigins());
        URI bingOrigin = bing.endpoint().resolve("/");
        if (!HttpEgressPolicy.allows(origins, bing.endpoint())) origins.add(bingOrigin);
        if (properties.enabled()) {
            var health = connection(properties);
            definitions.put(health.definition(), health);
        }
        ConnectionManager connections = (reference, context) -> {
            ConnectionDefinition selected = definitions.get(reference);
            if (selected == null || context.budgetRef() != null) return Mono.error(new AccessDeniedException("MCP connection denied"));
            return platform.authorizeConnectionUse(context).thenReturn(selected);
        };
        return new HttpConnectionRuntime(connections, authorization, (reference, context) ->
                Mono.error(new IllegalStateException("MCP tool credentials unsupported")),
                http.toolMcp(), clock, new HttpEgressPolicy(() -> origins));
    }

    @Bean
    @ConditionalOnProperty(name = "arte.ai-tool-mcp.endpoint")
    McpHealthToolAdapter mcpHealthTool(McpHealthToolProperties properties, @Qualifier("aiToolMcpRuntime") HttpConnectionRuntime runtime) {
        return new McpHealthToolAdapter(connection(properties), new McpStreamableHttpTransport(runtime));
    }

    @Bean
    ModelScopeBingToolAdapter modelScopeBingToolAdapter(@Qualifier("aiToolMcpRuntime") HttpConnectionRuntime runtime) {
        return new ModelScopeBingToolAdapter(runtime);
    }
}
