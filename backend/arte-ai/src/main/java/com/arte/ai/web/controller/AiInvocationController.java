package com.arte.ai.web.controller;

import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.api.execution.ExecutionEventService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.conversation.ConversationExecutionPolicy;
import com.arte.ai.application.execution.GenerationDispatcher;
import com.arte.ai.application.execution.InvocationBudgetStatusResolver;
import com.arte.ai.application.gateway.DefaultModelGateway;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.InvocationTiming;
import com.arte.ai.common.execution.ExecutionEvent;
import com.arte.ai.common.execution.LiveTextDelta;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.execution.ControlReceipt;
import com.arte.ai.pojo.execution.ExecutionControlRequest;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.request.InvocationRequests;
import com.arte.ai.web.response.*;
import com.arte.core.diagnostics.RequestObservation;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.security.RequestSessionAuthority;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.server.HttpServerResponse;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 查询执行状态、结果、耐久事件及 SSE 通知，受理耐久取消命令；TOOL 另复核当前工具资格
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 21:38 ✾
 **/
@RestController
@RequestMapping(value = "/ai/invocation", produces = MediaType.APPLICATION_JSON_VALUE)
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public class AiInvocationController {
    /**
     * SSE 使用独立的紧凑 UTF-8 JSON，避免全局 pretty-print／非 ASCII 转义放大每个小片段。
     */
    private static final tools.jackson.databind.json.JsonMapper SSE_JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    private final ExecutionControl executionControl;
    private final ExecutionEventService executionEventService;
    private final AiHttpContext httpContext;
    private final InvocationBudgetStatusResolver budgetStatus;
    private final ConversationExecutionPolicy conversationPolicy;
    private final Duration queryTimeout;
    private final Duration watchTimeout;

    public AiInvocationController(ExecutionControl executionControl, ExecutionEventService executionEventService,
                                     AiHttpContext httpContext, AiProperties properties, InvocationBudgetStatusResolver budgetStatus,
                                     ConversationExecutionPolicy conversationPolicy) {
        this.conversationPolicy = conversationPolicy;
        this.budgetStatus = budgetStatus;
        this.executionControl = executionControl;
        this.executionEventService = executionEventService;
        this.httpContext = httpContext;
        this.watchTimeout = properties.limits().maximumTimeout().compareTo(Duration.ofSeconds(60)) < 0
                ? properties.limits().maximumTimeout() : Duration.ofSeconds(60);
        this.queryTimeout = properties.limits().maximumTimeout().compareTo(Duration.ofSeconds(30)) < 0
                ? properties.limits().maximumTimeout() : Duration.ofSeconds(30);
    }

    /**
     * 受理耐久停止命令；回执不表示远端执行或费用已确认。
     *
     * <ol>
     *     <li>持久化停止请求；</li>
     *     <li>Worker 检测标记并取消模型流：{@link GenerationDispatcher.Session#run()}，模型流监听 {@link DefaultModelGateway#generate(GatewayCall) 并停止（stopSignal）}。</li>
     * </ol>
     */
    @PostMapping("/cancelInvocation")
    public Mono<ResponseEntity<ResultContext<ControlReceipt>>> cancelInvocation(Authentication authentication,
            @Valid @RequestBody InvocationRequests.Query request,
            @RequestHeader("Idempotency-Key") String key, Locale locale) {
        ContractChecks.id(key, "Idempotency-Key");
        return httpContext.create(authentication, request.scope(), Set.of(AdmissionAuthorization.INVOKE), queryTimeout, null, key)
                .flatMap(context -> executionControl.request(new ExecutionControlRequest(
                        context.executionId(), request.invocationId(), key, ControlReceipt.Command.CANCEL), context))
                .map(receipt -> ResponseEntity.status(receipt.outcome() == ControlReceipt.Outcome.ACCEPTED ? 202 : 200)
                        .body(ResultContext.success(receipt, ResultCodeEnum.SUCCESS, locale)));
    }

    @PostMapping("/getInvocationStatus")
    public Mono<ResultContext<InvocationStatusResponse>> getInvocationStatus(Authentication authentication,
            @Valid @RequestBody InvocationRequests.Query request, Locale locale) {
        return httpContext.read(authentication, request.scope(), Set.of(AdmissionAuthorization.READ), queryTimeout, false,
                context -> executionControl.status(request.invocationId(), context)
                        .flatMap(invocation -> Mono.zip(budgetStatus.resolve(invocation), conversationPolicy.blocksConversation(invocation))
                                .map(facts -> ResultContext.success(InvocationStatusResponse.from(invocation, facts.getT1(), facts.getT2()), ResultCodeEnum.SUCCESS, locale))));
    }

    public record SnapshotResponse(String invocationId, InvocationStatusResponse status,
                                   InvocationResultResponse result, String storedResultId, boolean missing) {
        public static SnapshotResponse from(ExecutionEventService.InvocationSnapshot snapshot, boolean blocksConversation) {
            var invocation = snapshot.invocation();
            var id = snapshot.invocationId();
            if (invocation == null) return new SnapshotResponse(id, null, null, null, true);
            var status = InvocationStatusResponse.from(invocation, snapshot.budgetState(), blocksConversation);
            var result = snapshot.result();
            return result == null ? new SnapshotResponse(id, status, null, null, false)
                    : new SnapshotResponse(id, status, InvocationResultResponse.from(id, result), invocation.result().resultId(), false);
        }
    }

    @PostMapping("/getInvocationSnapshots")
    public Mono<ResultContext<java.util.List<SnapshotResponse>>> getInvocationSnapshots(Authentication authentication,
            @Valid @RequestBody InvocationRequests.Batch request, Locale locale) {
        return httpContext.read(authentication, request.scope(), Set.of(AdmissionAuthorization.READ), queryTimeout, false,
                        context -> executionEventService.snapshots(request.invocationIds(), request.knownResultVersions() == null ? java.util.Map.of() : request.knownResultVersions(), context)
                                .flatMap(values -> Flux.fromIterable(values).concatMap(value -> {
                                    if (value.invocation() == null)
                                        return Mono.just(SnapshotResponse.from(value, false));
                                    return conversationPolicy.blocksConversation(value.invocation()).map(blocks -> SnapshotResponse.from(value, blocks));
                                }).collectList()))
                .map(projections -> ResultContext.success(projections, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getInvocationResult")
    public Mono<ResultContext<InvocationResultResponse>> getInvocationResult(Authentication authentication,
            @Valid @RequestBody InvocationRequests.Query request, Locale locale) {
        return httpContext.read(authentication, request.scope(), Set.of(AdmissionAuthorization.READ), queryTimeout, false,
                        context -> executionEventService.result(request.invocationId(), context))
                .map(result -> ResultContext.success(InvocationResultResponse.from(request.invocationId(), result),
                        ResultCodeEnum.SUCCESS, locale));
    }

    /**
     * 单页读取已持久化事件；不是 SSE watch，不派发或重新执行调用。
     */
    @PostMapping("/invocationEvent")
    public Mono<ResultContext<InvocationEventsResponse>> invocationEvent(Authentication authentication,
            @Valid @RequestBody InvocationRequests.Replay request, Locale locale) {
        return httpContext.read(authentication, request.scope(), Set.of(AdmissionAuthorization.READ), queryTimeout, false,
                        context -> executionEventService.replay(
                                new ExecutionEvent.Cursor(request.invocationId(), request.afterSequence()), request.limit(), context))
                .map(outcome -> {
                    if (!outcome.successful()) {
                        throw AdmissionException.fromStoreRejection(outcome.code());
                    }
                    return ResultContext.success(InvocationEventsResponse.from(request.invocationId(), outcome.value()),
                            ResultCodeEnum.SUCCESS, locale);
                });
    }

    /**
     * 通过 POST/fetch 和现有 Bearer Token 建立 SSE 订阅，从排他游标补读历史并接收新事件。
     * 建连前验证读取权限、调用归属及游标，失败返回 HTTP 错误；建连后异常转换为 error 帧。
     * <p>
     * OUTPUT 附带已落库文本；text-delta 是不等待落库的实时预览，使用文字偏移去重，不推进耐久游标。
     * 终态结果、历史和预算通过 HTTP 查询；预览本身不证明成功或已保存。
     * 先发送 connected 注释，再合并事件与每 15 秒一次的心跳；事件流结束时停止心跳。
     * 连接期限取 60 秒与配置最大期限的较小值，不延长模型调用；心跳不查数据库。
     *
     * @param request 租户、工作空间、调用 ID 及最后已处理的事件序号
     * @return SSE 响应；事件重放、重新授权及结束判断由执行事件服务负责
     */
    @PostMapping(value = "/watchInvocation", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<ResponseEntity<Flux<ServerSentEvent<Object>>>> watchInvocation(Authentication authentication,
            @Valid @RequestBody InvocationRequests.Watch request, ServerWebExchange exchange) {
        long started = System.nanoTime();
        // 排他游标：仅接收大于 afterSequence 的事件，支持断线续读。
        var cursor = new ExecutionEvent.Cursor(request.invocationId(), request.afterSequence());
        // 创建本次观看的 READ 上下文，期限独立于模型执行。
        return httpContext.read(authentication, request.scope(), Set.of(AdmissionAuthorization.READ), watchTimeout, false, executionContext ->
                // 预读一条检查归属及游标，不推进游标；此处失败仍可返回 HTTP 错误。
                executionEventService.prepareWatch(cursor, executionContext).map(prepared -> {
                    var preflight = prepared.validation();
                    if (!preflight.successful()) {
                        throw AdmissionException.fromStoreRejection(preflight.code());
                    }
                    var timing = new InvocationTiming(request.invocationId(), executionContext.traceId(), null, started);
                    timing.mark("SSE_READY");
                    var firstText = new AtomicBoolean();
                    var firstPreview = new AtomicBoolean();
                    // 仅用于在事件流结束时停止心跳。
                    var done = Sinks.<Void>one();
                    Flux<ServerSentEvent<Object>> updates = prepared.updates()
                            .map(signal -> {
                                if (signal instanceof ExecutionEventService.WatchSignal.Text preview) {
                                    var delta = preview.value();
                                    if (firstPreview.compareAndSet(false, true))
                                        timing.mark("SSE_FIRST_LIVE_TEXT_ENQUEUED");
                                    return ServerSentEvent.<Object>builder(delta.sseData())
                                            .event(LiveTextDelta.SSE_EVENT).build();
                                }
                                var event = ((ExecutionEventService.WatchSignal.Event) signal).value();
                                var notification = InvocationNotification.from(event);
                                if (notification.get("text") instanceof String text && !text.isEmpty() && firstText.compareAndSet(false, true))
                                    timing.mark("SSE_FIRST_TEXT_ENQUEUED", started, event.sequence());
                                timing.batch("SSE_EVENT_ENQUEUED", started, event.sequence());
                                return ServerSentEvent.<Object>builder(SSE_JSON.writeValueAsString(notification)).event("invocation")
                                        .id(Long.toString(event.sequence())).build();
                            })
                            .onErrorResume(error -> Flux.just(streamError(error)))
                            .concatWith(Flux.defer(() -> {
                                done.tryEmitEmpty();
                                return Flux.empty();
                            }));
                    var heartbeat = Flux.interval(Duration.ofSeconds(15))
                            .map(ignored -> ServerSentEvent.builder().comment("heartbeat").build()).takeUntilOther(done.asMono());
                    // 先发送连接标记，再合并事件和心跳；每个来源预取 1 条。
                    var stream = Flux.concat(Flux.just(ServerSentEvent.builder().comment("connected").build()),
                                    Flux.merge(1, updates, heartbeat))
                            .onErrorResume(error -> Flux.just(streamError(error)))
                            .doFinally(signal -> timing.mark("SSE_END_" + signal.name()));
                    closeSlowWatchAtDeadline(exchange.getResponse(), started);
                    // 返回流式响应，禁止缓存，并请求代理关闭响应缓冲。
                    return ResponseEntity.ok().contentType(new MediaType("text", "event-stream", java.nio.charset.StandardCharsets.UTF_8))
                            .header("Cache-Control", "no-cache, no-transform").header("X-Accel-Buffering", "no")
                            .header("X-Arte-Event-Reconciliation", "v1")
                            .body(RequestObservation.observe(stream));
                }));
    }

    @PostMapping("/getInvocationThinking")
    public Mono<ResponseEntity<ResultContext<ExecutionEventService.ThinkingView>>> getInvocationThinking(Authentication authentication,
                                                                                                         @Valid @RequestBody InvocationRequests.Query request, Locale locale) {
        return httpContext.read(authentication, request.scope(), Set.of(AdmissionAuthorization.READ), queryTimeout, false,
                        context -> executionEventService.thinking(request.invocationId(), context))
                .map(value -> ResponseEntity.ok().header("Cache-Control", "no-store")
                        .body(ResultContext.success(value, ResultCodeEnum.SUCCESS, locale)));
    }

    @PostMapping(value = "/watchInvocationThinking", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<ResponseEntity<Flux<ServerSentEvent<Object>>>> watchInvocationThinking(Authentication authentication,
                                                                                       @Valid @RequestBody InvocationRequests.Query request, ServerWebExchange exchange) {
        long started = System.nanoTime();
        return httpContext.read(authentication, request.scope(), Set.of(AdmissionAuthorization.READ), watchTimeout, false,
                context -> executionEventService.thinking(request.invocationId(), context).map(initial -> {
                    var projection = new ThinkingNotification();
                    var updates = Flux.interval(Duration.ofMillis(500)).onBackpressureLatest()
                            .concatMap(tick -> RequestSessionAuthority.recheck()
                                    .then(Mono.defer(() -> executionEventService.thinking(request.invocationId(), context))), 1);
                    var done = Sinks.<Void>one();
                    var frames = Flux.concat(RequestSessionAuthority.recheck().thenReturn(initial), updates)
                            .takeUntil(value -> value.terminal() || value.state() == ExecutionEventService.ThinkingState.DISABLED)
                            .concatMapIterable(projection::frames, 1)
                            .map(frame -> ServerSentEvent.<Object>builder(SSE_JSON.writeValueAsString(frame.data())).event(frame.event()).build())
                            .onErrorResume(error -> Flux.just(streamError(error)))
                            .doOnComplete(done::tryEmitEmpty);
                    var heartbeat = Flux.interval(Duration.ofSeconds(15)).onBackpressureDrop()
                            .map(tick -> ServerSentEvent.<Object>builder().comment("heartbeat").build())
                            .takeUntilOther(done.asMono());
                    var stream = Flux.merge(1, frames, heartbeat)
                            .take(Duration.ofNanos(Math.max(0, watchTimeout.toNanos() - (System.nanoTime() - started))));
                    closeSlowWatchAtDeadline(exchange.getResponse(), started);
                    return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                            .header("Cache-Control", "no-store, no-transform").header("X-Accel-Buffering", "no")
                            .body(RequestObservation.observe(stream));
                }));
    }

    private void closeSlowWatchAtDeadline(ServerHttpResponse response, long started) {
        Object nativeResponse;
        try {
            nativeResponse = ServerHttpResponseDecorator.getNativeResponse(response);
        } catch (IllegalStateException unavailable) {
            // WebFlux 的模拟响应没有网络传输层。
            return;
        }
        if (nativeResponse instanceof HttpServerResponse transport) {
            response.beforeCommit(() -> Mono.fromRunnable(() -> transport.withConnection(connection -> {
                long remaining = Math.max(0, watchTimeout.toNanos() - (System.nanoTime() - started));
                // 事件流结束后，Netty 仍可能等待已排队的字节写出。
                var deadline = connection.channel().eventLoop().schedule(connection::dispose, remaining, TimeUnit.NANOSECONDS);
                connection.onTerminate().doFinally(signal -> deadline.cancel(false)).subscribe();
            })));
        }
    }

    private ServerSentEvent<Object> streamError(Throwable error) {
        int status = error instanceof AuthenticationException ? 401 : error instanceof AccessDeniedException ? 403
                : error instanceof AdmissionException rejected && rejected.getResultCode() == ResultCodeEnum.AI_CURSOR_EXPIRED ? 410 : 503;
        String code = error instanceof AdmissionException rejected ? rejected.getResultCode().getCode() : "SSE_UNAVAILABLE";
        return ServerSentEvent.<Object>builder(Map.of("httpStatus", status, "code", code)).event("error").build();
    }

}
