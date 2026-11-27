package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.ExecutionCommands.Guard;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.thinking.ThinkingContracts.Snapshot;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

/**
 * 独立保存思考展示快照，写入需要当前执行租约，读取由上层先核验当前权限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 15:52 ✾
 */
public interface ThinkingSnapshotStore {

    Mono<StoreOutcome<Long>> save(Guard guard, long version, Snapshot snapshot);

    Mono<Snapshot> find(ExecutionOwner owner, String invocationId, String attemptId);
}
