package com.arte.ai.spi.gateway;

import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ModelRouteKey;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.GenerationSignal;
import com.arte.ai.pojo.generation.ProviderContinuationRef;
import com.arte.ai.pojo.thinking.ThinkingContracts;
import com.arte.ai.pojo.tool.ToolSetSnapshot;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 模型网关服务
 * <p>
 * 主要操作：generate、生成事件与最终 ModelResult
 * 边界：接收类型化生成请求，不直接执行业务工具
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/4 16:58 ✾
 **/
public interface ModelGateway {

    /**
     * 本地装配目录仅公开路由元数据。
     */
    default List<ModelRouteKey> routes() {
        return List.of();
    }

    /**
     * 审核连接及计划使用同一套文本与已声明特性的能力判定。
     */
    default boolean supportsModel(ResolvedBinding binding, ConnectionDefinition connection) {
        var features = binding.capability().features();
        return supportsTextChat(binding, connection)
                && (!features.contains(CapabilityDescriptor.Feature.TOOL_CALLS) || supportsToolChat(binding, connection))
                && (!features.contains(CapabilityDescriptor.Feature.THINKING) || thinking(binding, connection) != null);
    }

    /**
     * 本地元数据判断：该网关是否支持此绑定／连接的纯文本流式聊天。
     * 不读取凭据、不发请求、不授予权限；自定义网关须显式声明支持，否则不进入聊天发现列表。
     */
    default boolean supportsImageChat(ResolvedBinding binding, ConnectionDefinition connection) {
        return false;
    }

    default boolean supportsTextChat(ResolvedBinding binding, ConnectionDefinition connection) {
        return false;
    }

    /**
     * 绑定及连接已解析后，本地确认工具提议协议；默认关闭，不探测供应商。
     */
    default boolean supportsToolChat(ResolvedBinding binding, ConnectionDefinition connection) {
        return false;
    }

    /**
     * 内部工具 Run 需要精确路由、思考值域及续传存储均可用。
     */
    default boolean supportsThinkingToolChat(ResolvedBinding binding, ConnectionDefinition connection, GenerationOptions options) {
        return false;
    }

    /**
     * 受审绑定对应的思考选项，空值表示此绑定不开放思考。
     */
    default ThinkingContracts.Capability thinking(ResolvedBinding binding, ConnectionDefinition connection) {
        return null;
    }

    /**
     * 预检与发送共享具体适配器的思考参数判定。
     */
    default boolean supportsThinking(ResolvedBinding binding, ConnectionDefinition connection, GenerationOptions options,
                                     boolean usesTools) {
        var capability = thinking(binding, connection);
        return capability != null && capability.allows(options, usesTools);
    }

    /**
     * 每次订阅至多发送一次模型请求；同一流返回增量及最终 Result／Failure，不拆成两次远端调用。
     * 冷 Publisher，仅 Coordinator 订阅；不内部 subscribe、retry 或推进 Invocation 状态。
     * 遵守期限、取消与输出上限；无结束信号的流结束不能当成成功。
     * 业务失败转换为 Failure；订阅前校验／基础设施异常可 onError，协调器不得据此假定未执行。
     */
    Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call);

    /** 只有实际传输已覆盖完整外发复核时，网关才能省去调用方提供的前置来源检查。 */
    default Flux<GenerationSignal> generateWithSourceCheck(GatewayCall<GenerationRequest> call, Mono<Void> sourceCheck) {
        return sourceCheck.thenMany(Flux.defer(() -> generate(call)));
    }

    /**
     * 内部单轮工具协议入口；快照须由受信集合准备流程产生，不接受 HTTP 直接绑定。
     */
    default Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        if (tools != null) return Flux.error(new UnsupportedOperationException("Tool protocol is not supported"));
        return generate(call);
    }

    /**
     * 续传引用仅限可信 Run；未实现续传的适配器拒绝非空引用。
     */
    default Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools,
                                            List<ProviderContinuationRef> continuations) {
        if (!continuations.isEmpty())
            return Flux.error(new UnsupportedOperationException("Provider continuation is not supported"));
        return generate(call, tools);
    }
}
