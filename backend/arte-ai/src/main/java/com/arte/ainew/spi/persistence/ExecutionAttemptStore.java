package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionCommands;
import com.arte.ainew.pojo.execution.StoreOutcome;
import reactor.core.publisher.Mono;

/**
 * 为独立执行创建带 fencing 的尝试，提交前不表示已经对外发送。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 21:30 ✾
 */
public interface ExecutionAttemptStore {
    Mono<StoreOutcome<Attempt>> createAttempt(ExecutionCommands.CreateAttempt command);
}
