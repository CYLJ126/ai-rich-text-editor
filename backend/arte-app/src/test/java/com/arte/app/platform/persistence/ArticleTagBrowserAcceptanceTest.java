package com.arte.app.platform.persistence;

import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.app.platform.identity.*;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.web.advice.PlatformExceptionHandler;
import com.arte.app.web.controller.platform.ResourceTagController;
import com.arte.article.application.ArticleProjectionService;
import com.arte.article.application.ArticleWritingService;
import com.arte.article.configuration.ArticleSearchIndexConfiguration;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.transport.*;
import com.arte.core.api.tag.ResourceTagService;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.serialize.SerializerFactory;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.hc.core5.http.HttpHost;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;

import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.WORKSPACE;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/**
 * Loopback only. The browser selects a fixture identity while MVC, ACL, MySQL and Elasticsearch are real.
 */
@EnabledIfSystemProperty(named = "article.tag.browser.ready", matches = ".+")
class ArticleTagBrowserAcceptanceTest {
    private static final Set<String> POSTS = Set.of(
            "/arte/tags/tree/list", "/arte/tags/tree/get", "/arte/tags/tree/search", "/arte/tags/tree/create",
            "/arte/tags/tree/rename", "/arte/tags/tree/move", "/arte/tags/tree/archive", "/arte/tags/tree/restore",
            "/arte/tags/tree/listArchived", "/arte/tags/bindings/get", "/arte/tags/bindings/set", "/arte/tags/bindings/listResources",
            "/arte/article/articles/organized", "/arte/article/articles/list", "/arte/article/articles/get", "/arte/article/search/query",
            "/arte/article/articles/save", "/arte/article/articles/locate", "/arte/article/reading/update");
    private final ResourceAclIntegrationTest fixture = new ResourceAclIntegrationTest();
    private final ThreadLocal<TrustedActor> actor = new ThreadLocal<>();
    private final JsonMapper json = SerializerFactory.buildJsonMapperWithoutTypeProperty();

    @Test
    void browserBridge() throws Exception {
        assertNotNull(fixture.mysql, "Use an isolated MySQL container");
        String port = System.getProperty("article.search.test.es.port");
        assertNotNull(port, "Use an isolated Elasticsearch container");
        fixture.setup();
        try (var client = Rest5Client.builder(new HttpHost("http", "127.0.0.1", Integer.parseInt(port))).build();
             var elastic = new AnnotationConfigApplicationContext()) {
            elastic.getEnvironment().getPropertySources().addFirst(new MapPropertySource("tag-browser", Map.of(
                    "arte.article.search.enabled", "true", "arte.article.search.elasticsearch.enabled", "true",
                    "arte.article.search.elasticsearch.namespace", "tag-accept-" + UUID.randomUUID().toString().substring(0, 8))));
            elastic.registerBean(Rest5Client.class, () -> client, definition ->
                    ((org.springframework.beans.factory.support.AbstractBeanDefinition) definition).setDestroyMethodName(""));
            elastic.register(ArticleSearchIndexConfiguration.class);
            elastic.refresh();
            try (var articles = fixture.publicTagContext(elastic.getBean(ArticleSearchIndex.class), actor::get)) {
                var writing = articles.getBean(ArticleWritingService.class);
                String id = writing.create(fixture.alice, new ArticleContracts.Create(fixture.meta("browser-create"), fixture.scope,
                        null, "验收文章", ResourceAclIntegrationTest.articleDocument("公共标签检索正文"))).value().articleId();
                fixture.resource = new ResourceRef(fixture.scope.tenantId(), ARTICLE, id);
                var readerGrant = fixture.give("browser-reader", "bob", Set.of(ARTICLE_READ)).value().grants().getFirst();
                fixture.jdbc.update("""
                        UPDATE arte_platform_principal_identity p SET external_created_at=
                        (SELECT u.create_time FROM arte_rbac_user u WHERE CAST(u.id AS CHAR)=p.external_user_id)
                        """);
                var accounts = new RbacAccountReader(fixture.source, new RbacAccountMapperConfiguration().identityUserMapper(fixture.source));
                var identity = new RbacIdentityProvider(accounts, new JdbcPrincipalIdentityStore(fixture.source, accounts),
                        new TransactionTemplate(new DataSourceTransactionManager(fixture.source)),
                        new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
                var scheduler = Schedulers.newBoundedElastic(4, 32, "tag-browser");
                try {
                    var executor = new PlatformAuthenticatedExecutor(identity, new PlatformPersistenceExecutor(scheduler, fixture.tx));
                    var tagService = articles.getBean(ResourceTagService.class);
                    var tags = new ResourceTagController(ResourceTagIntegrationTest.queryFixture(executor, tagService),
                            ResourceTagIntegrationTest.commandFixture(executor, tagService), ResourceTagIntegrationTest.bindingFixture(executor, tagService));
                    var mvc = standaloneSetup(tags, articles.getBean(ArticleWritingController.class),
                            articles.getBean(ArticleOrganizationController.class), articles.getBean(ArticleSearchController.class),
                            articles.getBean(ArticleCapabilitiesController.class))
                            .setControllerAdvice(new PlatformExceptionHandler(), new ArticleWritingErrors())
                            .setMessageConverters(new JacksonJsonHttpMessageConverter(json)).build();
                    serve(mvc, id, () -> fixture.revoke(readerGrant, "browser-revoke"), articles.getBean(ArticleProjectionService.class));
                } finally {
                    scheduler.dispose();
                }
            }
        } finally {
            fixture.cleanup();
        }
    }

    private void serve(MockMvc mvc, String articleId, Runnable revoke, ArticleProjectionService index) throws Exception {
        Path ready = Path.of(System.getProperty("article.tag.browser.ready"));
        Path stop = ready.resolveSibling(ready.getFileName() + ".stop");
        Files.deleteIfExists(stop);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(threads);
            server.createContext("/arte/", exchange -> handle(exchange, mvc, articleId, revoke, index));
            server.start();
            Files.writeString(ready, "http://127.0.0.1:" + server.getAddress().getPort());
            try {
                long deadline = System.nanoTime() + Duration.ofMinutes(12).toNanos();
                while (!Files.exists(stop) && System.nanoTime() < deadline) Thread.sleep(100);
            } finally {
                server.stop(0);
                Files.deleteIfExists(ready);
                Files.deleteIfExists(stop);
            }
        }
    }

    private void handle(HttpExchange exchange, MockMvc mvc, String articleId, Runnable revoke, ArticleProjectionService index) {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            var user = switch (exchange.getRequestHeaders().getFirst("X-Fixture-User")) {
                case "alice" -> fixture.alice;
                case "bob" -> fixture.bob;
                case "carol" -> fixture.carol;
                case null, default -> null;
            };
            if (user == null) {
                respond(exchange, 401, new byte[0]);
                return;
            }
            actor.set(user);
            if ("/arte/tag-fixture".equals(path)) {
                respond(exchange, 200, json.writeValueAsBytes(Map.of("scope", fixture.scope, "articleId", articleId)));
                return;
            }
            if ("/arte/tag-fixture/project".equals(path) || "/arte/tag-fixture/revoke".equals(path)) {
                if (!"alice".equals(user.principal().subjectId()) || !"POST".equals(exchange.getRequestMethod())) {
                    respond(exchange, 403, new byte[0]);
                    return;
                }
                if (path.endsWith("/project")) index.poll();
                else revoke.run();
                respond(exchange, 200, json.writeValueAsBytes(Map.of("ok", true)));
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(1_000_001);
            if (body.length > 1_000_000) {
                respond(exchange, 413, new byte[0]);
                return;
            }
            if ("/arte/workspace/access/checkWorkspaceAccess".equals(path)) {
                var input = json.readTree(body);
                Scope scope = json.treeToValue(input.path("scope"), Scope.class);
                var decision = fixture.services.authorization().check(user, new AccessRequest(scope,
                        new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId()), new Action(input.path("action").asString()), "tag-acceptance"));
                respond(exchange, 200, json.writeValueAsBytes(ResultContext.success(
                        Map.of("allowed", decision.allowed(), "reason", decision.reason().name(), "checkedAt", decision.checkedAt()))));
                return;
            }
            if ("/arte/workspace/getMembershipCapabilities".equals(path)) {
                respond(exchange, 403, json.writeValueAsBytes(ResultContext.fail("fixture only")));
                return;
            }
            MockHttpServletRequestBuilder request;
            if (POSTS.contains(path) && "POST".equals(exchange.getRequestMethod())) {
                request = post(path).contentType(MediaType.APPLICATION_JSON).content(body);
            } else if ("/arte/article/capabilities".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                request = get(path);
            } else {
                respond(exchange, 404, new byte[0]);
                return;
            }
            long account = switch (user.principal().subjectId()) {
                case "alice" -> 1;
                case "bob" -> 2;
                default -> 3;
            };
            LocalDateTime created = fixture.jdbc.queryForObject("SELECT create_time FROM arte_rbac_user WHERE id=?",
                    (row, indexRow) -> row.getObject(1, LocalDateTime.class), account);
            var userInfo = new UserOnlineInfo().setId(account).setUserName(user.principal().subjectId()).setAccountCreatedAt(created);
            request.contextPath("/arte").principal(UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(userInfo), null, List.of()));
            String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            if (key != null) request.header("Idempotency-Key", key);
            var result = mvc.perform(request).andReturn();
            if (result.getRequest().isAsyncStarted()) result = mvc.perform(asyncDispatch(result)).andReturn();
            respond(exchange, result.getResponse().getStatus(), result.getResponse().getContentAsByteArray());
        } catch (Exception failure) {
            failure.printStackTrace(System.err);
        } finally {
            actor.remove();
        }
    }

    private static void respond(HttpExchange exchange, int status, byte[] content) throws java.io.IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, content.length);
        exchange.getResponseBody().write(content);
    }
}
