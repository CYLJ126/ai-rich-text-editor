package com.arte.app.platform.persistence;

import com.arte.ai.application.execution.InvocationDispatchWorker;
import com.arte.ai.pojo.tool.ToolDefinition;
import com.arte.ai.pojo.tool.ToolDefinitionRevision;
import com.arte.ai.pojo.tool.ToolExecutionPolicy;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.serialization.ToolCatalogDigests;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.ai.spi.persistence.ToolCatalogStore;
import com.arte.app.platform.ai.tool.LocalTextTools;
import com.arte.core.pojo.reference.DefinitionRef;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.Result;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.r2dbc.connection.init.ScriptStatementFailedException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 开发重置脚本仅在随机隔离 MySQL 库验证，覆盖重新发现／发布／执行和拒绝未排空状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/19 23:00 ✾
 */
@EnabledIfSystemProperty(named = "platform.test.mysql", matches = ".+")
class ToolDevResetMySqlTest {
    private static final String OLD_MANIFEST = "331756c89f707d42a1142275e1be4d4711b6ef76ef6ac7df4b996ce463cd6569";

    @Test
    void resetsOnlyTerminalTextToolDataAndAllowsFreshDiscoveryAndInvocation() throws Exception {
        try (var rig = new ToolAcceptanceRig()) {
            rig.context().run(c -> {
                assertNull(c.getStartupFailure());
                var client = rig.client(c);
                rig.publish(client);
                String id = rig.post(client, "tool/invokeTool", rig.command(client, rig.prepare(client), "reset test"), "before-reset", 202).get("executionId").asString();
                c.getBean(InvocationDispatchWorker.class).pollOnce().block(Duration.ofSeconds(15));
                assertEquals("SUCCEEDED", rig.post(client, "invocation/getInvocationStatus", Map.of("scope", rig.scope, "invocationId", id), null, 200).get("state").asString());
                var keep = revision(rig.tools, new DefinitionRef("tool", "text.keepThisTool", "v1"), Duration.ofSeconds(30));
                var catalog = c.getBean(ToolCatalogStore.class);
                assertTrue(catalog.put(new ToolCatalogStore.Batch(List.of(), List.of(), List.of(keep))).block(Duration.ofSeconds(15)).successful());
                long users = rig.database.scalar("SELECT COUNT(*) FROM arte_rbac_user", Long.class);
                seedOldDefinitionAndPool(rig, c);
                runReset(rig);
                assertNull(catalog.findTool(LocalTextTools.TOOL).block(Duration.ofSeconds(15)));
                assertEquals(keep, catalog.findTool(keep.tool().definition()).block(Duration.ofSeconds(15)));
                for (String table : List.of("arte_ai_tool_binding", "arte_ai_tool_binding_revision", "arte_ai_tool_binding_resolution",
                        "arte_ai_tool_binding_command", "arte_ai_tool_release", "arte_ai_tool_release_command", "arte_ai_tool_execution_snapshot",
                        "arte_ai_invocation", "arte_ai_event", "arte_ai_outbox", "arte_ai_dispatch_pool"))
                    assertEquals(0L, rig.database.scalar("SELECT COUNT(*) FROM " + table, Long.class), table);
                assertEquals(users, rig.database.scalar("SELECT COUNT(*) FROM arte_rbac_user", Long.class));
                rig.publish(client);
                String next = rig.post(client, "tool/invokeTool", rig.command(client, rig.prepare(client), "A😀中\n"), "after-reset", 202).get("executionId").asString();
                c.getBean(InvocationDispatchWorker.class).pollOnce().block(Duration.ofSeconds(15));
                assertEquals("{\"codePoints\":4}", rig.post(client, "invocation/getInvocationResult", Map.of("scope", rig.scope, "invocationId", next), null, 200).get("outputJson").asString());
            });
        }
    }

    @Test
    void refusesCurrentContractAndUndeliveredWorkWithoutDeletingRows() throws Exception {
        try (var rig = new ToolAcceptanceRig()) {
            rig.context().run(c -> {
                assertNull(c.getStartupFailure());
                var client = rig.client(c);
                rig.publish(client);
                String binding = rig.prepare(client);
                assertEquals(3819, assertInstanceOf(io.r2dbc.spi.R2dbcException.class,
                        assertThrows(ScriptStatementFailedException.class, () -> runReset(rig)).getCause()).getErrorCode());
                assertEquals(1L, rig.database.scalar("SELECT COUNT(*) FROM arte_ai_tool_binding", Long.class));
                rig.post(client, "tool/invokeTool", rig.command(client, binding, "must remain accepted"), "active", 202);
                seedOldDefinitionAndPool(rig, c);
                var definitions = rig.database.sql("SELECT id_key, payload_digest FROM arte_ai_tool_definition ORDER BY id_key")
                        .fetch().all().collectList();
                var originalDefinitions = definitions.block(ToolAcceptanceRig.DB_WAIT);
                assertEquals(3819, assertInstanceOf(io.r2dbc.spi.R2dbcException.class,
                        assertThrows(ScriptStatementFailedException.class, () -> runReset(rig)).getCause()).getErrorCode());
                assertEquals(1L, rig.database.scalar("SELECT COUNT(*) FROM arte_ai_tool_execution_snapshot", Long.class));
                assertEquals(1L, rig.database.scalar("SELECT COUNT(*) FROM arte_ai_invocation", Long.class));
                assertEquals(originalDefinitions, definitions.block(ToolAcceptanceRig.DB_WAIT));
            });
        }
    }

    private static ToolDefinitionRevision revision(LocalTextTools tools, DefinitionRef ref, Duration timeout) {
        var t = tools.revision().tool();
        var p = t.defaultPolicy();
        var unsigned = new ToolDefinition(ref, t.providerId(), t.title(), t.description(), t.tags(), t.capability(), t.inputSchema(),
                t.outputSchema(), t.configurationSchema(), t.defaultConfiguration(), t.capabilities(), t.risk(),
                new ToolExecutionPolicy(timeout, p.maxAttempts(), p.retryBackoff(), p.maxInputBytes(), p.maxOutputBytes(), p.approvalMode()), "0".repeat(64));
        var signed = new ToolDefinition(ref, t.providerId(), t.title(), t.description(), t.tags(), t.capability(), t.inputSchema(),
                t.outputSchema(), t.configurationSchema(), t.defaultConfiguration(), t.capabilities(), t.risk(), unsigned.defaultPolicy(), ToolCatalogDigests.tool(unsigned));
        return new ToolDefinitionRevision(signed, tools.revision().provider(), tools.revision().target());
    }

    private static void seedOldDefinitionAndPool(ToolAcceptanceRig rig, ApplicationContext c) {
        var old = revision(rig.tools, LocalTextTools.TOOL, Duration.ofSeconds(5));
        String encoded = CanonicalJson.normalize(c.getBean(ExecutionRecordCodec.class).encode(old));
        rig.database.execute("UPDATE arte_ai_tool_definition SET workspace_snapshot=?,payload_digest=? WHERE id_key=?", encoded,
                CanonicalJson.sha256(encoded), CanonicalJson.key("tool", "text.countCodePoints", "v1"));
        rig.database.execute("UPDATE arte_ai_dispatch_pool SET manifest_digest=?", OLD_MANIFEST);
    }

    private static void runReset(ToolAcceptanceRig rig) {
        var script = new ResourceDatabasePopulator(
                new FileSystemResource("../arte-ai/scripts/arte-ai-tool-text-v1-dev-reset-mysql.sql"));
        var connections = rig.database.client().getConnectionFactory();
        // 临时表与脚本内的事务使用同一条连接。遇错回滚后关闭连接。
        Mono.usingWhen(Mono.from(connections.create()), script::populate, Connection::close,
                (connection, failure) -> Flux.from(connection.createStatement("ROLLBACK").execute())
                        .concatMap(Result::getRowsUpdated).then()
                        .onErrorResume(rollbackFailure -> {
                            failure.addSuppressed(rollbackFailure);
                            return Mono.empty();
                        })
                        .then(Mono.defer(() -> Mono.from(connection.close()))),
                Connection::close).block(ToolAcceptanceRig.DB_WAIT);
    }
}
