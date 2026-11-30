package com.arte.app.platform.persistence;

import com.arte.ai.application.execution.InvocationDispatchWorker;
import com.arte.app.platform.ai.tool.LocalWorkspaceTools;
import org.springframework.context.ApplicationContext;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 正式审批写工具验收的共享装配；所有数据库均来自 ToolAcceptanceRig。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 10:48 ✾
 */
class ToolWriteAcceptanceRig {

    static final Duration WAIT = Duration.ofSeconds(15);

    record Pending(String id, Map<String, Object> command, String key) {
    }

    String publish(ToolAcceptanceRig r, ApplicationContext c, ManagementHttpHarness client) throws Exception {
        var refresh = r.post(client, "tool/refreshLocalCatalog", Map.of("scope", r.scope, "reason", "write acceptance"), UUID.randomUUID().toString(), 200);
        assertTrue(refresh.get("nodeDiscoveryHealthy").asBoolean());
        var review = Map.of("examples", List.of(Map.of("input", Map.of("expectedVersion", "0", "name", "New name", "description", "New description"),
                        "output", Map.of("workspaceId", "space", "name", "New name", "version", "1", "operationId", "operation"))),
                "riskEvidence", "Only current scope details; current WORKSPACE_UPDATE, fixed version and approval; no members or permissions changed",
                "idempotencyEvidence", "WorkspaceService.rename and arte_platform_command commit together; stable key from original invocation; integration verified",
                "minimumApproval", "REQUESTER_CONFIRMATION");
        r.post(client, "tool/publishTool", Map.of("scope", r.scope, "tool", LocalWorkspaceTools.TOOL, "expectedVersion", "0", "reason", "reviewed write fixture", "review", review), "publish-write", 200);
        return r.post(client, "tool/prepareDefaultBinding", Map.of("scope", r.scope, "tool", LocalWorkspaceTools.TOOL, "configuration", Map.of()), "write-binding", 200).get("bindingId").asString();
    }

    Pending submit(ToolAcceptanceRig r, ManagementHttpHarness client, String binding, String version, String name) throws Exception {
        return submit(r, client, binding, version, name, 4096);
    }

    Pending submit(ToolAcceptanceRig r, ManagementHttpHarness client, String binding, String version, String name, long outputLimit) throws Exception {
        var input = Map.of("bindingId", binding, "arguments", Map.of("expectedVersion", version, "name", name, "description", "Updated description"), "timeoutSeconds", 120, "maxOutputBytes", outputLimit);
        var preview = r.post(client, "tool/previewInvocation", Map.of("scope", r.scope, "input", input), null, 200);
        assertEquals("REQUESTER_CONFIRMATION", preview.get("approvalMode").asString());
        assertTrue(preview.get("costDescription").asString().contains("业务写"));
        var command = new HashMap<String, Object>();
        command.put("scope", r.scope);
        command.put("input", input);
        command.put("expectedPlanDigest", preview.get("planDigest").asString());
        String key = UUID.randomUUID().toString();
        String id = r.post(client, "tool/invokeTool", command, key, 202).get("executionId").asString();
        assertEquals("WAITING_APPROVAL", status(r, client, id).get("state").asString());
        return new Pending(id, command, key);
    }

    JsonNode approve(ToolAcceptanceRig r, ManagementHttpHarness client, Pending p) throws Exception {
        var d = r.post(client, "tool/getApproval", Map.of("scope", r.scope, "invocationId", p.id()), null, 200);
        assertEquals("RESOURCE_WRITE", d.get("sideEffect").asString());
        return r.post(client, "tool/decideApproval", Map.of("scope", r.scope, "approvalId", d.get("approvalId").asString(), "expectedVersion", d.get("version").asString(),
                "subjectDigest", d.get("subjectDigest").asString(), "decision", "APPROVE"), "decision-" + p.id(), 202);
    }

    JsonNode status(ToolAcceptanceRig r, ManagementHttpHarness client, String id) throws Exception {
        return r.post(client, "invocation/getInvocationStatus", Map.of("scope", r.scope, "invocationId", id), null, 200);
    }

    long version(ToolAcceptanceRig r) {
        return r.database.scalar("SELECT version FROM arte_platform_workspace WHERE id=?", Long.class, r.scope.workspaceId());
    }

    long receipts(ToolAcceptanceRig r) {
        return r.database.scalar("SELECT COUNT(*) FROM arte_platform_command WHERE command_type='workspace:rename'", Long.class);
    }

    void run(ApplicationContext c) {
        c.getBean(InvocationDispatchWorker.class).pollOnce().block(WAIT);
    }

}
