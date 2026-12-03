package com.arte.ai.infrastructure.http;

import com.arte.ai.config.ChatCompletionsSseOptions;
import com.arte.ai.infrastructure.provider.openai.OpenAiResponsesWire;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.spi.adapter.ConnectionRuntime;
import com.arte.ai.spi.adapter.ProtocolAdapter;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

/**
 * OpenAI Responses 的单次 HTTP／SSE 协议适配
 * <p>
 * 通过受控连接执行流式交换，正文、思考摘要及终态事件交由供应商适配器解释。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:05 ✾
 */
public final class OpenAiResponsesProtocolAdapter implements ProtocolAdapter<OpenAiResponsesWire.Request, SseFrame, HttpConnectionRuntime.Handle> {

    public static final DefinitionRef DEFINITION = new DefinitionRef("protocol", "openai-responses-sse", "v1");
    static final String PATH = "/responses";
    private final HttpSseExchange<OpenAiResponsesWire.Request> transport;

    public OpenAiResponsesProtocolAdapter(JsonMapper json, ChatCompletionsSseOptions properties) {
        transport = new HttpSseExchange<>(json, properties);
    }

    @Override
    public DefinitionRef definition() {
        return DEFINITION;
    }

    @Override
    public Flux<SseFrame> exchange(OpenAiResponsesWire.Request request, ConnectionRuntime.Lease<HttpConnectionRuntime.Handle> connection,
                                   GatewayCall<?> call) {
        return transport.exchange(request, connection, call);
    }
}
