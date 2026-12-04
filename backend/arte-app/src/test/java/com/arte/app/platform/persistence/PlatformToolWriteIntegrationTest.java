package com.arte.app.platform.persistence;

import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.app.platform.ai.tool.LocalWorkspaceTools;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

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
    void startupRegistersTheWorkspaceContractWithoutPublishingOrWritingToIt() throws Exception {
        try (var r = new ToolAcceptanceRig()) {
            r.context().run(c -> {
                assertNull(c.getStartupFailure());
                assertTrue(c.getBean(StaticToolRegistry.class).findAdapter(LocalWorkspaceTools.ADAPTER).isPresent());
                assertEquals(0L, c.getBean(AiR2dbcTestDatabase.class).scalar("SELECT COUNT(*) FROM arte_ai_tool_release", Long.class));
                assertEquals(0, receipts(r));
            });
        }
    }

    @Test
    void resourceRevocationAfterApprovalStopsWriteAndReplayCannotRestoreIt() throws Exception {
        try (var r = new ToolAcceptanceRig()) {
            r.context().run(c -> {
                assertNull(c.getStartupFailure());
                var client = r.client(c);
                var p = submit(r, client, publish(r, c, client), "0", "Denied writer");
                approve(r, client, p);
                r.database.execute("UPDATE arte_platform_workspace_member SET role=2,version=version+1 WHERE workspace_id=?", r.scope.workspaceId());
                run(c);
                assertNotEquals("SUCCEEDED", status(r, client, p.id()).get("state").asString());
                assertEquals(0, version(r));
                assertEquals(0, receipts(r));
                r.post(client, "tool/invokeTool", p.command(), p.key(), 403);
            });
        }
    }

    @Test
    void expiredConfirmationAfterApprovalCannotStartTheWrite() throws Exception {
        try (var rig = new ToolAcceptanceRig()) {
            rig.context().run(c -> {
                assertNull(c.getStartupFailure());
                var client = rig.client(c);
                var pending = submit(rig, client, publish(rig, c, client), "0", "Expired confirmation");
                approve(rig, client, pending);
                var codec = c.getBean(com.arte.ai.spi.persistence.ExecutionRecordCodec.class);
                var original = codec.decode(rig.database.scalar("SELECT snapshot FROM arte_ai_tool_approval", String.class),
                        com.arte.ai.pojo.tool.ToolApproval.class);
                var snapshot = codec.decode(rig.database.scalar("SELECT snapshot FROM arte_ai_tool_execution_snapshot", String.class),
                        com.arte.ai.pojo.tool.ToolExecutionSnapshot.class);
                // 使用已通过审批的固定内容，模拟派发领取前审批窗口已经届满。
                var plan = new com.arte.ai.pojo.tool.ToolApproval.Plan(original.plan().mode(), original.plan().approverSubjectIds(),
                        original.decidedAt(), original.plan().executionMargin());
                var expired = new com.arte.ai.pojo.tool.ToolApproval(original.approvalId(), original.invocationId(), original.owner(), plan,
                        com.arte.ai.pojo.tool.ToolApproval.digest(snapshot, plan), original.state(), original.version(), original.decidedBy(),
                        original.createdAt(), original.decidedAt());
                String encoded = codec.encode(expired);
                rig.database.execute("UPDATE arte_ai_tool_approval SET expires_at=?,payload_digest=?,snapshot=? WHERE invocation_key=?",
                        plan.expiresAt().toEpochMilli(), com.arte.ai.serialization.CanonicalJson.sha256(encoded), encoded,
                        com.arte.ai.serialization.CanonicalJson.key(pending.id()));
                run(c);
                assertNotEquals("SUCCEEDED", status(rig, client, pending.id()).get("state").asString());
                assertEquals(0, version(rig));
                assertEquals(0, receipts(rig));
                assertEquals(0L, rig.database.scalar("SELECT COUNT(*) FROM arte_ai_reservation", Long.class));
                assertEquals(0L, rig.database.scalar("SELECT COUNT(*) FROM arte_ai_settlement", Long.class));
            });
        }
    }

    @Test
    void approvalDecisionOnSecondContextRechecksCurrentQualification() throws Exception {
        try (ToolAcceptanceRig rig = new ToolAcceptanceRig()) {
            rig.context().run(first -> {
                assertNull(first.getStartupFailure());
                ManagementHttpHarness initialClient = rig.client(first);
                Pending pending = submit(rig, initialClient, publish(rig, first, initialClient), "0", "Approval qualification");
                rig.context().run(second -> {
                    assertNull(second.getStartupFailure());
                    ManagementHttpHarness decisionClient = rig.client(second);
                    Map<String, Object> lookup = Map.of("scope", rig.scope, "invocationId", pending.id());
                    JsonNode before = rig.post(decisionClient, "tool/getApproval", lookup, null, 200);
                    Map<String, Object> decision = Map.of("scope", rig.scope, "approvalId", before.get("approvalId").asString(),
                            "expectedVersion", before.get("version").asString(), "subjectDigest", before.get("subjectDigest").asString(),
                            "decision", "APPROVE");
                    String key = "qualification-" + pending.id();
                    rig.database.execute("DELETE FROM arte_rbac_relation WHERE source='alice' AND target='aiTool:invoke'");
                    rig.post(decisionClient, "tool/decideApproval", decision, key, 403);
                    JsonNode after = rig.post(initialClient, "tool/getApproval", lookup, null, 200);
                    assertEquals(before.get("version"), after.get("version"));
                    assertEquals("WAITING_APPROVAL", status(rig, initialClient, pending.id()).get("state").asString());
                    assertEquals(0, version(rig));
                    assertEquals(0, receipts(rig));

                    rig.database.execute("INSERT INTO arte_rbac_relation(source,binding_type,target) VALUES('alice','user_to_operation','aiTool:invoke')");
                    rig.post(decisionClient, "tool/decideApproval", decision, key, 202);
                });
            });
        }
    }

    @Test
    void directAdapterCannotBypassUnapprovedInvocationFence() throws Exception {
        try (var r = new ToolAcceptanceRig()) {
            r.context().run(c -> {
                assertNull(c.getStartupFailure());
                var client = r.client(c);
                var p = submit(r, client, publish(r, c, client), "0", "Forged direct call");
                var codec = c.getBean(com.arte.ai.spi.persistence.ExecutionRecordCodec.class);
                var snapshot = codec.decode(r.database.scalar("SELECT snapshot FROM arte_ai_tool_execution_snapshot", String.class), com.arte.ai.pojo.tool.ToolExecutionSnapshot.class);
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
            r.context().run(c -> {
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
            r.context().run(c -> {
                assertNull(c.getStartupFailure());
                var client = r.client(c);
                String binding = publish(r, c, client);
                for (var args : List.of(Map.of("expectedVersion", "0", "name", "Name", "description", "", "workspaceId", "foreign"),
                        Map.of("expectedVersion", "9223372036854775808", "name", "Name", "description", ""), Map.of("expectedVersion", "0", "name", "  hidden trim  ", "description", "")))
                    r.post(client, "tool/previewInvocation", Map.of("scope", r.scope, "input", Map.of("bindingId", binding, "arguments", args)), null, args.containsKey("workspaceId") ? 409 : 400);
                assertEquals(0L, r.database.scalar("SELECT COUNT(*) FROM arte_ai_invocation", Long.class));
            });
        }
    }
}
