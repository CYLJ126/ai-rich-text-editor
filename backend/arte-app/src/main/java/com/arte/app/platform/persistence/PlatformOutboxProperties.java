package com.arte.app.platform.persistence;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 平台 Outbox 投递配置，控制投递开关、批量领取、租约、轮询及失败重试间隔。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:03 ✾
 */
@ConfigurationProperties(prefix = "arte.platform.outbox", ignoreUnknownFields = false)
public record PlatformOutboxProperties(
        boolean enabled,
        @DefaultValue("50") int batchSize,
        @DefaultValue("30s") Duration lease,
        @DefaultValue("1s") Duration pollInterval,
        @DefaultValue("5s") Duration retryDelay) {
    public PlatformOutboxProperties {
        if (batchSize < 1 || batchSize > 100
                || lease.compareTo(Duration.ofSeconds(5)) < 0
                || pollInterval.isZero() || pollInterval.isNegative()
                || retryDelay.isNegative()) {
            throw new IllegalArgumentException("Invalid platform outbox limits");
        }
    }
}
