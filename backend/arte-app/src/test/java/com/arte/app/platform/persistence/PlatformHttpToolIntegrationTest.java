package com.arte.app.platform.persistence;

import com.arte.ai.application.execution.InvocationDispatchWorker;
import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.ai.infrastructure.http.HttpHealthToolAdapter;
import com.arte.app.platform.ai.PlatformHttpToolConfiguration;
import com.arte.app.platform.ai.tool.HttpHealthToolProperties;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 正式宿主 RBAC／空间／AI 资格与公开 WebFlux 工具链路；只使用临时测试库和回环服务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/21 12:50 ✾
 */
class PlatformHttpToolIntegrationTest {

    @Test
    void defaultDisabledDoesNotCreateHttpExecutorOrChangeLocalManifest() throws Exception {
        try (var rig = new ToolAcceptanceRig()) {
            rig.context().withUserConfiguration(PlatformHttpToolConfiguration.class).run(c -> {
                assertNull(c.getStartupFailure());
                assertTrue(c.getBeansOfType(HttpHealthToolAdapter.class).isEmpty());
                assertFalse(c.containsBean("aiToolHttpRuntime"));
                assertEquals(2, c.getBean(StaticToolRegistry.class).registrations().size());
                assertFalse(new HttpHealthToolProperties(false, null, null, List.of()).enabled());
            });
        }
    }

    @Test
    void httpProfilesBindRuntimeAndExplicitConnectionSettings() throws Exception {
        var defaults = new java.util.Properties();
        var example = new java.util.Properties();
        try (var reader = java.nio.file.Files.newBufferedReader(java.nio.file.Path.of("../profile/common.properties"))) {
            defaults.load(reader);
        }
        try (var reader = java.nio.file.Files.newBufferedReader(java.nio.file.Path.of("../profile/app.properties.example"))) {
            example.load(reader);
        }
        String resource = new org.springframework.core.io.ClassPathResource("ai/config/application.properties")
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(resource.contains("@arte.ai-tool-http"));
        var runtime = new java.util.Properties();
        runtime.load(new java.io.StringReader(resource));
        assertFalse(runtime.containsKey("arte.ai-tool-http.enabled"));
        assertFalse(runtime.containsKey("arte.ai-tool-http.endpoint"));
        var environment = new org.springframework.core.env.StandardEnvironment();
        defaults.putAll(example);
        defaults.setProperty("arte.ai-tool-http.endpoint", "https://tools.example/health");
        defaults.setProperty("arte.ai-tool-http.allowed-origins", "https://tools.example");
        environment.getPropertySources().addFirst(new org.springframework.core.env.PropertiesPropertySource("explicit-example", defaults));
        var configured = org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("arte.ai-tool-http", org.springframework.boot.context.properties.bind.Bindable.of(HttpHealthToolProperties.class)).get();
        assertTrue(configured.enabled());
        assertEquals(URI.create("https://tools.example/health"), configured.endpoint());
        assertEquals(List.of(URI.create("https://tools.example")), configured.allowedOrigins());
    }

    @Test
    void enabledRequiresIndependentOriginAndImmutableConnectionVersion() {
        assertThrows(IllegalArgumentException.class, () -> new HttpHealthToolProperties(true, null, null, List.of()));
        assertThrows(RuntimeException.class, () -> new HttpHealthToolProperties(true, "v1", URI.create("https://service.example/health"), List.of(URI.create("https://other.example"))));
        assertThrows(IllegalArgumentException.class, () -> new HttpHealthToolProperties(true, "v1", URI.create("https://name:token@service.example/health"), List.of(URI.create("https://service.example"))));
        assertThrows(IllegalArgumentException.class, () -> new HttpHealthToolProperties(true, "v1", URI.create("http://10.0.0.1/health"), List.of(URI.create("http://10.0.0.1"))));
        assertEquals("v2", new HttpHealthToolProperties(true, "v2", URI.create("https://service.example/health"), List.of(URI.create("https://service.example"))).version());
    }

    @Test
    void publicHttpSubmissionUsesCurrentHostPermissionsAndFreeDispatch() throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((req, res) -> {
            requests.incrementAndGet();
            return res.header("Content-Type", "application/json").sendString(Mono.just("{\"status\":\"UP\",\"details\":\"private\"}"));
        }).bindNow();
        try (var rig = new ToolAcceptanceRig()) {
            String origin = "http://127.0.0.1:" + server.port();
            var connection = new com.arte.ai.pojo.control.ConnectionDefinition(new com.arte.core.pojo.reference.DefinitionRef("connection", "arte-http-health", "v1"),
                    "arte-http-health", com.arte.ai.infrastructure.http.HttpJsonGetTransport.PROTOCOL, URI.create(origin + "/health"), null,
                    com.arte.ai.pojo.control.ConnectionDefinition.State.ENABLED, Duration.ofSeconds(3), Duration.ofSeconds(5), 65536);
            String manifest;
            var limits = com.arte.ai.config.HttpRuntimeOptions.toolDefaults();
            try (var metadataRuntime = new com.arte.ai.infrastructure.http.HttpConnectionRuntime(null, null, null, limits, java.time.Clock.systemUTC(), new com.arte.ai.infrastructure.http.HttpEgressPolicy(() -> List.of(URI.create(origin))))) {
                var metadata = new HttpHealthToolAdapter(connection, new com.arte.ai.infrastructure.http.HttpJsonGetTransport(metadataRuntime));
                manifest = rig.manifest(metadata.registration());
            }
            rig.context().withUserConfiguration(PlatformHttpToolConfiguration.class).withPropertyValues(
                    "arte.ai-tool-http.endpoint=" + origin + "/health",
                    "arte.ai-tool-http.allowed-origins[0]=" + origin, "arte.ai-http.tool-http.connections-per-pool=3", "arte.ai-execution.scheduling.tool-manifest=" + manifest).run(c -> {
                assertNull(c.getStartupFailure());
                assertFalse(c.containsBean("aiHttpConnectionRuntime"));
                var options = c.getBean(com.arte.ai.config.AiHttpProperties.class);
                assertEquals(3, options.toolHttp().connectionsPerPool());
                assertEquals(8, options.model().connectionsPerPool());
                assertEquals(options.toolHttp(), org.springframework.test.util.ReflectionTestUtils.getField(c.getBean("aiToolHttpRuntime"), "options"));

                assertNull(c.getStartupFailure());
                assertEquals(0, requests.get());
                var client = rig.client(c);
                var tool = c.getBean(HttpHealthToolAdapter.class).revision().tool().definition();
                var review = Map.of("examples", List.of(Map.of("input", Map.of(), "output", Map.of("status", "UP"))),
                        "riskEvidence", "Fixed anonymous read-only GET; no business data egress; explicitly free", "minimumApproval", "NONE");
                rig.post(client, "tool/publishTool", Map.of("scope", rig.scope, "tool", tool, "expectedVersion", "0", "reason", "review", "review", review), "publish-http", 200);
                var binding = rig.post(client, "tool/prepareDefaultBinding", Map.of("scope", rig.scope, "tool", tool, "configuration", Map.of()), UUID.randomUUID().toString(), 200).get("bindingId").asString();
                var input = Map.of("bindingId", binding, "arguments", Map.of(), "timeoutSeconds", 30);
                var preview = rig.post(client, "tool/previewInvocation", Map.of("scope", rig.scope, "input", input), null, 200);
                var command = Map.of("scope", rig.scope, "input", input, "expectedPlanDigest", preview.get("planDigest").asString());
                String id = rig.post(client, "tool/invokeTool", command, "one", 202).get("executionId").asString();
                c.getBean(InvocationDispatchWorker.class).pollOnce().block(Duration.ofSeconds(15));
                assertEquals(1, requests.get());
                var result = rig.post(client, "invocation/getInvocationResult", Map.of("scope", rig.scope, "invocationId", id), null, 200);
                assertTrue(result.toString().contains("UP"));
                assertFalse(result.toString().contains("private"));
                assertEquals(0, rig.base.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_reservation", Integer.class));
                assertEquals(0, rig.base.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_settlement", Integer.class));
                // 当前撤权阻止新受理及原键重放；不因免费或旧调用成功继续外联。
                rig.base.f.fixtureSql.update("DELETE FROM arte_rbac_relation WHERE target='aiTool:invoke'");
                rig.post(client, "tool/invokeTool", command, "one", 403);
                assertEquals(1, requests.get());
            });
        } finally {
            server.disposeNow();
        }
    }
}
