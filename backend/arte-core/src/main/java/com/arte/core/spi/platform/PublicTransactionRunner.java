package com.arte.core.spi.platform;

import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;

import java.util.function.Supplier;

/**
 * 在 Reactor 上下文中传播的同库本地事务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/09 14:25 ✾
 */
public interface PublicTransactionRunner {

    /**
     * 订阅时加入同源可写事务，缺少事务时创建事务。由本调用创建事务时，提交成功后才发布结果。
     */
    <T> Mono<T> required(Supplier<? extends Mono<T>> work);

    /**
     * 本地只读一致快照；持久化实现须提供只读、可重复读事务，不能取得写门控。
     * 必须建立独立事务边界，不加入已有事务；实现不能退化为普通写事务。
     */
    <T> Mono<T> readOnly(Supplier<? extends Mono<T>> work);

    /** 在独立只读一致快照中读取流，订阅取消时释放数据库连接。 */
    <T> Publisher<T> readOnlyStream(Supplier<? extends Publisher<T>> work);

    /**
     * 当前订阅是否处于本数据源管理的只读事务中；事务外返回 false。
     */
    Mono<Boolean> isReadOnly();

    /**
     * 写门控不能加入展示读取事务。
     */
    Mono<Void> requireWritable();

    /**
     * 判断当前订阅是否存在可参与的同源本地事务。
     */
    Mono<Boolean> isTransactionActive();

    /**
     * 按 key 取得或创建绑定到实际外层事务的协作状态；同一事务的所有 required 嵌套和服务实例共享该状态。
     * 状态须随事务完成清理，挂起／恢复时跟随原事务。调用方须处于同源的有效事务。
     */
    <T> Mono<T> resource(Object key, Supplier<T> factory);

    /**
     * 将当前实际事务标记为必须回滚；即使调用方捕获异常，外层也不能提交。
     */
    Mono<Void> markRollbackOnly();

    /**
     * 最终写入／受理协作拒绝在事务外调用，不偷偷另开事务冒充原子提交。
     */
    Mono<Void> requireActive();
}
