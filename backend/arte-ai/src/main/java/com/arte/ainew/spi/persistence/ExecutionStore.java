package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.execution.*;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 执行存储服务
 * 明确保存 Invocation／Attempt、归属、版本、结果引用；输出批次与重放游标归 EventStore。
 * <p>
 * 主要操作：Invocation／Attempt 记录、条件更新、关联工作项与结果查询等。
 * 边界：AI 定义状态契约，基础设施实现；Job 调度状态由公共 JobScheduler 管理，Run 历史另有权威。
 * <p>
 * 方法落实幂等作用域／摘要唯一约束、version 与 fencingToken 条件更新、Attempt 序号唯一性，
 * 以及终态／结果引用／Outbox 的提交边界。UNKNOWN 仅经远端核对收敛，不重新派发。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/4 17:40 ✾
 **/
public interface ExecutionStore {
    /**
     * 原子提交幂等记录、Invocation、可选 Turn／会话 CAS、首事件和派发 Outbox；成功才可返回 Accepted。
     */
    Mono<StoreOutcome<Invocation>> accept(ExecutionCommands.Accept command);

    /**
     * 在本次受理写事务中先复核当前公共及 AI 资格，再写 Invocation／Turn／Outbox；失败整体回滚。
     */
    default Mono<StoreOutcome<Invocation>> accept(ExecutionCommands.Accept command, Runnable authorization) {
        return Mono.error(new UnsupportedOperationException("Atomic admission authorization is required"));
    }

    /**
     * 授权在领域锁前执行，资料快照只为本次新受理写入实际事务。
     */
    default Mono<StoreOutcome<Invocation>> accept(ExecutionCommands.Accept command, Runnable authorization, Runnable persistContext) {
        return Mono.error(new UnsupportedOperationException("Atomic context admission is required"));
    }

    /**
     * 当前授权归属不匹配与不存在均不返回对象；调用者仍负责校验权限／grant。
     */
    Mono<Invocation> find(ExecutionOwner owner, String invocationId);

    /**
     * 按耐久受理作用域读取原调用，供应用在会话版本／时间检查之前核对幂等摘要；不授予访问权。
     */
    Mono<Invocation> findAccepted(ExecutionOwner owner, String capabilityId, String idempotencyKey);

    /**
     * 按归属＋目标＋命令＋键防重；控制事件、回执及取消事实同事务保存。
     */
    Mono<StoreOutcome<ControlReceipt>> requestControl(ExecutionOwner owner, ExecutionControlRequest request);

    /**
     * TOOL 停止在执行记录锁内重验宿主资格；不支持原子门控的实现必须拒绝，不能先授权再另开写事务。
     * <ol>
     * <li>CANCEL - 保存耐久取消请求，根据执行情况决定是否立即完成取消。分尚未执行、已经可能执行、已经终态三种情况</li>
     * <li>PAUSE - 返回 UNSUPPORTED 回执，尚未实现暂停</li>
     * <li>RESUME - 返回 UNSUPPORTED 回执，尚未实现继续执行</li>
     * </ol>
     * 在同一写事务中完成“再次确认当前控制权限＋耐久保存控制命令”。实际停止传播由 Worker 执行，费用由预算链路另行收敛。
     */
    default Mono<StoreOutcome<ControlReceipt>> requestControl(ExecutionOwner owner, ExecutionControlRequest request, Runnable authorization) {
        return Mono.error(new UnsupportedOperationException("Atomic control authorization is required"));
    }

    /**
     * 耐久取消事实，不依赖通知、进程内对象或事件保留窗口。
     */
    Mono<Boolean> cancellationRequested(ExecutionOwner owner, String invocationId);

    Mono<Attempt> findAttempt(ExecutionOwner owner, String invocationId, String attemptId);

    Mono<StoreOutcome<Attempt>> createAttempt(ExecutionCommands.CreateAttempt command);

    Mono<StoreOutcome<Attempt>> acquireLease(ExecutionCommands.AcquireLease command);

    /**
     * 续租也作版本比较；失败后停止发送、追加和提交，不能认为仍拥有执行权。
     */
    Mono<StoreOutcome<Attempt>> renewLease(ExecutionCommands.Guard guard, Duration lease);

    /**
     * 原子停止数据库时钟下已失效的活跃 Attempt；未发送收敛为 INTERRUPTED，可能发送收敛为 UNKNOWN。
     * 推进版本／fencing 并提交终态及事件，不接管或重发；费用由预算端口独立处理。
     */
    Mono<StoreOutcome<Invocation>> stopExpired(ExecutionCommands.Version target);

    Mono<StoreOutcome<Attempt>> markDispatch(ExecutionCommands.Dispatch command);

    /**
     * 分步派发兼容路径，在真正标记发送的同一事务内复核；回调必须在领域锁之前执行。
     */
    default Mono<StoreOutcome<Attempt>> markDispatch(ExecutionCommands.Dispatch command, Runnable authorization) {
        return Mono.error(new UnsupportedOperationException("Atomic dispatch authorization is required"));
    }

    Mono<StoreOutcome<Invocation>> queue(ExecutionCommands.Version version);

    /**
     * 失败 Attempt 和 QUEUED 同事务，禁止不确定、已有输出或已取消的尝试重发。
     */
    Mono<StoreOutcome<Invocation>> queueRetry(ExecutionCommands.FailAttempt command, Duration backoff);

    Mono<StoreOutcome<Invocation>> queueExpiredRetry(ExecutionCommands.Version version, Duration backoff);

    Mono<java.time.Instant> retryNotBefore(ExecutionOwner owner, String invocationId, String attemptId);

    Mono<StoreOutcome<Invocation>> stopQueued(ExecutionCommands.Version version, ExecutionPayload.Terminal terminal);

    Mono<StoreOutcome<Attempt>> updateConditionally(ExecutionCommands.FailAttempt command);

    /**
     * 不提供 save(finalSnapshot)：普通 Worker 经此边界提交终态、结果引用、事件及 Outbox。
     * 带证据的人工核对另经 ReconciliationStore 原子提交执行收敛、费用及审计。
     */
    Mono<StoreOutcome<Invocation>> commitCompletion(ExecutionCommands.Complete command);

    Mono<StoreOutcome<Invocation>> commitCompletion(ExecutionCommands.CompleteBeforeAttempt command);
}
