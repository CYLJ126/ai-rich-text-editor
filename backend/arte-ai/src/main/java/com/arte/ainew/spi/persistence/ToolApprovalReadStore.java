package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.GatewayCall;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.pojo.tool.ToolInvocation;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 工具审批查询及参与者索引。审批展示仍由应用层核验当前资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:42 ✾
 */
public interface ToolApprovalReadStore {
    Mono<ToolApproval> find(ExecutionOwner owner, String invocationId);

    /** 网关须根据已持久化的审批和当前 Attempt 验证本次派发。 */
    default Mono<Void> requireApproved(GatewayCall<ToolInvocation> call) {
        return Mono.error(new org.springframework.security.access.AccessDeniedException("Approval dispatch verification unavailable"));
    }

    /** 按可信主体的完整归属定位参与的审批。 */
    default Mono<ToolApproval> visible(ExecutionOwner actor, String approvalId, String invocationId) {
        return Mono.error(new UnsupportedOperationException("Approval audience lookup unavailable"));
    }

    /**
     * 一页待审批记录及其持久化游标。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 00:42 ✾
     */
    record Inbox(List<ToolApproval> records, String nextCursor, boolean exhausted) {}

    default Mono<Inbox> inbox(ExecutionOwner actor, String cursor, int limit) {
        return Mono.error(new UnsupportedOperationException("Approval inbox unavailable"));
    }
}
