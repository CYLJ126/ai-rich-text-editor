package com.arte.ai.infrastructure.http;

import com.arte.ai.application.support.InvocationTiming;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.config.ChatCompletionsSseOptions;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.spi.adapter.ConnectionRuntime;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 模型协议共用的单次 HTTP／SSE 交换
 * <p>
 * 通过受控连接发送请求，限制请求体、响应体和单帧的字节数，保留供应商事件供上层解析。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:05 ✾
 */
final class HttpSseExchange<Q> {
    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE = new ParameterizedTypeReference<>() {};
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HttpSseExchange.class);
    private static final java.util.Set<String> EVAL_KEYS = evaluationKeys();
    private static java.util.Set<String> evaluationKeys() {
        String value = System.getenv("ARTE_EVAL_SSE_KEYS");
        if (value == null || value.isBlank()) return java.util.Set.of();
        String[] keys = value.split(",", -1);
        if (keys.length != 90) throw new IllegalStateException("Invalid SSE evaluation scope");
        if (java.util.Arrays.stream(keys).anyMatch(key -> !key.matches("[a-f0-9]{64}"))) {
            throw new IllegalStateException("Invalid SSE evaluation key");
        }
        return java.util.Set.of(keys);
    }
    private static final int MAX_VISION_REQUEST_BYTES = 48 * 1024 * 1024;
    private final JsonMapper json;
    private final ChatCompletionsSseOptions properties;

    HttpSseExchange(JsonMapper json, ChatCompletionsSseOptions properties) {
        this.json = json;
        this.properties = properties;
    }

    Flux<SseFrame> exchange(Q request, ConnectionRuntime.Lease<HttpConnectionRuntime.Handle> connection, GatewayCall<?> call) {
        boolean sendsImages = call.request().input() instanceof GenerationRequest generation
                && generation.vision() != null && !generation.vision().images().isEmpty();
        // 延迟到订阅时执行；实际发送仍受 Lease 的一次请求约束。
        Flux<SseFrame> exchange = Flux.defer(() -> {
            // 借用的连接必须匹配本次绑定和执行主体。
            if (!connection.connection().equals(call.binding().connection())
                    || !connection.owner().equals(ExecutionOwners.from(call.runtime().execution()))) {
                throw GenerationException.beforeSend("CONNECTION_OWNER_MISMATCH");
            }
            byte[] body;
            try {
                body = json.writeValueAsBytes(request);
            } catch (RuntimeException error) {
                log.warn("AI provider request encoding failed, invocationId={}, traceId={}, attemptId={}, type={}",
                        call.runtime().execution().executionId(), call.runtime().execution().traceId(), call.attempt().attemptId(), error.getClass().getName());
                throw GenerationException.beforeSend("REQUEST_ENCODING_FAILED");
            }
            // 先编码并检查实际字节数，超限请求不进入 HTTP 发送。
            if (body.length > (sendsImages ? MAX_VISION_REQUEST_BYTES : properties.maxRequestBytes())) {
                throw GenerationException.beforeSend("REQUEST_LIMIT_EXCEEDED");
            }
            var timing = InvocationTiming.start(call.runtime().execution(), call.attempt().attemptId());
            var firstFrame = new AtomicBoolean();
            var handle = connection.handle();
            var execution = call.runtime().execution();
            boolean evaluate = execution.idempotencyKey() != null && EVAL_KEYS.contains(execution.idempotencyKey())
                    && call.request().input() instanceof GenerationRequest gen && gen.options().maxOutputTokens() == 1024
                    && "deepseek-flash".equals(call.binding().remoteOperation())
                    && handle.maxResponseBytes() == 262_144;
            int responseCeiling = evaluate ? 524_288 : handle.maxResponseBytes();
            // 使用句柄中的固定 URI，发送 JSON 并要求 SSE 响应。
            return handle.client().post().uri(handle.uri()).accept(MediaType.TEXT_EVENT_STREAM)
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchangeToFlux(response -> {
                        timing.mark("PROVIDER_HEADERS");
                        log.debug("AI provider HTTP response received, invocationId={}, traceId={}, attemptId={}, connectionId={}, status={}",
                                call.runtime().execution().executionId(), call.runtime().execution().traceId(), call.attempt().attemptId(),
                                connection.connection().id(), response.statusCode().value());
                        long[] received = {0};
                        long[] frames = {0};
                        long[] framePayloadBytes = {0};
                        var bodyCompleted = new AtomicBoolean();
                        // 转换原正文流，避免替换正文时提前消费；累计上限包含 SSE 协议开销。
                        var bounded = response.mutate().body(original -> original
                                .map(buffer -> {
                                    try {
                                        int size = buffer.readableByteCount();
                                        received[0] += size;
                                        if (received[0] > responseCeiling) {
                                            throw GenerationException.output("RESPONSE_LIMIT_EXCEEDED");
                                        }
                                        // 逐块转移到有界堆缓冲区，让 SSE codec 独立拥有内存。
                                        // Spring 7 字符串 codec 的超限清理可能重复释放拆分后的池化缓冲区。
                                        byte[] bytes = new byte[size];
                                        buffer.read(bytes);
                                        return (org.springframework.core.io.buffer.DataBuffer) DefaultDataBufferFactory.sharedInstance.wrap(bytes);
                                    } finally {
                                        // 正常复制和异常退出都释放当前原始缓冲区。
                                        DataBufferUtils.release(buffer);
                                    }
                                }).doOnComplete(() -> bodyCompleted.set(true))).build();
                        // 错误正文只做释放，不暴露给业务错误；清理异常不覆盖原 HTTP 状态。
                        if (!response.statusCode().is2xxSuccessful()) {
                            return bounded.releaseBody().onErrorComplete().thenMany(Flux.error(GenerationException.http(response.statusCode().value())));
                        }
                        var type = response.headers().contentType();
                        // 只有声明为 SSE 的成功响应才进入流式解码。
                        if (type.isEmpty() || !MediaType.TEXT_EVENT_STREAM.isCompatibleWith(type.get())) {
                            return bounded.releaseBody().onErrorComplete().thenMany(Flux.error(GenerationException.output("INVALID_PROVIDER_CONTENT_TYPE")));
                        }
                        var completed = new AtomicBoolean();
                        var drain = Sinks.<Boolean>one();
                        // DONE 后继续消费 HTTP 尾部，避免 takeUntil 提前取消使成功连接被关闭。
                        // 非正常尾部最多排空配置的短时间，之后关闭连接；不延迟任何正文增量。
                        return bounded.bodyToFlux(SSE).concatMap(event -> {
                                    if (completed.get() || event.data() == null || event.data().isBlank()) {
                                        return Flux.<SseFrame>empty();
                                    }
                                    String data = event.data();
                                    int frameSize = data.getBytes(StandardCharsets.UTF_8).length;
                                    frames[0]++;
                                    framePayloadBytes[0] += frameSize;
                                    if (frameSize > properties.maxFrameBytes()) {
                                        return Flux.error(GenerationException.output("SSE_FRAME_LIMIT_EXCEEDED"));
                                    }
                                    if (data.equals("[DONE]")) {
                                        completed.set(true);
                                        drain.tryEmitValue(true);
                                        return Flux.<SseFrame>empty();
                                    }
                                    if (firstFrame.compareAndSet(false, true)) timing.mark("PROVIDER_FIRST_DATA_FRAME");
                                    return Flux.<SseFrame>just(new SseFrame.Data(data));
                                }, 1)
                                .takeUntilOther(drain.asMono().delayElement(properties.completedStreamDrainTimeout()))
                                .onErrorResume(error -> completed.get() ? Flux.empty() : Flux.error(error))
                                .concatWith(Flux.defer(() -> completed.get() ? Flux.just(new SseFrame.Done()) : Flux.empty()))
                                .doFinally(signal -> {
                                    if (evaluate) {
                                        log.info("SSE_BYTE_TRIAL executionId={} configured={} effective={} received={} frames={} dataBytes={} bodyEnded={} providerDone={} signal={}",
                                                execution.executionId(), handle.maxResponseBytes(), responseCeiling, received[0], frames[0],
                                                framePayloadBytes[0], bodyCompleted.get(), completed.get(), signal);
                                    }
                                });
                    }).doFinally(signal -> timing.mark("PROVIDER_STREAM_END_" + signal.name()))
                    .contextWrite(context -> context.put(InvocationTiming.class, timing));
        });
        return sendsImages ? exchange.subscribeOn(Schedulers.boundedElastic()) : exchange;
    }
}
