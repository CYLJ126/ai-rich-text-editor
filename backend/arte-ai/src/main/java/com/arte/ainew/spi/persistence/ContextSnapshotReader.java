package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

/**
 * 读取指定执行归属的不可变输入快照，供派发复核与使用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 21:35 ✾
 */
public interface ContextSnapshotReader {
    Mono<ContextSnapshot> findSnapshot(ExecutionOwner owner, String snapshotId);
}
