package com.arte.ai.spi.adapter;

import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.pojo.generation.*;
import com.arte.ai.pojo.thinking.ThinkingContracts;
import com.arte.ai.pojo.tool.ToolSetSnapshot;
import com.arte.core.pojo.reference.ArtifactRef;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

/**
 * 生成供应商的流映射扩展
 * <p>
 * 非流结果使用 ProviderAdapter.mapResult。
 * 聚合工具参数、用量及完整输出，在同一次上游订阅中产生唯一 Result／Failure；
 * 不内部 subscribe、cache 无界输出或重新调用供应商，缺失结束信号不得伪装成功。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 13:09 ✾
 */
public interface GenerationProviderAdapter<Q, S> extends ProviderAdapter<GenerationRequest, Q, S, ModelResult> {

    /**
     * 校验受审模型与连接的组合，供发布、发现及发送共同使用。
     */
    default Q mapVisionRequest(GatewayCall<GenerationRequest> call, Map<ArtifactRef, String> images) {
        throw new UnsupportedOperationException("Vision protocol is not supported");
    }

    default boolean supportsBinding(ResolvedBinding binding, ConnectionDefinition connection) {
        return supports(binding.capability());
    }

    /**
     * 返回此固定绑定的受审思考选项。
     */
    default ThinkingContracts.Capability thinking(ResolvedBinding binding) {
        return null;
    }

    default boolean supportsThinking(ResolvedBinding binding, GenerationOptions options, boolean usesTools) {
        var capability = thinking(binding);
        return capability != null && capability.allows(options, usesTools);
    }

    /**
     * 该固定协议及模型组合能否回放由网关验证的原始材料。
     */
    default boolean supportsContinuation(ResolvedBinding binding) {
        return false;
    }

    /**
     * 工具协议须显式实现，纯文本适配器不因能力声明带有 TOOL_CALLS 而自动开放。
     */
    default boolean supportsToolChat(CapabilityDescriptor capability) {
        return false;
    }

    /**
     * 显式固定集合的协议入口；未实现工具协议的适配器默认拒绝。
     */
    default Q mapRequest(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        if (tools != null) throw new UnsupportedOperationException("Tool protocol is not supported");
        return mapRequest(call);
    }

    default Q mapRequest(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools, List<ProviderContinuationMaterial> continuations) {
        if (!continuations.isEmpty()) throw new UnsupportedOperationException("Provider continuation is not supported");
        return mapRequest(call, tools);
    }

    default Flux<GenerationSignal> mapStream(Flux<S> responses, GatewayCall<GenerationRequest> call,
                                             ToolSetSnapshot tools) {
        if (tools != null) return Flux.error(new UnsupportedOperationException("Tool protocol is not supported"));
        return mapStream(responses, call);
    }

    Flux<GenerationSignal> mapStream(Flux<S> responses, GatewayCall<GenerationRequest> call);
}
