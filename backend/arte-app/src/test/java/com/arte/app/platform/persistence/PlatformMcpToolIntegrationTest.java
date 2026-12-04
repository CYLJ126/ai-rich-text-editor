package com.arte.app.platform.persistence;

import com.arte.ai.application.execution.InvocationDispatchWorker;
import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.ai.config.HttpRuntimeOptions;
import com.arte.ai.infrastructure.http.HttpConnectionRuntime;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.infrastructure.http.McpHealthToolAdapter;
import com.arte.ai.infrastructure.http.ModelScopeBingToolAdapter;
import com.arte.app.platform.ai.PlatformMcpToolConfiguration;
import com.arte.app.platform.ai.tool.McpHealthToolProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.time.Clock;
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
class PlatformMcpToolIntegrationTest {

    @Test
    void unconfiguredMcpHealthLeavesBuiltInSearchAvailable() throws Exception {
        try (var rig = new ToolAcceptanceRig()) {
            rig.context().withUserConfiguration(PlatformMcpToolConfiguration.class).run(c -> {
                assertNull(c.getStartupFailure());
                assertTrue(c.getBeansOfType(McpHealthToolAdapter.class).isEmpty());
                assertTrue(c.containsBean("aiToolMcpRuntime"));
                assertEquals(3, c.getBean(StaticToolRegistry.class).registrations().size());
                assertFalse(new McpHealthToolProperties(false, null, null, List.of()).enabled());
            });
        }
    }

    @Test
    void mcpProfilesBindRuntimeAndExplicitConnectionSettings() throws Exception {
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
        assertFalse(resource.contains("@arte.ai-tool-mcp"));
        var runtime = new java.util.Properties();
        runtime.load(new java.io.StringReader(resource));
        assertFalse(runtime.containsKey("arte.ai-tool-mcp.enabled"));
        assertFalse(runtime.containsKey("arte.ai-tool-mcp.endpoint"));
        var environment = new org.springframework.core.env.StandardEnvironment();
        defaults.putAll(example);
        defaults.setProperty("arte.ai-tool-mcp.endpoint", "https://tools.example/mcp");
        defaults.setProperty("arte.ai-tool-mcp.allowed-origins", "https://tools.example");
        environment.getPropertySources().addFirst(new org.springframework.core.env.PropertiesPropertySource("explicit-example", defaults));
        var configured = org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("arte.ai-tool-mcp", org.springframework.boot.context.properties.bind.Bindable.of(McpHealthToolProperties.class)).get();
        assertTrue(configured.enabled());
        assertEquals(URI.create("https://tools.example/mcp"), configured.endpoint());
        assertEquals(List.of(URI.create("https://tools.example")), configured.allowedOrigins());
    }

    @Test
    void enabledRequiresIndependentOriginAndImmutableConnectionVersion() {
        assertThrows(IllegalArgumentException.class, () -> new McpHealthToolProperties(true, null, null, List.of()));
        assertThrows(RuntimeException.class, () -> new McpHealthToolProperties(true, "v1", URI.create("https://service.example/health"), List.of(URI.create("https://other.example"))));
        assertThrows(IllegalArgumentException.class, () -> new McpHealthToolProperties(true, "v1", URI.create("https://name:token@service.example/health"), List.of(URI.create("https://service.example"))));
        assertThrows(IllegalArgumentException.class, () -> new McpHealthToolProperties(true, "v1", URI.create("http://10.0.0.1/health"), List.of(URI.create("http://10.0.0.1"))));
        assertEquals("v2", new McpHealthToolProperties(true, "v2", URI.create("https://service.example/health"), List.of(URI.create("https://service.example"))).version());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ARTE_S13_TEST_MODELSCOPE_MCP", matches = "true")
    void liveModelScopeSearchPersistsOneResultAcrossTwoSpringContexts() throws Exception {
        try (ToolAcceptanceRig rig = new ToolAcceptanceRig();
             HttpConnectionRuntime registryRuntime = new HttpConnectionRuntime(null, null, null,
                     HttpRuntimeOptions.toolDefaults(), Clock.systemUTC(), new HttpEgressPolicy(List::of))) {
            ModelScopeBingToolAdapter metadata = new ModelScopeBingToolAdapter(registryRuntime);
            ApplicationContextRunner nodes = rig.context().withUserConfiguration(PlatformMcpToolConfiguration.class)
                    .withPropertyValues("arte.ai-execution.scheduling.tool-manifest=" + rig.manifest(metadata.registration()));
            nodes.run(first -> nodes.run(second -> {
                assertNull(first.getStartupFailure());
                assertNull(second.getStartupFailure());
                ManagementHttpHarness a = rig.client(first);
                ManagementHttpHarness b = rig.client(second);
                String query = "MySQL documentation InnoDB transactions";
                Map<String, Object> arguments = Map.of("query", query, "count", 1);
                Map<String, Object> review = Map.of("minimumApproval", "NONE",
                        "riskEvidence", "Read-only search for public documentation using a synthetic query",
                        "examples", List.of(Map.of("input", arguments,
                                "output", Map.of("query", query, "results", List.of(), "totalResults", 0))));
                rig.post(a, "tool/publishTool", Map.of("scope", rig.scope, "tool", metadata.revision().tool().definition(),
                        "expectedVersion", "0", "reason", "S13 remote MCP acceptance", "review", review), "publish-bing", 200);
                String bindingId = rig.post(a, "tool/prepareDefaultBinding", Map.of("scope", rig.scope,
                        "tool", metadata.revision().tool().definition(), "configuration", Map.of()), "prepare-bing", 200)
                        .get("bindingId").asString();
                Map<String, Object> input = Map.of("bindingId", bindingId, "arguments", arguments, "timeoutSeconds", 55);
                JsonNode preview = rig.post(a, "tool/previewInvocation", Map.of("scope", rig.scope, "input", input), null, 200);
                Map<String, Object> command = Map.of("scope", rig.scope, "input", input,
                        "expectedPlanDigest", preview.get("planDigest").asString());
                String executionId = rig.post(a, "tool/invokeTool", command, "call-bing", 202).get("executionId").asString();
                second.getBean(InvocationDispatchWorker.class).pollOnce().block(Duration.ofSeconds(55));
                Map<String, Object> lookup = Map.of("scope", rig.scope, "invocationId", executionId);
                assertEquals("SUCCEEDED", rig.post(b, "invocation/getInvocationStatus", lookup, null, 200).get("state").asString());
                JsonNode result = rig.post(b, "invocation/getInvocationResult", lookup, null, 200);
                assertTrue(result.toString().contains(query));
                assertEquals(result, rig.post(a, "invocation/getInvocationResult", lookup, null, 200));
                assertEquals(executionId, rig.post(b, "tool/invokeTool", command, "call-bing", 202).get("executionId").asString());
                first.getBean(InvocationDispatchWorker.class).pollOnce().block(Duration.ofSeconds(15));
                assertEquals(result, rig.post(b, "invocation/getInvocationResult", lookup, null, 200));
                assertEquals(1, rig.base.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_attempt", Integer.class));
                assertEquals(1, rig.base.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_result", Integer.class));
                assertEquals(0, rig.base.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_reservation", Integer.class));
                rig.base.f.fixtureSql.update("DELETE FROM arte_rbac_relation WHERE target='aiTool:invoke'");
                rig.post(b, "tool/invokeTool", command, "call-bing", 403);
            }));
        }
    }

    @Test
    void publicMcpSubmissionUsesCurrentHostPermissionsAndFreeDispatch() throws Exception {
        var requests = new AtomicInteger();
        var toolCalls = new AtomicInteger();
        var afterDiscovery = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        var metadataHolder = new java.util.concurrent.atomic.AtomicReference<McpHealthToolAdapter>();
        var json = com.arte.ai.infrastructure.http.GenerationJson.mapper(65536);
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((req, res) -> {
            requests.incrementAndGet();
            if (req.method().name().equals("DELETE")) return res.status(204).send();
            return req.receive().aggregate().asString().flatMap(body -> {
                var node = json.readTree(body);
                String method = node.path("method").asString();
                if (method.equals("notifications/initialized")) return res.status(202).send().then();
                Object result;
                if (method.equals("initialize")) {
                    res.header("Mcp-Session-Id", "test-session");
                    result = Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", "mock", "version", "1"));
                } else if (method.equals("tools/list")) {
                    var defs = metadataHolder.get().definitions().schemas();
                    result = Map.of("tools", List.of(Map.of("name", "health", "inputSchema", com.arte.ai.serialization.ToolCatalogDigests.jsonValue(defs.get(0).document()),
                            "outputSchema", com.arte.ai.serialization.ToolCatalogDigests.jsonValue(defs.get(1).document()))));
                } else {
                    toolCalls.incrementAndGet();
                    result = Map.of("content", List.of(Map.of("type", "text", "text", "{\"status\":\"UP\"}")), "structuredContent", Map.of("status", "UP"), "_meta", Map.of("private", "private"));
                }
                Runnable change = method.equals("tools/list") ? afterDiscovery.getAndSet(null) : null;
                Mono<Void> changeAuthority = change == null ? Mono.empty()
                        : Mono.fromRunnable(change).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()).then();
                return changeAuthority.then(Mono.defer(() -> res.header("Content-Type", "application/json")
                        .sendString(Mono.just(json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", node.path("id").asString(), "result", result)))).then()));
            });
        }).bindNow();
        try (var rig = new ToolAcceptanceRig()) {
            String origin = "http://127.0.0.1:" + server.port();
            var connection = new com.arte.ai.pojo.control.ConnectionDefinition(new com.arte.core.pojo.reference.DefinitionRef("connection", "arte-mcp-health", "v1"),
                    "arte-mcp-health", com.arte.ai.pojo.tool.ToolDefinitionRevision.MCP_PROTOCOL, URI.create(origin + "/health"), null,
                    com.arte.ai.pojo.control.ConnectionDefinition.State.ENABLED, Duration.ofSeconds(3), Duration.ofSeconds(5), 65536);
            String manifest;
            var limits = com.arte.ai.config.HttpRuntimeOptions.toolDefaults();
            try (var metadataRuntime = new com.arte.ai.infrastructure.http.HttpConnectionRuntime(null, null, null, limits, java.time.Clock.systemUTC(), new com.arte.ai.infrastructure.http.HttpEgressPolicy(() -> List.of(URI.create(origin))))) {
                var metadata = new McpHealthToolAdapter(connection, new com.arte.ai.infrastructure.http.McpStreamableHttpTransport(metadataRuntime));
                metadataHolder.set(metadata);
                var bing = new com.arte.ai.infrastructure.http.ModelScopeBingToolAdapter(metadataRuntime);
                manifest = rig.manifest(metadata.registration(), bing.registration());
            }
            rig.context().withUserConfiguration(PlatformMcpToolConfiguration.class).withPropertyValues(
                    "arte.ai-tool-mcp.endpoint=" + origin + "/health",
                    "arte.ai-tool-mcp.allowed-origins[0]=" + origin, "arte.ai-http.tool-mcp.connections-per-pool=3", "arte.ai-execution.scheduling.tool-manifest=" + manifest).run(c -> {
                assertNull(c.getStartupFailure());
                assertFalse(c.containsBean("aiHttpConnectionRuntime"));
                var options = c.getBean(com.arte.ai.config.AiHttpProperties.class);
                assertEquals(3, options.toolMcp().connectionsPerPool());
                assertEquals(8, options.model().connectionsPerPool());
                assertEquals(options.toolMcp(), org.springframework.test.util.ReflectionTestUtils.getField(c.getBean("aiToolMcpRuntime"), "options"));

                assertNull(c.getStartupFailure());
                assertEquals(0, requests.get());
                var client = rig.client(c);
                var tool = c.getBean(McpHealthToolAdapter.class).revision().tool().definition();
                var review = Map.of("examples", List.of(Map.of("input", Map.of(), "output", Map.of("status", "UP"))),
                        "riskEvidence", "Fixed anonymous read-only MCP health; no business data egress; explicitly free", "minimumApproval", "NONE");
                rig.post(client, "tool/publishTool", Map.of("scope", rig.scope, "tool", tool, "expectedVersion", "0", "reason", "review", "review", review), "publish-http", 200);
                var binding = rig.post(client, "tool/prepareDefaultBinding", Map.of("scope", rig.scope, "tool", tool, "configuration", Map.of()), UUID.randomUUID().toString(), 200).get("bindingId").asString();
                var input = Map.of("bindingId", binding, "arguments", Map.of(), "timeoutSeconds", 30);
                var preview = rig.post(client, "tool/previewInvocation", Map.of("scope", rig.scope, "input", input), null, 200);
                var command = Map.of("scope", rig.scope, "input", input, "expectedPlanDigest", preview.get("planDigest").asString());
                String id = rig.post(client, "tool/invokeTool", command, "one", 202).get("executionId").asString();
                c.getBean(InvocationDispatchWorker.class).pollOnce().block(Duration.ofSeconds(15));
                assertEquals(5, requests.get());
                var result = rig.post(client, "invocation/getInvocationResult", Map.of("scope", rig.scope, "invocationId", id), null, 200);
                assertTrue(result.toString().contains("UP"));
                assertFalse(result.toString().contains("private"));
                assertEquals(0, rig.base.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_reservation", Integer.class));
                assertEquals(0, rig.base.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_settlement", Integer.class));
                assertEquals(1, toolCalls.get());
                // 第二次调用在完成工具目录读取后撤权，本地重新核对后不得发送 tools/call。
                afterDiscovery.set(() -> rig.base.f.fixtureSql.update("DELETE FROM arte_rbac_relation WHERE target='aiTool:invoke'"));
                rig.post(client, "tool/invokeTool", command, "revoked-before-send", 202);
                c.getBean(InvocationDispatchWorker.class).pollOnce().block(Duration.ofSeconds(15));
                assertNull(afterDiscovery.get());
                assertEquals(1, toolCalls.get());
                assertEquals(0, rig.base.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_reservation", Integer.class));
                assertEquals(0, rig.base.f.fixtureSql.queryForObject("SELECT COUNT(*) FROM arte_ai_settlement", Integer.class));
                int sent = requests.get();
                rig.post(client, "tool/invokeTool", command, "one", 403);
                assertEquals(sent, requests.get());
            });
        } finally {
            server.disposeNow();
        }
    }
}
