package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

/**
 * 按归属读取冻结的工具执行材料，记录损坏通过错误信号传播。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:50 ✾
 */
public interface ToolExecutionSnapshotReader {
    Mono<ToolExecutionSnapshot> snapshot(ExecutionOwner owner, String invocationId);
}
