package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

/**
 * 实际输入字节存储端口；独立于运行对象及 Invocation 权威，目前仅声明。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 13:09 ✾
 */
public interface ContextSnapshotStore extends ContextSnapshotReader {
    /**
     * owner＋snapshotId 唯一；同内容返回 REPLAYED、不同内容返回 IDEMPOTENCY_CONFLICT，不覆盖旧输入。
     */
    Mono<StoreOutcome<ContextSnapshot>> put(ExecutionOwner owner, ContextSnapshot snapshot);

    /**
     * 在受理的同一物理事务保存资料快照，禁止退回独立写入。
     */
    default StoreOutcome<ContextSnapshot> putInCurrentTransaction(ExecutionOwner owner, ContextSnapshot snapshot) {
        throw new UnsupportedOperationException("Atomic context persistence unavailable");
    }

    /**
     * 必须带 owner 读取；不存在返回 empty，应用边界转换为明确错误并重新授权。
     */
    Mono<ContextSnapshot> find(ExecutionOwner owner, String snapshotId);

    @Override
    default Mono<ContextSnapshot> findSnapshot(ExecutionOwner owner, String snapshotId) {
        return find(owner, snapshotId);
    }
}
