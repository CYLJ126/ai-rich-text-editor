package com.arte.ai.spi.adapter;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.core.pojo.reference.ResourceVersionRef;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * 资源上下文适配器服务
 * <p>
 * 组合模块提供已授权的固定资料，根据选定引用重新授权并读取实际内容；AI 核心不直接访问业务数据库。
 * 主要操作：按授权资源／范围输出内容及来源等。
 * 边界：AI 定义资源提供端口，组合模块提供文章或其他领域实现。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/4 17:45 ✾
 **/
public interface ResourceContextAdapter {

    /**
     * 注册的资源类型，缺少对应提供者时明确不支持。
     */
    String resourceType();

    /**
     * 先授权读取与外发再解析固定资源和范围，返回完整所选文本及摘要。容量裁剪由 AI 组装服务执行。
     */
    Mono<ContextSnapshot.Fragment> resolve(ResourceVersionRef resource, ContextBudget budget, ExecutionContext context);

    /** 同批解析固定范围，按输入顺序返回；独立资源默认沿用单项读取。 */
    default Mono<List<ContextSnapshot.Fragment>> resolveBatch(List<ResourceVersionRef> resources, ContextBudget budget, ExecutionContext context) {
        return Flux.fromIterable(resources).concatMap(ref -> resolve(ref, budget, context)).collectList();
    }

    /** 在受理预检时复核并读取一个固定来源。实现可在同一只读快照完成两项操作。 */
    default Mono<ContextSnapshot.Fragment> resolveForAdmission(ResourceVersionRef resource, ContextBudget budget, ExecutionContext context) {
        return authorize(List.of(resource), Purpose.ADMISSION, context)
                .then(Mono.defer(() -> resolve(resource, budget, context)));
    }

    /**
     * Pin a selection to the authoritative resource version and content digest after authorization.
     */
    default Mono<ResourceVersionRef> pin(ResourceSelection selection, ExecutionContext context) {
        return Mono.error(new org.springframework.security.access.AccessDeniedException("AI source unavailable"));
    }

    default boolean discoversMaterials(ResourceSelection selection) {
        return false;
    }

    default boolean mayOmitDiscovery(ResourceSelection selection) {
        return false;
    }

    /** 仅用于新预检，按已授权的用户意图生成可独立复核的固定源。 */
    default Mono<List<ResourceVersionRef>> discover(ResourceSelection selection, String question, ExecutionContext context) {
        return Mono.error(new org.springframework.security.access.AccessDeniedException("AI source unavailable"));
    }

    enum MaterialFit {
        LEGACY, REQUIRED_COMPLETE, OPTIONAL_COMPLETE
    }

    /** 由资源提供方声明固定摘录是否必须完整入模。 */
    default MaterialFit materialFit(ResourceVersionRef resource) {
        return MaterialFit.LEGACY;
    }

    enum Purpose {
        PREPARE, ADMISSION, DISPATCH, EXTERNAL_SEND, REPLAY, HISTORY, CONVERSATION
    }

    /**
     * 在当前业务事实下重新核验全部固定来源。回放只要求读取资格。
     */
    Mono<Void> authorize(List<ResourceVersionRef> resources, Purpose purpose, ExecutionContext context);

    /**
     * 加入调用方实际事务，对当前来源加门控并重查资格。
     */
    void requireInCurrentTransaction(List<ResourceVersionRef> resources, Purpose purpose, ExecutionContext context);

    /**
     * 在调用方的响应式写事务内核验当前来源。不支持响应式复核的来源拒绝派发。
     */
    default Mono<Void> requireInReactiveTransaction(List<ResourceVersionRef> resources, Purpose purpose, ExecutionContext context) {
        return Mono.error(new org.springframework.security.access.AccessDeniedException("AI source unavailable"));
    }
}
