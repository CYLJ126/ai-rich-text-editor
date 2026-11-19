package com.arte.ainew.spi.persistence;

import reactor.core.publisher.Mono;

/**
 * 扫描并原子收尾到期的工具审批。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:46 ✾
 */
public interface ToolApprovalExpiryStore {
    /** 有界恢复，每条独立事务，与决定和取消共用调用锁。 */
    Mono<Integer> expire(int limit);
}
