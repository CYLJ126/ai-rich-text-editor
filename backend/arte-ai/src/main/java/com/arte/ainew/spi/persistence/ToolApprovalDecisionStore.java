package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.pojo.tool.ToolApprovalCommand;
import com.arte.ainew.pojo.tool.ToolApprovalReceipt;
import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.function.BiFunction;

/**
 * 在审批决定的原写事务中复核当前资格，首次决定与同键重放共用门控。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:27 ✾
 */
public interface ToolApprovalDecisionStore {
    Mono<StoreOutcome<ToolApprovalReceipt>> decide(ToolApprovalCommand command, ExecutionOwner actor,
                                                    BiFunction<ToolApproval, ToolExecutionSnapshot, Mono<Void>> authorization);
}
