package com.arte.ai.spi.persistence;

import com.arte.ai.config.AiExecutionProperties.DispatchLimits;
import com.arte.ai.pojo.execution.OutboxMessage;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;

/**
 * DB 时钟和 Outbox fencing 仲裁并发额度与固定窗口请求频率，跨实例共享。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/8 22:05 ✾
 */
public interface DispatchLimitStore {

    /** rateBlockedUntil is the DB-clock boundary of an exhausted fixed rate window, if any. */
    record Decision(boolean granted, Duration retryAfter, Instant rateBlockedUntil) {
        public Decision(boolean granted, Duration retryAfter) {
            this(granted, retryAfter, null);
        }

        public boolean rateWindowReaches(Instant deadline) {
            return !granted && rateBlockedUntil != null && !rateBlockedUntil.isBefore(deadline);
        }
    }

    Mono<Decision> acquireDispatchPermit(OutboxMessage message, String modelKey, DispatchLimits limits);

    Mono<Void> releaseDispatchPermit(OutboxMessage message);
}
