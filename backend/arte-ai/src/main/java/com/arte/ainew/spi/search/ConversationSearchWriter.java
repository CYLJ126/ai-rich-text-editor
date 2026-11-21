package com.arte.ainew.spi.search;

import com.arte.ainew.pojo.search.SearchSync.Mutation;
import com.arte.ainew.pojo.search.SearchSync.Scope;
import com.arte.ainew.pojo.search.SearchSync.WriteResult;

import java.util.List;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

/**
 * 会话搜索 ES 写入接口
 * <p>
 * 负责批量更新或删除索引记录、清理归档残留，以及创建和激活索引代际。
 * 生产链路通过响应式端口写入固定物理代际。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
public interface ConversationSearchWriter {

    List<WriteResult> write(String generation, List<Mutation> mutations, Runnable beforeSend) throws Exception;

    default List<WriteResult> write(String generation, List<Mutation> mutations) throws Exception {
        return write(generation, mutations, () -> {
        });
    }

    /**
     * 归档清理包含不在后台账本中的残留，条件删除不覆盖并发恢复。
     */
    boolean purgeArchived(String generation, Scope scope, Runnable beforeDelete) throws Exception;

    default Mono<List<WriteResult>> write(String generation, List<Mutation> mutations, Supplier<Mono<Void>> beforeSend,
                                         Scheduler io) {
        return Mono.defer(beforeSend).then(Mono.fromCallable(() -> write(generation, mutations)).subscribeOn(io));
    }

    default Mono<Boolean> purgeArchived(String generation, Scope scope, Supplier<Mono<Void>> beforeDelete, Scheduler io) {
        return Mono.defer(beforeDelete).then(Mono.fromCallable(() -> purgeArchived(generation, scope, () -> {})).subscribeOn(io));
    }

    void createGeneration(String generation) throws Exception;

    void activateGeneration(String generation) throws Exception;

    default Mono<Void> createGeneration(String generation, Scheduler io) {
        return Mono.fromCallable(() -> {
            createGeneration(generation);
            return true;
        }).subscribeOn(io).then();
    }

    default Mono<Void> activateGeneration(String generation, Scheduler io) {
        return Mono.fromCallable(() -> {
            activateGeneration(generation);
            return true;
        }).subscribeOn(io).then();
    }
}
