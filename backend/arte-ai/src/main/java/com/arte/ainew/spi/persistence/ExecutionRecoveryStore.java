package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.ExecutionCommands;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import reactor.core.publisher.Mono;

/**
 * 按数据库时钟中止失效的活跃 Attempt，并持久化原调用的恢复结果。
 * 未发送收敛为已知终态，可能已发送收敛为 UNKNOWN，费用按原账本证据另行处理。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 19:07 ✾
 */
public interface ExecutionRecoveryStore {
    Mono<StoreOutcome<Invocation>> stopExpired(ExecutionCommands.Version target);
}
