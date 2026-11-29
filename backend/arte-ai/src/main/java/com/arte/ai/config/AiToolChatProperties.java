package com.arte.ai.config;

import com.arte.ai.common.validation.ContractChecks;

import java.time.Duration;

/**
 * 工具聊天的轮询、租约和领取批量默认值。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 22:00 ✾
 */
public record AiToolChatProperties(boolean enabled, boolean workerEnabled, Duration pollInterval,
                                   Duration lease, int batchSize) {

    public AiToolChatProperties {
        ContractChecks.require(!workerEnabled || enabled, "Run worker requires tool chat to be enabled");
        pollInterval = pollInterval == null ? Duration.ofSeconds(1) : pollInterval;
        lease = lease == null ? Duration.ofSeconds(45) : lease;
        batchSize = batchSize == 0 ? 8 : batchSize;
        ContractChecks.require(pollInterval.compareTo(Duration.ofMillis(100)) >= 0 && pollInterval.compareTo(Duration.ofSeconds(30)) <= 0,
                "Run polling must be within 100 ms and 30 seconds");
        ContractChecks.require(lease.compareTo(Duration.ofSeconds(10)) >= 0 && lease.compareTo(Duration.ofMinutes(1)) <= 0,
                "Run lease must be within 10 seconds and 1 minute");
        ContractChecks.range(batchSize, "Run claim batch", 1, 32);
    }
}
