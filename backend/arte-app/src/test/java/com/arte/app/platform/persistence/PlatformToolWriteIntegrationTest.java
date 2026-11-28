package com.arte.app.platform.persistence;

import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.app.platform.ai.tool.LocalToolWriteProperties;
import com.arte.app.platform.ai.tool.LocalWorkspaceTools;
import com.arte.core.api.workspace.WorkspaceService;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.workspace.WorkspaceCommands;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 正式宿主、WebFlux、当前平台权限、审批、领域事务与 Worker；隔离数据库，不连接业务库。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 09:48 ✾
 */
class PlatformToolWriteIntegrationTest extends ToolWriteAcceptanceRig {

    @Test
    void writeToolIsAbsentByDefaultAndReadOnlyManifestIsUnchanged() throws Exception {
        try (var r = new ToolAcceptanceRig()) {
            r.context().run(c -> {
                assertNull(c.getStartupFailure());
                assertTrue(c.getBean(StaticToolRegistry.class).findAdapter(LocalWorkspaceTools.ADAPTER).isEmpty());
                assertFalse(c.getBean(LocalToolWriteProperties.class).enabled());
            });
        }
    }

    @Test
    void resourceRevocationAfterApprovalStopsWriteAndReplayCannotRestoreIt() throws Exception {
        try (var r = new ToolAcceptanceRig()) {
            context(r, Fault.NONE).run(c -> {
                assertNull(c.getStartupFailure());
                var client = r.client(c);
                var p = submit(r, client, publish(r, c, client), "0", "Denied writer");
                approve(r, client, p);
                r.base.f.jdbc.update("UPDATE arte_platform_workspace_member SET role=2,version=version+1 WHERE workspace_id=?", r.scope.workspaceId());
                run(c);
                assertNotEquals("SUCCEEDED", status(r, client, p.id()).get("state").asString());
                assertEquals(0, version(r));
                assertEquals(0, receipts(r));
                r.post(client, "tool/invokeTool", p.command(), p.key(), 403);
            });
        }
    }

    @Test
    void directAdapterCannotBypassUnapprovedInvocationFence() throws Exception {
        try (var r = new ToolAcceptanceRig()) {
            context(r, Fault.NONE).run(c -> {
                assertNull(c.getStartupFailure());
                var client = r.client(c);
                var p = submit(r, client, publish(r, c, client), "0", "Forged direct call");
                var codec = c.getBean(com.arte.ai.spi.persistence.ExecutionRecordCodec.class);
                var snapshot = codec.decode(r.base.f.jdbc.queryForObject("SELECT snapshot FROM arte_ai_tool_execution_snapshot", String.class), com.arte.ai.pojo.tool.ToolExecutionSnapshot.class);
                var now = java.time.Instant.now();
                var fake = new com.arte.ai.pojo.execution.Attempt("forged-attempt", p.id(), 1, "forged-worker", 1, now.plusSeconds(10), 0,
                        com.arte.ai.pojo.execution.Attempt.State.RUNNING, com.arte.ai.pojo.execution.Attempt.Dispatch.MAY_HAVE_EXECUTED, "forged-dispatch", null,
                        com.arte.ai.pojo.execution.Usage.unknown(), null, now, now);
                var call = new com.arte.ai.pojo.execution.GatewayCall<>(snapshot.request(), snapshot.binding().resolvedBinding(), fake,
                        com.arte.ai.context.ExecutionRuntimeContext.start(snapshot.request().context()));
                assertThrows(RuntimeException.class, () -> c.getBean(StaticToolRegistry.class).findAdapter(LocalWorkspaceTools.ADAPTER).orElseThrow().invoke(call).block(WAIT));
                assertEquals(0, version(r));
                assertEquals(0, receipts(r));
                assertEquals("WAITING_APPROVAL", status(r, client, p.id()).get("state").asString());
            });
        }
    }

    @Test
    void insufficientOutputLimitRollsBackBusinessAndReceiptBeforeCommit() throws Exception {
        try (var r = new ToolAcceptanceRig()) {
            context(r, Fault.NONE).run(c -> {
                assertNull(c.getStartupFailure());
                var client = r.client(c);
                var p = submit(r, client, publish(r, c, client), "0", "Result must fit", 64);
                approve(r, client, p);
                run(c);
                assertNotEquals("SUCCEEDED", status(r, client, p.id()).get("state").asString());
                assertEquals(0, version(r));
                assertEquals(0, receipts(r));
            });
        }
    }

    @Test
    void extraTargetAndNoncanonicalVersionCannotBeSubmitted() throws Exception {
        try (var r = new ToolAcceptanceRig()) {
            context(r, Fault.NONE).run(c -> {
                assertNull(c.getStartupFailure());
                var client = r.client(c);
                String binding = publish(r, c, client);
                for (var args : List.of(Map.of("expectedVersion", "0", "name", "Name", "description", "", "workspaceId", "foreign"),
                        Map.of("expectedVersion", "9223372036854775808", "name", "Name", "description", ""), Map.of("expectedVersion", "0", "name", "  hidden trim  ", "description", "")))
                    r.post(client, "tool/previewInvocation", Map.of("scope", r.scope, "input", Map.of("bindingId", binding, "arguments", args)), null, args.containsKey("workspaceId") ? 409 : 400);
                assertEquals(0, r.base.f.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_invocation", Integer.class));
            });
        }
    }
}
