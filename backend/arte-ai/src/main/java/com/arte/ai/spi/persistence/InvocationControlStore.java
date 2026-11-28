package com.arte.ai.spi.persistence;

import com.arte.ai.pojo.execution.ControlReceipt;
import com.arte.ai.pojo.execution.ExecutionControlRequest;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.function.Supplier;

/**
 * 在同一事务内记录调用控制回执及其耐久状态变化。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:23 ✾
 */
public interface InvocationControlStore {
    Mono<StoreOutcome<ControlReceipt>> requestControl(ExecutionOwner owner, ExecutionControlRequest request,
                                                     Supplier<Mono<Void>> authorization);
}
