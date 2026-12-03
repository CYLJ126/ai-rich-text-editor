package com.arte.ai.infrastructure.http;

import com.arte.ai.config.ChatCompletionsSseOptions;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.spi.adapter.ConnectionRuntime;
import com.arte.ai.spi.adapter.ProtocolAdapter;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

/**
 * 单次 Chat Completions HTTP／SSE 交换
 * <p>
 * 复用受控连接和有界 SSE 传输，保留 Chat Completions 的结束标记。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 14:01 ✾
 */
public final class ChatCompletionsSseProtocolAdapter<Q> implements ProtocolAdapter<Q, SseFrame, HttpConnectionRuntime.Handle> {

    public static final DefinitionRef DEFINITION = new DefinitionRef("protocol", "chat-completions-sse", "v1");
    private final HttpSseExchange<Q> transport;

    public ChatCompletionsSseProtocolAdapter(JsonMapper json, ChatCompletionsSseOptions properties) {
        transport = new HttpSseExchange<>(json, properties);
    }

    @Override
    public DefinitionRef definition() {
        return DEFINITION;
    }

    @Override
    public Flux<SseFrame> exchange(Q request, ConnectionRuntime.Lease<HttpConnectionRuntime.Handle> connection, GatewayCall<?> call) {
        return transport.exchange(request, connection, call);
    }
}
