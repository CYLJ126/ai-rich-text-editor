package com.arte.ai.config;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.control.CapabilityCatalog;
import com.arte.ai.api.control.ConnectionManager;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.gateway.DefaultModelGateway;
import com.arte.ai.infrastructure.http.*;
import com.arte.ai.infrastructure.provider.deepseek.DeepSeekGenerationProviderAdapter;
import com.arte.ai.infrastructure.provider.deepseek.DeepSeekWire;
import com.arte.ai.infrastructure.provider.openai.OpenAiResponsesProviderAdapter;
import com.arte.ai.infrastructure.provider.openai.OpenAiResponsesWire;
import com.arte.ai.infrastructure.provider.qwen.QwenGenerationProviderAdapter;
import com.arte.ai.infrastructure.provider.qwen.QwenWire;
import com.arte.ai.spi.adapter.GenerationRoute;
import com.arte.ai.spi.credential.ConnectionCredentialResolver;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.persistence.ProviderContinuationStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.List;

/**
 * 第 4 步的显式装配，仅构造运行组件，不连接供应商、不执行派发或启动 Worker。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 14:01 ✾
 */
@AutoConfiguration(after = AiAdmissionConfiguration.class)
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
@ConditionalOnBean(AdmissionAuthorization.class)
@ConditionalOnMissingBean(ModelGateway.class)
@EnableConfigurationProperties(AiHttpProperties.class)
public class AiGenerationConfiguration {

    private static final ChatCompletionsSseOptions SSE_OPTIONS = ChatCompletionsSseOptions.defaults(null);

    /**
     * 受控 HTTP 连接运行时，负责连接借用、释放、失效及发送边界的授权和凭据解析。
     * <p>
     * 使用独立、有界的连接池、DNS 调度器和事件循环，并校验出口目标。
     * Spring 容器销毁时调用 close，释放该运行时拥有的资源；装配阶段不连接供应商。
     *
     * @param connections 当前连接定义及使用权限的解析入口
     * @param authorization 当前主体的准入授权校验器
     * @param credentials 发送时使用的凭据解析器
     * @param properties 模型、HTTP 工具和 MCP 工具分别持有的 HTTP 资源参数
     * @param clock AI 层时钟，用于运行期限校验
     * @return 由 Spring 管理生命周期的 HTTP 连接运行时
     */
    @Bean(name = "aiHttpConnectionRuntime", initMethod = "warmupResources", destroyMethod = "close")
    HttpConnectionRuntime runtime(ConnectionManager connections, AdmissionAuthorization authorization,
                                  ConnectionCredentialResolver credentials, AiHttpProperties properties,
                                  @Qualifier("aiClock") Clock clock,
                                  @Qualifier("aiModelEgressPolicy") ObjectProvider<HttpEgressPolicy> egress) {
        HttpEgressPolicy policy = egress.getIfAvailable(() -> new HttpEgressPolicy(List::of));
        return new HttpConnectionRuntime(connections, authorization, credentials, properties.model(), clock, policy);
    }

    /**
     * DeepSeek 文本生成适配器，负责请求映射、响应校验及生成信号的有界聚合。
     * <p>
     * 仅登记本地 Schema 支持，精确目录在实际使用时通过数据库端口读取。
     * 新发布能力可复用已登记 Schema 及适配器支持的特性，精确版本与当前资格仍由控制目录逐次验证。
     *
     * @return DeepSeek 请求及响应语义适配器
     */
    @Bean("aiDeepSeekProviderAdapter")
    DeepSeekGenerationProviderAdapter provider() {
        return new DeepSeekGenerationProviderAdapter(GenerationJson.mapper(SSE_OPTIONS.maxFrameBytes()));
    }

    /**
     * Chat Completions SSE 协议适配器，负责单次 HTTP POST、响应状态校验和 SSE 帧解码。
     * <p>
     * 使用连接运行时提供的 Lease 执行交换，保留 [DONE] 结束标记，并落实请求和响应帧字节上限。
     * DeepSeek 专有请求 DTO 保留在内部泛型边界，装配阶段不发送请求。
     *
     * @return DeepSeek 请求使用的 SSE 协议适配器
     */
    @Bean("aiChatCompletionsSseProtocolAdapter")
    ChatCompletionsSseProtocolAdapter<DeepSeekWire.Request> protocol() {
        return new ChatCompletionsSseProtocolAdapter<>(GenerationJson.mapper(SSE_OPTIONS.maxFrameBytes()), SSE_OPTIONS);
    }

    @Bean("aiDeepSeekGenerationRoute")
    GenerationRoute<DeepSeekWire.Request, SseFrame, HttpConnectionRuntime.Handle> deepSeekRoute(
            @Qualifier("aiHttpConnectionRuntime") HttpConnectionRuntime runtime,
            DeepSeekGenerationProviderAdapter provider, ChatCompletionsSseProtocolAdapter<DeepSeekWire.Request> protocol) {
        return new GenerationRoute<>(provider, protocol, runtime);
    }

    @Bean("aiQwenGenerationRoute")
    GenerationRoute<QwenWire.Request, SseFrame, HttpConnectionRuntime.Handle> qwenRoute(
            @Qualifier("aiHttpConnectionRuntime") HttpConnectionRuntime runtime) {
        var json = GenerationJson.mapper(SSE_OPTIONS.maxFrameBytes());
        return new GenerationRoute<>(new QwenGenerationProviderAdapter(json),
                new ChatCompletionsSseProtocolAdapter<>(json, SSE_OPTIONS), runtime);
    }

    @Bean("aiOpenAiGenerationRoute")
    GenerationRoute<OpenAiResponsesWire.Request, SseFrame, HttpConnectionRuntime.Handle> openAiRoute(
            @Qualifier("aiHttpConnectionRuntime") HttpConnectionRuntime runtime) {
        var json = GenerationJson.mapper(SSE_OPTIONS.maxFrameBytes());
        return new GenerationRoute<>(new OpenAiResponsesProviderAdapter(json),
                new OpenAiResponsesProtocolAdapter(json, SSE_OPTIONS), runtime);
    }

    @Bean("aiOpenAiCompatibleGenerationRoute")
    GenerationRoute<OpenAiResponsesWire.Request, SseFrame, HttpConnectionRuntime.Handle> openAiCompatibleRoute(
            @Qualifier("aiHttpConnectionRuntime") HttpConnectionRuntime runtime) {
        JsonMapper json = GenerationJson.mapper(SSE_OPTIONS.maxFrameBytes());
        return new GenerationRoute<>(OpenAiResponsesProviderAdapter.compatible(json),
                new OpenAiResponsesProtocolAdapter(json, SSE_OPTIONS), runtime);
    }

    /**
     * 单次文本模型网关，串联控制面校验、供应商映射、协议交换和连接资源管理。
     * <p>
     * 同一个固定目录同时提供 CapabilityCatalog 与 BindingManager；网关落实绝对期限和本地取消，
     * 每次订阅执行一次交互，不内部重试。Invocation 派发、预算及耐久终态提交由执行协调器负责。
     *
     * @param capabilities 固定能力与绑定目录，负责当前授权下的解析及请求校验
     * @param bindings 模型绑定解析入口
     * @param connections 当前连接定义的解析入口
     * @param routes 固定供应商、协议及运行时组合
     * @param clock AI 层时钟，用于绝对期限控制
     * @param continuations 内部续传存储，未装配时组合路径拒绝发送
     * @return 内部单次模型交互网关
     */
    @Bean("aiModelGateway")
    ModelGateway modelGateway(CapabilityCatalog capabilities, BindingManager bindings, ConnectionManager connections,
                              List<GenerationRoute<?, ?, ?>> routes,
                              @Qualifier("aiClock") Clock clock, ObjectProvider<ProviderContinuationStore> continuations,
                              ObjectProvider<com.arte.ai.spi.vision.ChatImages> images) {
        return new DefaultModelGateway(capabilities, bindings, connections, routes, clock, continuations::getIfAvailable).images(images::getIfAvailable);
    }
}
