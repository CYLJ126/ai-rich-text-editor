package com.arte.app.config;

import com.arte.ai.application.tool.admission.ToolAdmissionService;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionResultStore;
import com.arte.app.platform.ai.McpToolAuthorization;
import com.arte.app.platform.ai.R2dbcToolUseAuthorization;
import com.arte.app.platform.ai.TextMcpTool;
import com.arte.app.platform.article.ArticleMcpGrants;
import com.arte.app.platform.article.ArticleCatalogAuthority;
import com.arte.app.platform.article.ArticleCatalogMcpTools;
import com.arte.app.platform.article.ArticleMcpOAuthProperties;
import com.arte.app.platform.article.ArticleMcpOAuthTools;
import com.arte.app.platform.article.R2dbcArticleSourceAuthorization;
import com.arte.app.platform.article.R2dbcArticleWritingQueries;
import com.arte.app.platform.article.R2dbcArticleReadSessionExchange;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.feature.McpAsyncTool;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.ai.mcp.annotation.provider.tool.AsyncModernMcpToolProvider;
import org.springframework.ai.mcp.modern.InMemoryAsyncToolRepository;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerJsonMapperAutoConfiguration;
import org.springframework.ai.mcp.server.webflux.transport.modern.WebFluxMcpTransport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import static com.arte.app.platform.article.ArticleMcpOAuthProperties.METADATA_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.CATALOG_METADATA_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.CATALOG_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.CATALOG_SCOPE;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.READ_SCOPE;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.TOOL_METADATA_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.TOOL_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.TOOL_SCOPE;
import static com.arte.app.platform.article.ArticleMcpOAuthTools.GRANT_ATTRIBUTE;
import static com.arte.app.platform.article.ArticleMcpOAuthTools.REQUEST_ID_ATTRIBUTE;
import static com.arte.app.platform.article.ArticleMcpOAuthTools.AUTHORITY_UNAVAILABLE;
import static com.arte.app.platform.article.ArticleMcpOAuthTools.GRANT_INVALID;

/**
 * 独立装配 OAuth MCP 目录和传输。站点入口继续由 Spring AI 自动装配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
public class ArticleMcpOAuthEndpoint {
    private static final Set<String> TOOLS = Set.of("article.v1.search", "article.v1.read_version", "article.v1.list_collections");

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "arte.article.mcp.oauth", name = "enabled", havingValue = "true")
    OAuthTransport articleOAuthTransport(ArticleMcpGrants grants, R2dbcArticleWritingQueries queries,
            R2dbcArticleSourceAuthorization sources, @Qualifier("mcpServerJsonMapper") ObjectProvider<JsonMapper> stationMapper,
            @Value("${arte.article.search.cursor-key:}") String cursorKey) {
        requireCursorKey(cursorKey);
        JsonMapper json = stationMapper.getIfAvailable(() -> new McpServerJsonMapperAutoConfiguration().mcpServerJsonMapper());
        return transport(json, PATH, "arte-article-oauth", new ArticleMcpOAuthTools(grants, queries, sources, json), TOOLS);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "arte.article.mcp.oauth", name = "catalog-enabled", havingValue = "true")
    OAuthTransport articleCatalogTransport(ArticleCatalogAuthority authority, R2dbcArticleReadSessionExchange publications,
            @Qualifier("mcpServerJsonMapper") ObjectProvider<JsonMapper> stationMapper,
            @Value("${arte.article.search.cursor-key:}") String cursorKey) {
        requireCursorKey(cursorKey);
        JsonMapper json = stationMapper.getIfAvailable(() -> new McpServerJsonMapperAutoConfiguration().mcpServerJsonMapper());
        return transport(json, CATALOG_PATH, "arte-article-catalog", new ArticleCatalogMcpTools(authority, publications, json),
                Set.of(ArticleCatalogMcpTools.TOOL));
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "arte.article.mcp.oauth", name = "tools-enabled", havingValue = "true")
    OAuthTransport textToolTransport(ToolAdmissionService admission, ExecutionLookupStore executions, ExecutionResultStore results,
            R2dbcToolUseAuthorization platform, McpToolAuthorization authority, @Qualifier("aiClock") Clock clock,
            @Qualifier("mcpServerJsonMapper") ObjectProvider<JsonMapper> stationMapper) {
        JsonMapper json = stationMapper.getIfAvailable(() -> new McpServerJsonMapperAutoConfiguration().mcpServerJsonMapper());
        return transport(json, TOOL_PATH, "arte-text-tools", new TextMcpTool(admission, executions, results, platform, authority, clock), Set.of(TextMcpTool.NAME));
    }

    private static OAuthTransport transport(JsonMapper json, String path, String name, Object handlers, Set<String> allowlist) {
        List<McpAsyncTool> tools = new AsyncModernMcpToolProvider(List.of(handlers)).getTools();
        if (tools.size() != allowlist.size() || !tools.stream().map(tool -> tool.definition().name())
                .collect(Collectors.toUnmodifiableSet()).equals(allowlist)) {
            throw new IllegalStateException("Unexpected OAuth MCP tool catalogue");
        }
        JacksonMcpJsonMapper mapper = new JacksonMcpJsonMapper(json);
        McpServer server = McpServer.builder().serverInfo(Implementation.builder(name, "1").build())
                .jsonMapper(mapper).supportedVersions(List.of("2026-07-28"))
                .discoverCache(0, CacheScope.PRIVATE)
                .feature(ToolsFeature.ofAsync(InMemoryAsyncToolRepository.builder().tools(tools).build(), mapper,
                        McpJsonDefaults.getSchemaValidator(), 0, CacheScope.PRIVATE)).build();
        return new OAuthTransport(WebFluxMcpTransport.builder(server).jsonMapper(mapper).endpoint(path)
                .errorStatus(GRANT_INVALID, HttpStatus.UNAUTHORIZED.value())
                .errorStatus(AUTHORITY_UNAVAILABLE, HttpStatus.SERVICE_UNAVAILABLE.value())
                .maxRequestSize(64 * 1024).contextExtractor(request -> request.attribute(GRANT_ATTRIBUTE)
                        .map(grant -> McpTransportContext.create(Map.of(GRANT_ATTRIBUTE, grant,
                                REQUEST_ID_ATTRIBUTE, request.exchange().getRequest().getId())))
                        .orElse(McpTransportContext.EMPTY)).build());
    }

    private static void requireCursorKey(String cursorKey) {
        if (cursorKey.isBlank()) {
            throw new IllegalArgumentException("Article OAuth MCP requires the shared article cursor key");
        }
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.mcp.oauth", name = "enabled", havingValue = "true")
    RouterFunction<ServerResponse> articleOAuthMcpRoutes(@Qualifier("articleOAuthTransport") OAuthTransport oauth, ArticleMcpOAuthProperties properties) {
        return routes(oauth, properties, PATH, METADATA_PATH, READ_SCOPE, ArticleMcpGrants.Grant.class);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.mcp.oauth", name = "catalog-enabled", havingValue = "true")
    RouterFunction<ServerResponse> articleCatalogMcpRoutes(@Qualifier("articleCatalogTransport") OAuthTransport oauth,
            ArticleMcpOAuthProperties properties) {
        return routes(oauth, properties, CATALOG_PATH, CATALOG_METADATA_PATH, CATALOG_SCOPE, ArticleCatalogAuthority.Access.class);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.mcp.oauth", name = "tools-enabled", havingValue = "true")
    RouterFunction<ServerResponse> toolMcpRoutes(@Qualifier("textToolTransport") OAuthTransport oauth, ArticleMcpOAuthProperties properties) {
        return routes(oauth, properties, TOOL_PATH, TOOL_METADATA_PATH, TOOL_SCOPE, ArticleMcpGrants.Grant.class);
    }

    private static RouterFunction<ServerResponse> routes(OAuthTransport oauth, ArticleMcpOAuthProperties properties,
            String path, String metadataPath, String scope, Class<?> identityType) {
        RouterFunction<ServerResponse> transport = oauth.transport().getRouterFunction().filter((request, next) -> request.principal()
                .ofType(Authentication.class).map(Authentication::getPrincipal).ofType(identityType)
                .flatMap(grant -> {
                    request.attributes().put(GRANT_ATTRIBUTE, grant);
                    return next.handle(request).doOnNext(response -> {
                        if (response.statusCode().value() == 401) {
                            request.exchange().getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE,
                                    ArticleMcpOAuthSecurity.challengeValue(properties, metadataPath, scope) + ", error=\"invalid_token\"");
                        }
                    });
                }).switchIfEmpty(ServerResponse.status(401).build()));
        return RouterFunctions.route().GET(metadataPath, request -> ServerResponse.ok().cacheControl(CacheControl.noStore())
                .bodyValue(Map.of("resource", properties.resource(path), "authorization_servers", List.of(properties.issuer().toString()),
                        "scopes_supported", List.of(scope), "bearer_methods_supported", List.of("header"))))
                .build().and(transport);
    }

    record OAuthTransport(WebFluxMcpTransport transport) implements AutoCloseable {
        @Override
        public void close() {
            transport.closeGracefully();
        }
    }
}
