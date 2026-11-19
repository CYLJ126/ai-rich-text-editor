package com.arte.ainew.spi.persistence;

import reactor.core.publisher.Mono;

/**
 * 按耐久游标补建工具结果未知后的核对工作项。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:54 ✾
 */
public interface ToolOutcomeRecoveryStore {
    /** 补建本批缺失的记录，并在同一事务推进游标。 */
    Mono<Integer> recoverUnknownBatch();
}
