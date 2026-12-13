package com.arte.ai.application.gateway;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.control.CapabilityCatalog;
import com.arte.ai.api.control.ConnectionManager;
import com.arte.ai.application.control.ModelControlService;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.context.ExecutionRuntimeContext;
import com.arte.ai.infrastructure.http.ChatCompletionsSseProtocolAdapter;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.infrastructure.http.HttpConnectionRuntime;
import com.arte.ai.infrastructure.http.OpenAiResponsesProtocolAdapter;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.*;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.pojo.execution.Usage;
import com.arte.ai.pojo.generation.*;
import com.arte.ai.pojo.thinking.ThinkingContracts;
import com.arte.ai.pojo.tool.ToolSetSnapshot;
import com.arte.ai.spi.adapter.GenerationRoute;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.persistence.ProviderContinuationStore;
import com.arte.ai.spi.vision.ChatImages;
import com.arte.ai.spi.auth.OutboundInvocationAuthority;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 单次模型网关，复用控制面及适配端口；不重试、不推进 Invocation、Run 或预算，不执行业务工具。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 14:01 ✾
 */
public final class DefaultModelGateway implements ModelGateway {

    private record PreparedConnection(ConnectionManager manager, GatewayCall<?> call, ConnectionDefinition definition) {
    }

    /** 校验网关为本次借用安装的精确连接，后续 HTTP 外发仍独立授权。 */
    public static boolean connectionPreparedForBorrow(ContextView values, ConnectionManager manager,
                                                       ExecutionRuntimeContext runtime, ConnectionDefinition definition) {
        var prepared = values.<PreparedConnection>getOrDefault(PreparedConnection.class, null);
        return prepared != null && prepared.manager() == manager && prepared.call().runtime() == runtime
                && values.getOrDefault(GatewayCall.class, null) == prepared.call()
                && prepared.definition().equals(definition);
    }

    private final CapabilityCatalog capabilities;
    private final BindingManager bindings;
    private final ConnectionManager connections;
    private final Map<ModelRouteKey, GenerationRoute<?, ?, ?>> routes;
    private final Clock clock;
    private final Supplier<ProviderContinuationStore> continuationStore;
    private Supplier<ChatImages> images = () -> null;

    public DefaultModelGateway images(Supplier<ChatImages> images) {
        this.images = images;
        return this;
    }

    public DefaultModelGateway(CapabilityCatalog capabilities, BindingManager bindings, ConnectionManager connections,
                               List<GenerationRoute<?, ?, ?>> registrations, Clock clock) {
        this(capabilities, bindings, connections, registrations, clock, () -> null);
    }

    public DefaultModelGateway(CapabilityCatalog capabilities, BindingManager bindings, ConnectionManager connections,
                               List<GenerationRoute<?, ?, ?>> registrations, Clock clock,
                               Supplier<ProviderContinuationStore> continuationStore) {
        this.capabilities = capabilities;
        this.bindings = bindings;
        this.connections = connections;
        var entries = new LinkedHashMap<ModelRouteKey, GenerationRoute<?, ?, ?>>();
        for (var registration : registrations) {
            var key = registration.key();
            if (entries.putIfAbsent(key, registration) != null) {
                throw new IllegalArgumentException("Duplicate model route: " + key);
            }
        }
        this.routes = Map.copyOf(entries);
        this.clock = clock;
        this.continuationStore = continuationStore;
    }

    @Override
    public List<ModelRouteKey> routes() {
        return routes.keySet().stream().sorted(Comparator.comparing(ModelRouteKey::providerId)
                .thenComparing(key -> key.protocol().id()).thenComparing(key -> key.protocol().version())).toList();
    }

    private GenerationRoute<?, ?, ?> route(ResolvedBinding binding, ConnectionDefinition connection) {
        if (!(binding.target() instanceof ExecutionTarget.Remote remote) || !remote.connection().equals(connection.definition())
                || connection.state() != ConnectionDefinition.State.ENABLED) return null;
        return routes.get(ModelRouteKey.forConnection(connection, binding.capability().kind()));
    }

    private GenerationRoute<?, ?, ?> textRoute(ResolvedBinding binding, ConnectionDefinition connection) {
        var route = route(binding, connection);
        var capability = binding.capability();
        return route != null && route.provider().supportsBinding(binding, connection)
                && capability.availability() == CapabilityDescriptor.Availability.EXECUTABLE
                && capability.features().contains(CapabilityDescriptor.Feature.TEXT_INPUT)
                && capability.features().contains(CapabilityDescriptor.Feature.STREAMING) ? route : null;
    }

    @Override
    public boolean supportsTextChat(ResolvedBinding binding, ConnectionDefinition connection) {
        return textRoute(binding, connection) != null;
    }

    @Override
    public boolean supportsImageChat(ResolvedBinding binding, ConnectionDefinition connection) {
        ChatImages access = images.get();
        return access != null && access.enabled() && supportsTextChat(binding, connection)
                && binding.capability().features().contains(CapabilityDescriptor.Feature.IMAGE_INPUT)
                && VisionInput.supportsModel(connection.providerId(), binding.remoteOperation());
    }

    @Override
    public ThinkingContracts.Capability thinking(ResolvedBinding binding, ConnectionDefinition connection) {
        var route = textRoute(binding, connection);
        return route != null && binding.capability().features().contains(CapabilityDescriptor.Feature.THINKING)
                ? route.provider().thinking(binding) : null;
    }

    @Override
    public boolean supportsThinking(ResolvedBinding binding, ConnectionDefinition connection, GenerationOptions options, boolean usesTools) {
        var route = textRoute(binding, connection);
        return route != null && binding.capability().features().contains(CapabilityDescriptor.Feature.THINKING)
                && route.provider().supportsThinking(binding, options, usesTools);
    }

    @Override
    public boolean supportsToolChat(ResolvedBinding binding, ConnectionDefinition connection) {
        var route = textRoute(binding, connection);
        return route != null
                && binding.capability().features().contains(CapabilityDescriptor.Feature.TOOL_CALLS)
                && route.provider().supportsToolChat(binding.capability());
    }

    @Override
    public boolean supportsThinkingToolChat(ResolvedBinding binding, ConnectionDefinition connection, GenerationOptions options) {
        var route = textRoute(binding, connection);
        return route != null && "deepseek".equals(route.key().providerId())
                && options.thinkingEffort() != null && supportsToolChat(binding, connection)
                && route.provider().supportsContinuation(binding) && route.provider().supportsThinking(binding, options, false)
                && continuationStore.get() != null;
    }

    @Override
    public Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call) {
        return generate(call, null);
    }

    @Override
    public Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        return generate(call, tools, List.of());
    }

    @Override
    public Flux<GenerationSignal> generateWithSourceCheck(GatewayCall<GenerationRequest> call, Mono<Void> sourceCheck) {
        return generate(call, null, List.of(), sourceCheck);
    }

    @Override
    public Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools,
                                           List<ProviderContinuationRef> continuations) {
        return generate(call, tools, continuations, Mono.empty());
    }

    private Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools,
                                           List<ProviderContinuationRef> continuations, Mono<Void> sourceCheck) {
        var fixedContinuations = List.copyOf(continuations);
        return Flux.defer(() -> Mono.firstWithSignal(stopSignal(call).cast(ConnectionDefinition.class), resolve(call))
                .materialize().flatMapMany(resolution -> {
                    if (!resolution.isOnNext()) return Flux.just(failure(call, resolution.getThrowable()));
                    var connection = resolution.get();
                    var route = route(call.binding(), connection);
                    if (route == null)
                        return Flux.just(failure(call, GenerationException.beforeSend("PROVIDER_PROTOCOL_NOT_SUPPORTED")));
                    if (!supportsTextChat(call.binding(), connection)
                            || tools != null && !supportsToolChat(call.binding(), connection)) {
                        return Flux.just(failure(call, GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE")));
                    }
                    var options = call.request().input().options();
                    boolean combined = options.thinkingEffort() != null && tools != null;
                    if (options.thinkingEffort() != null && !supportsThinking(call.binding(), connection, options,
                            !combined && !call.request().input().tools().isEmpty())) {
                        return Flux.just(failure(call, GenerationException.beforeSend("UNSUPPORTED_THINKING_CONFIGURATION")));
                    }
                    if (!fixedContinuations.isEmpty() && (!combined
                            || fixedContinuations.stream().anyMatch(ref -> !ref.route().equals(route.key())))) {
                        return Flux.just(failure(call, GenerationException.beforeSend("PROVIDER_CONTINUATION_MISMATCH")));
                    }
                    if (!combined) {
                        var beforeExchange = checksSourceEgress(route) ? Mono.<Void>empty() : sourceCheck;
                        return beforeExchange.thenMany(Flux.defer(() -> exchange(call, tools, Mono.just(List.of()), connection, route)));
                    }
                    if (call.runtime().execution().parentExecutionId() == null || call.request().input().action() != null
                            || !route.provider().supportsContinuation(call.binding())) {
                        return Flux.just(failure(call, GenerationException.beforeSend("PROVIDER_CONTINUATION_NOT_SUPPORTED")));
                    }
                    var store = continuationStore.get();
                    if (store == null)
                        return Flux.just(failure(call, GenerationException.beforeSend("PROVIDER_CONTINUATION_STORAGE_UNAVAILABLE")));
                    var materials = store.load(ProviderContinuationStore.Scope.from(call, connection), fixedContinuations)
                            .switchIfEmpty(Mono.error(GenerationException.beforeSend("PROVIDER_CONTINUATION_MISSING")))
                            .onErrorMap(error -> error instanceof GenerationException ? error
                                    : GenerationException.beforeSend("PROVIDER_CONTINUATION_STORAGE_UNAVAILABLE"));
                    return exchange(call, tools, materials, connection, route);
                }));
    }

    private static boolean checksSourceEgress(GenerationRoute<?, ?, ?> route) {
        return route.runtime() instanceof HttpConnectionRuntime http && http.checksModelSourceEgress()
                && (route.protocol() instanceof ChatCompletionsSseProtocolAdapter<?> || route.protocol() instanceof OpenAiResponsesProtocolAdapter);
    }

    private Mono<ConnectionDefinition> resolve(GatewayCall<GenerationRequest> call) {
        return Mono.defer(() -> {
                    var request = call.request();
                    var current = call.runtime().execution();
                    Function<ResolvedBinding, Mono<ConnectionDefinition>> requireConnection = binding -> binding.equals(call.binding())
                            ? connections.resolve(binding.connection(), current)
                            : Mono.error(GenerationException.beforeSend("BINDING_CONFIGURATION_CHANGED"));
                    if (request.context().equals(current)) {
                        return ModelControlService.withValidatedBinding(capabilities, bindings, request, requireConnection);
                    }
                    return capabilities.validate(request).then(Mono.defer(() -> bindings.resolve(request.binding(), request.capability(), current)))
                            .flatMap(requireConnection);
                })
                .switchIfEmpty(Mono.error(GenerationException.beforeSend("GENERATION_PREFLIGHT_REJECTED")));
    }

    private static GenerationSignal.Failure failure(GatewayCall<GenerationRequest> call, Throwable cause) {
        String trace = call.request().context().traceId();
        var error = switch (cause) {
            case GenerationException known -> known.error(trace);
            case AccessDeniedException denied ->
                    new ExecutionError("AUTHORIZATION_DENIED", ExecutionError.Phase.AUTHORIZATION,
                            false, ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, trace);
            case TimeoutException timeout -> GenerationException.beforeSend("INVOCATION_TIMED_OUT").error(trace);
            case CancellationException cancelled -> GenerationException.beforeSend("INVOCATION_CANCELLED").error(trace);
            case null, default -> GenerationException.beforeSend("GENERATION_PREFLIGHT_REJECTED").error(trace);
        };
        return new GenerationSignal.Failure(error, Usage.unknown(), null);
    }

    private <Q, S, H> Flux<GenerationSignal> exchange(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools,
                                                      Mono<List<ProviderContinuationMaterial>> continuations, ConnectionDefinition connection,
                                                      GenerationRoute<Q, S, H> route) {
        return Flux.deferContextual(gatewayContext -> {
            var interruption = new AtomicReference<Throwable>();
            // takeUntilOther 的 other.onError 不保证取消主流。将停止原因转换为值，
            // 先触发主流取消／usingWhen 清理，再把原原因交给 Provider 聚合失败事实。
            var stop = stopSignal(call).onErrorResume(error -> {
                interruption.set(error);
                return Mono.just(Boolean.TRUE);
            });
            var runtime = route.runtime();
            var snapshot = gatewayContext.<ContextSnapshot>getOrDefault(ContextSnapshot.class, null);
            var input = call.request().input();
            boolean reuseConnection = runtime instanceof HttpConnectionRuntime && tools == null && snapshot != null
                    && !snapshot.hasSystemMessage() && snapshot.sources().isEmpty() && input.sources().isEmpty()
                    && input.action() == null && input.vision() == null && input.tools().isEmpty()
                    && call.runtime().execution().parentExecutionId() == null
                    && call.request().context().equals(call.runtime().execution());
            var frames = continuations.flatMapMany(materials -> {
                VisionInput vision = call.request().input().vision();
                ChatImages access = vision == null ? null : images.get();
                Mono<Q> mapped;
                if (vision == null) {
                    mapped = Mono.fromSupplier(() -> route.provider().mapRequest(call, tools, materials));
                } else {
                    if (access == null || tools != null || !materials.isEmpty()
                            || !vision.images().isEmpty() && !supportsImageChat(call.binding(), connection)) {
                        return Flux.error(GenerationException.beforeSend("IMAGE_CONTENT_UNAVAILABLE"));
                    }
                    mapped = access.payload(call.runtime().execution(), vision)
                            .onErrorMap(error -> GenerationException.beforeSend("IMAGE_CONTENT_UNAVAILABLE"))
                            .map(payload -> payload.isEmpty() ? route.provider().mapRequest(call)
                                    : route.provider().mapVisionRequest(call, payload));
                }
                Mono<Void> visionAuthority = vision == null ? Mono.empty() : Mono.defer(() -> access.authorize(call.runtime().execution(), vision))
                        .onErrorMap(error -> GenerationException.beforeSend("IMAGE_CONTENT_UNAVAILABLE"));
                return mapped.flatMapMany(request -> {
                    var acquire = runtime.acquire(connection, call.runtime());
                    if (reuseConnection) {
                        acquire = acquire.contextWrite(scope -> scope.put(PreparedConnection.class,
                                new PreparedConnection(connections, call, connection)));
                    }
                    return Flux.usingWhen(acquire,
                                lease -> {
                                    if (vision == null) {
                                        return route.protocol().exchange(request, lease, call);
                                    }
                                    return visionAuthority
                                            .thenMany(Flux.defer(() -> route.protocol().exchange(request, lease, call)));
                                }, runtime::release,
                                (lease, error) -> runtime.release(lease), runtime::release)
                        .contextWrite(values -> {
                            var withCall = values.put(GatewayCall.class, call);
                            if (tools != null) {
                                withCall = withCall.put(ToolSetSnapshot.class, tools);
                            }
                            return vision == null ? withCall : OutboundInvocationAuthority.bind(withCall, visionAuthority);
                        });
                });
            }).takeUntilOther(stop).concatWith(Flux.defer(() -> interruption.get() == null
                    ? Flux.empty() : Flux.error(interruption.get())));
            return route.provider().mapStream(frames, call, tools);
        });
    }

    /**
     * 绝对期限不会因持续收到增量而重置；本地取消只终止当前交互，不伪造耐久取消完成。
     */
    private Mono<Object> stopSignal(GatewayCall<GenerationRequest> call) {
        var remaining = Duration.between(clock.instant(), call.runtime().execution().deadline());
        if (remaining.isZero() || remaining.isNegative()) {
            return Mono.error(new TimeoutException("Invocation deadline exceeded"));
        }
        Mono<Object> deadline = Mono.delay(remaining).flatMap(ignored -> Mono.error(new TimeoutException("Invocation deadline exceeded")));
        Mono<Object> cancelled = call.runtime().cancellation().signal().flatMap(ignored -> Mono.error(new CancellationException("Invocation cancelled")));
        return Mono.firstWithSignal(deadline, cancelled);
    }
}
