package com.arte.app.config;

import com.arte.ai.web.controller.*;
import com.arte.app.platform.article.ArticleCatalogAuthority;
import com.arte.app.platform.article.ArticleMcpGrants;
import com.arte.app.platform.article.ArticleMcpOAuthProperties;
import com.arte.app.web.controller.platform.WorkspaceAccessController;
import com.arte.app.web.controller.platform.WorkspaceAiConfigurationController;
import com.arte.app.web.controller.platform.WorkspaceController;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.service.rbac.TokenServiceImpl;
import com.arte.core.annotations.AnonymousAccess;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.UserOnlineInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.WebFilterChainProxy;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.reactive.result.method.RequestMappingInfo;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;
import reactor.core.publisher.Mono;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 WebFlux 安全链依据控制器声明分类路由。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/22 16:53 ✾
 */
class WebSecurityConfigTest {
    @Test
    void disabledArticleOAuthPathDoesNotFallThroughToSiteChain() {
        var beans = new DefaultListableBeanFactory();
        ArticleMcpOAuthProperties settings = new ArticleMcpOAuthProperties(false, null, null, false, false);
        var config = new ArticleMcpOAuthSecurity();
        var oauth = config.articleMcpOAuthChain(ServerHttpSecurity.http(), settings, beans.getBeanProvider(ArticleMcpGrants.class));
        var catalog = config.articleCatalogMcpOAuthChain(ServerHttpSecurity.http(), settings, beans.getBeanProvider(ArticleCatalogAuthority.class));
        SecurityWebFilterChain tools = config.toolMcpOAuthChain(ServerHttpSecurity.http(), settings, beans.getBeanProvider(ArticleMcpGrants.class));
        var fallback = ServerHttpSecurity.http().csrf(ServerHttpSecurity.CsrfSpec::disable)
                .authorizeExchange(routes -> routes.anyExchange().permitAll()).build();
        var http = WebTestClient.bindToWebHandler(exchange -> exchange.getResponse().setComplete())
                .webFilter(new WebFilterChainProxy(oauth, catalog, tools, fallback)).build();
        http.post().uri(ArticleMcpOAuthProperties.PATH).exchange().expectStatus().isNotFound();
        http.post().uri(ArticleMcpOAuthProperties.PATH + "/child").exchange().expectStatus().isNotFound();
        http.get().uri(ArticleMcpOAuthProperties.METADATA_PATH).exchange().expectStatus().isNotFound();
        http.post().uri(ArticleMcpOAuthProperties.CATALOG_PATH).exchange().expectStatus().isNotFound();
        http.post().uri(ArticleMcpOAuthProperties.CATALOG_PATH + "/child").exchange().expectStatus().isNotFound();
        http.get().uri(ArticleMcpOAuthProperties.CATALOG_METADATA_PATH).exchange().expectStatus().isNotFound();
        http.post().uri(ArticleMcpOAuthProperties.TOOL_PATH).exchange().expectStatus().isNotFound();
        http.post().uri(ArticleMcpOAuthProperties.TOOL_PATH + "/child").exchange().expectStatus().isNotFound();
        http.get().uri(ArticleMcpOAuthProperties.TOOL_METADATA_PATH).exchange().expectStatus().isNotFound();
        http.post().uri("/mcp").exchange().expectStatus().isOk();
    }

    private RequestMappingInfo mapping(String path) {
        return RequestMappingInfo.paths(path).methods(RequestMethod.POST).build();
    }

    private Map<RequestMappingInfo, HandlerMethod> endpoint(Object controller) throws Exception {
        return Map.of(mapping("/test-endpoint"), new HandlerMethod(controller, controller.getClass().getMethod("endpoint")));
    }

    private WebTestClient client(Map<RequestMappingInfo, HandlerMethod> handlers) {
        var mappings = new RequestMappingHandlerMapping() {
            @Override
            public Map<RequestMappingInfo, HandlerMethod> getHandlerMethods() {
                return handlers;
            }
        };
        var tokens = new TokenServiceImpl() {
            @Override
            public String getToken(HttpHeaders headers) {
                return headers.getFirst(HttpHeaders.AUTHORIZATION) == null ? "" : "test-token";
            }

            @Override
            public boolean verifyToken(String token) {
                return "test-token".equals(token);
            }

            @Override
            public Mono<JwtUserDto> getUserDetailsByToken(String token) {
                return Mono.just(new JwtUserDto(new UserOnlineInfo().setId(1L).setUserName("tester").setStatus(StatusEnum.DOING)));
            }

            @Override
            public Mono<Boolean> renewal(String token) {
                return Mono.just(true);
            }
        };
        var chain = new ReactiveWebSecurityConfig().securityWebFilterChain(ServerHttpSecurity.http(), tokens, mappings);
        return WebTestClient.bindToWebHandler(exchange -> exchange.getResponse().setComplete())
                .webFilter(new WebFilterChainProxy(chain)).build();
    }

    private static void assertProtected(WebTestClient client, String path) {
        client.post().uri(path).exchange().expectStatus().isUnauthorized();
        client.post().uri(path).headers(headers -> headers.setBearerAuth("test-token"))
                .exchange().expectStatus().isOk();
    }

    @Test
    void mcpTransportRequiresAuthenticationOnEveryRequest() {
        assertProtected(client(Map.of()), "/mcp");
    }

    @Test
    void classAuthorizationAllowsAuthenticatedRoutingWithoutAnonymousAccess() throws Exception {
        assertProtected(client(endpoint(new ClassSecuredController())), "/test-endpoint");
    }

    @Test
    void methodAuthorizationStillAllowsAuthenticatedRouting() throws Exception {
        assertProtected(client(endpoint(new MethodSecuredController())), "/test-endpoint");
    }

    @Test
    void endpointsWithoutAccessDeclarationsRemainDenied() throws Exception {
        client(endpoint(new UnsecuredController())).post().uri("/test-endpoint")
                .headers(headers -> headers.setBearerAuth("test-token")).exchange().expectStatus().isForbidden();
    }

    @Test
    void explicitMethodAnonymousAccessRemainsAnonymous() throws Exception {
        var client = client(endpoint(new AnonymousController()));
        client.post().uri("/test-endpoint").exchange().expectStatus().isOk();
        client.get().uri("/test-endpoint").exchange().expectStatus().isUnauthorized();
    }

    @Test
    void inheritedClassAuthorizationIsRecognized() throws Exception {
        assertProtected(client(endpoint(new InheritedController())), "/test-endpoint");
    }

    @Test
    void composedClassAuthorizationIsRecognized() throws Exception {
        assertProtected(client(endpoint(new ComposedController())), "/test-endpoint");
    }

    @Test
    void allAiAndWorkspaceEndpointsAreProtectedRatherThanDeniedOrAnonymous() {
        var handlers = new LinkedHashMap<RequestMappingInfo, HandlerMethod>();
        var beans = new DefaultListableBeanFactory();
        for (var controller : Set.of(AiConversationController.class, AiChatController.class,
                AiInvocationController.class, AiBudgetController.class, AiConfigurationController.class, AiReconciliationController.class, WorkspaceController.class, WorkspaceAccessController.class, WorkspaceAiConfigurationController.class,
                com.arte.app.web.controller.platform.ResourceAccessController.class, com.arte.app.web.controller.platform.ModelResourceController.class)) {
            var beanName = controller.getSimpleName();
            beans.registerBeanDefinition(beanName, new RootBeanDefinition(controller));
            var root = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
            assertNotNull(root);
            for (var method : controller.getDeclaredMethods()) {
                var post = AnnotatedElementUtils.findMergedAnnotation(method, PostMapping.class);
                if (post != null) {
                    handlers.put(mapping(root.value()[0] + post.value()[0]), new HandlerMethod(beanName, beans, method));
                }
            }
        }
        assertFalse(handlers.isEmpty());
        var client = client(handlers);
        for (var endpoint : handlers.keySet()) {
            for (var path : endpoint.getPatternsCondition().getPatterns()) {
                assertProtected(client, path.getPatternString());
            }
        }
    }

    @PreAuthorize("hasAuthority('chat:read')")
    public static class ClassSecuredController {
        public void endpoint() {
        }
    }

    public static class MethodSecuredController {
        @PreAuthorize("isAuthenticated()")
        public void endpoint() {
        }
    }

    public static class UnsecuredController {
        public void endpoint() {
        }
    }

    @PreAuthorize("isAuthenticated()")
    public static class AnonymousController {
        @AnonymousAccess
        public void endpoint() {
        }
    }

    public static class InheritedController extends ClassSecuredController {
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    @PreAuthorize("isAuthenticated()")
    public @interface SecuredController {
    }

    @SecuredController
    public static class ComposedController {
        public void endpoint() {
        }
    }
}
