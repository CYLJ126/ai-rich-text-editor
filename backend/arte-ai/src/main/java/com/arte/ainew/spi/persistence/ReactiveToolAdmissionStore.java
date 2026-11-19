package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.function.Function;

/**
 * 工具受理的响应式同库事务入口，授权使用实际胜出快照。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:17 ✾
 */
public interface ReactiveToolAdmissionStore extends ToolExecutionSnapshotReader {
    Mono<ToolAdmissionStore.Accepted> findAccepted(ExecutionOwner owner, String bindingId, String idempotencyKey);

    Mono<StoreOutcome<ToolAdmissionStore.Accepted>> accept(ToolExecutionSnapshot snapshot,
                                                          Function<ToolExecutionSnapshot, Mono<Void>> authorization);

    Mono<StoreOutcome<ToolAdmissionStore.Accepted>> awaitApproval(ToolExecutionSnapshot snapshot, ToolApproval.Plan plan,
                                                                 Function<ToolExecutionSnapshot, Mono<Void>> authorization);
}
