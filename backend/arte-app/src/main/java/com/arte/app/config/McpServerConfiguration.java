package com.arte.app.config;

import com.arte.core.constant.McpRequestAttributes;
import com.arte.core.security.RequestSessionAuthority;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpTransportContextExtractor;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerModernProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * MCP 2026-07-28 从当前请求提取身份和交付前的会话复核条件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/8/27 20:14 ✾
 **/
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@ConditionalOnProperty(name = "spring.ai.mcp.server.enabled", havingValue = "true")
public class McpServerConfiguration {

    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    WebFilter mcpRequestAuthentication(McpServerModernProperties properties) {
        return (exchange, chain) -> {
            if (!exchange.getRequest().getPath().pathWithinApplication().value().equals(properties.getMcpEndpoint())) {
                return chain.filter(exchange);
            }
            return Mono.deferContextual(context -> exchange.getPrincipal().ofType(Authentication.class)
                    .filter(auth -> auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken))
                    .doOnNext(auth -> {
                        exchange.getAttributes().put(McpRequestAttributes.AUTHENTICATED_REQUEST, auth);
                        RequestSessionAuthority.find(context).ifPresent(check ->
                                exchange.getAttributes().put(McpRequestAttributes.RECHECK_REQUEST_SESSION, check));
                    }).then(Mono.defer(() -> chain.filter(exchange))));
        };
    }

    @Bean
    McpTransportContextExtractor<ServerRequest> mcpRequestContext() {
        return request -> {
            Object auth = request.attributes().get(McpRequestAttributes.AUTHENTICATED_REQUEST);
            Object authority = request.attributes().get(McpRequestAttributes.RECHECK_REQUEST_SESSION);
            if (auth instanceof Authentication && authority instanceof Mono<?>) {
                return McpTransportContext.create(Map.of(McpRequestAttributes.AUTHENTICATED_REQUEST, auth,
                        McpRequestAttributes.RECHECK_REQUEST_SESSION, authority));
            }
            return McpTransportContext.EMPTY;
        };
    }
}
