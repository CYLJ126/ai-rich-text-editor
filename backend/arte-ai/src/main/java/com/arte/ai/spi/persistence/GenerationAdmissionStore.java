package com.arte.ai.spi.persistence;

import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.execution.ExecutionCommands.Accept;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.function.Supplier;

/**
 * 模型受理事务保存固定快照、调用、幂等记录及工作项，当前授权先于业务锁。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:10 ✾
 */
public interface GenerationAdmissionStore {
    Mono<Invocation> findAccepted(ExecutionOwner owner, String capabilityId, String idempotencyKey);

    Mono<StoreOutcome<Invocation>> accept(Accept command, ContextSnapshot snapshot, Supplier<Mono<Void>> authorization);

    default Mono<StoreOutcome<Invocation>> acceptPrepared(Accept command, ContextSnapshot snapshot, Supplier<Mono<Void>> authorization,
                                                          Supplier<Mono<Void>> claim) {
        return Mono.error(new UnsupportedOperationException("Reactive prepared action admission unavailable"));
    }

    default Mono<StoreOutcome<Invocation>> acceptLinkedPrepared(Accept command, ContextSnapshot snapshot, Supplier<Mono<Void>> authorization,
            Supplier<Mono<Void>> claim, java.util.function.Function<Invocation, Mono<Void>> link) {
        return Mono.error(new UnsupportedOperationException("Linked prepared action admission unavailable"));
    }
}
