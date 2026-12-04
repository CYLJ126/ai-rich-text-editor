package com.arte.app.config;

import com.arte.core.constant.McpRequestAttributes;
import com.arte.core.security.RequestSessionAuthority;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.ai.mcp.server.webflux.transport.WebFluxStreamableServerTransportProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/**
 * MCP Streamable HTTP 的响应式传输与当前请求身份提取。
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
    WebFilter mcpRequestAuthentication(McpServerStreamableHttpProperties properties) {
        return (exchange, chain) -> {
            if (!exchange.getRequest().getPath().pathWithinApplication().value().equals(properties.getMcpEndpoint()))
                return chain.filter(exchange);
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
    WebFluxStreamableServerTransportProvider transport(JsonMapper mapper, McpServerStreamableHttpProperties properties) {
        return WebFluxStreamableServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(mapper))
                .messageEndpoint(properties.getMcpEndpoint())
                .disallowDelete(properties.isDisallowDelete())
                .keepAliveInterval(properties.getKeepAliveInterval())
                .contextExtractor(request -> {
                    Object auth = request.attributes().get(McpRequestAttributes.AUTHENTICATED_REQUEST);
                    Object authority = request.attributes().get(McpRequestAttributes.RECHECK_REQUEST_SESSION);
                    return auth instanceof Authentication && authority instanceof Mono<?>
                            ? McpTransportContext.create(Map.of(McpRequestAttributes.AUTHENTICATED_REQUEST, auth,
                                    McpRequestAttributes.RECHECK_REQUEST_SESSION, authority))
                            : McpTransportContext.EMPTY;
                }).build();
    }
}
