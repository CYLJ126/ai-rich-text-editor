package com.arte.app.diagnostics;

import com.arte.core.diagnostics.RequestObservation;
import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Publisher;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * 观测 WebFlux 下 AI HTTP 响应写入与连接终止。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/22 07:52 ✾
 */
@Slf4j
public final class AiHttpObservationWebFilter implements WebFilter, Ordered {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var request = exchange.getRequest();
        String path = request.getPath().pathWithinApplication().value();
        if (!path.startsWith("/ai/") && !path.startsWith("/article/ai/") && !path.startsWith("/article/folders/")
                && !path.equals("/article/articles/folderPath") && !path.equals("/article/articles/position")
                && !path.equals("/resource/access/batchCheckResourceAccess")) return chain.filter(exchange);
        var response = exchange.getResponse();
        var metric = new RequestObservation(request.getMethod().name(), path, request.getHeaders().getFirst("X-Arte-Measurement-Id"));
        response.getHeaders().set("X-Arte-Trace-Id", metric.traceId);
        response.beforeCommit(() -> Mono.fromRunnable(metric::committed));
        var observed = new ServerHttpResponseDecorator(response) {
            @Override
            public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
                return super.writeWith(observe(body));
            }

            @Override
            public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> body) {
                return super.writeAndFlushWith(Flux.from(body).map(this::observe));
            }

            private Flux<? extends DataBuffer> observe(Publisher<? extends DataBuffer> body) {
                return Flux.from(body).doOnNext(buffer -> metric.wrote(buffer.readableByteCount()));
            }
        };
        return metric.inContext(Mono.defer(() -> chain.filter(exchange.mutate().response(observed).build())))
                .doFinally(signal -> {
                    var status = response.getStatusCode();
                    int code = status == null ? (signal == reactor.core.publisher.SignalType.ON_ERROR ? 500 : HttpStatus.OK.value()) : status.value();
                    var values = metric.finish(code);
                    if (values != null) log.info("AI_HTTP_METRICS {}", JSON.writeValueAsString(values));
                });
    }
}
