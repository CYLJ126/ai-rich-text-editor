package com.arte.ai.admission;

import com.arte.ai.api.control.ConnectionManager;
import com.arte.ai.application.gateway.DefaultModelGateway;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.context.ExecutionContextFactory;
import com.arte.ai.context.ExecutionContextRequest;
import com.arte.ai.context.ExecutionRuntimeContext;
import com.arte.ai.infrastructure.control.ControlDefinitionChecks;
import com.arte.ai.infrastructure.http.*;
import com.arte.ai.infrastructure.provider.deepseek.DeepSeekGenerationProviderAdapter;
import com.arte.ai.infrastructure.provider.deepseek.DeepSeekWire;
import com.arte.ai.infrastructure.provider.openai.OpenAiResponsesProviderAdapter;
import com.arte.ai.infrastructure.provider.qwen.QwenGenerationProviderAdapter;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.*;
import com.arte.ai.pojo.tool.ToolBindingResolution;
import com.arte.ai.pojo.tool.ToolSetSnapshot;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.adapter.ConnectionRuntime;
import com.arte.ai.spi.adapter.GenerationRoute;
import com.arte.ai.spi.credential.ConnectionCredentialResolver;
import com.arte.ai.spi.persistence.ProviderContinuationStore;
import com.arte.ai.testing.TestAiConfiguration;
import com.arte.ai.testing.TestAuthorizationResolver;
import com.arte.ai.testing.TestControlCatalog;
import com.arte.core.pojo.reference.ArtifactRef;
import com.arte.core.pojo.value.StructuredValue;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真正走本地 HTTP／Spring SSE codec／池化连接；不访问数据库或真实供应商。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 14:01 ✾
 */
public class GenerationGatewayTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    @Test
    void mapsPureImageAndMixedMessagesForEveryVisionProvider() throws Exception {
        try (Rig rig = new Rig()) {
            GatewayCall<GenerationRequest> base = rig.call();
            JsonMapper json = GenerationJson.mapper(65536);
            ArtifactRef image = new ArtifactRef("original", "1", "image/png", "a".repeat(64), 4);
            ArtifactRef derivative = new ArtifactRef("derived", "1", "image/png", "b".repeat(64), 4);
            String data = "data:image/png;base64,dGVzdA==";
            for (String model : List.of("deepseek-flash", "qwen4-max", OpenAiResponsesProviderAdapter.MODEL)) {
                CapabilityDescriptor capability = new CapabilityDescriptor(base.request().capability(),
                        CapabilityDescriptor.Kind.GENERATION, ControlDefinitionChecks.INPUT_SCHEMA,
                        ControlDefinitionChecks.OUTPUT_SCHEMA, Set.of(CapabilityDescriptor.Feature.TEXT_INPUT,
                        CapabilityDescriptor.Feature.IMAGE_INPUT, CapabilityDescriptor.Feature.STREAMING),
                        CapabilityDescriptor.SideEffect.READ_ONLY, CapabilityDescriptor.Availability.EXECUTABLE);
                ResolvedBinding binding = new ResolvedBinding(base.binding().definition(), capability, base.binding().connection(),
                        model, base.binding().contextWindowTokens(), base.binding().rate());
                for (boolean pure : List.of(true, false)) {
                    ChatMessage.Artifact part = new ChatMessage.Artifact(ChatMessage.Modality.IMAGE, image);
                    ChatMessage user = new ChatMessage("user", ChatMessage.Role.USER,
                            pure ? List.of(part) : List.of(part, new ChatMessage.Text("描述图片")), List.of(), null);
                    GenerationRequest input = new GenerationRequest(List.of(user),
                            new GenerationOptions(256, null, null, List.of()), List.of(), new GenerationRequest.TextOutput(),
                            List.of(), null, new VisionInput("conversation", List.of(new VisionInput.Image(image, derivative)),
                            List.of(image), VisionInput.maximumImageTokens(model)));
                    InvocationRequest<GenerationRequest> request = new InvocationRequest<>(capability.definition(),
                            binding.definition(), capability.kind(), input, base.request().options(), base.request().context());
                    GatewayCall<GenerationRequest> call = new GatewayCall<>(request, binding, base.attempt(), base.runtime());
                    Object payload = switch (model) {
                        case "deepseek-flash" ->
                                new DeepSeekGenerationProviderAdapter(json).mapVisionRequest(call, Map.of(image, data));
                        case "qwen4-max" ->
                                new QwenGenerationProviderAdapter(json).mapVisionRequest(call, Map.of(image, data));
                        default -> new OpenAiResponsesProviderAdapter(json).mapVisionRequest(call, Map.of(image, data));
                    };
                    boolean responses = model.equals(OpenAiResponsesProviderAdapter.MODEL);
                    JsonNode content = json.readTree(json.writeValueAsString(payload)).get(responses ? "input" : "messages").get(0).get("content");
                    assertEquals(pure ? 1 : 2, content.size(), model);
                    assertEquals(responses ? "input_image" : "image_url", content.get(0).get("type").asText(), model);
                    JsonNode representation = content.get(0).get("image_url");
                    assertEquals(data, responses ? representation.asText() : representation.get("url").asText(), model);
                    if (!pure) {
                        assertEquals("描述图片", content.get(1).get("text").asText(), model);
                    }
                    if (model.equals("qwen4-max")) {
                        assertEquals("low", representation.get("detail").asText());
                    }
                    if (!responses) {
                        SseFrame.Data answer = new SseFrame.Data("""
                                {"id":"vision-response","model":"%s","choices":[{"index":0,"delta":{"content":"Red"},"finish_reason":"stop"}]}
                                """.formatted(model));
                        Flux<SseFrame> reply = Flux.just(answer, new SseFrame.Done());
                        List<GenerationSignal> signals = (model.equals("deepseek-flash")
                                ? new DeepSeekGenerationProviderAdapter(json).mapStream(reply, call)
                                : new QwenGenerationProviderAdapter(json).mapStream(reply, call)).collectList().block(WAIT);
                        assertInstanceOf(GenerationSignal.Result.class, signals.getLast(), model);
                    }
                    assertFalse(payload.toString().contains(data), model);
                    if (pure && model.equals("deepseek-flash")) {
                        assertLargeVisionRequestReachesHttp(rig, call, image, json);
                    }
                }
            }
        }
    }

    private static void assertLargeVisionRequestReachesHttp(Rig rig, GatewayCall<GenerationRequest> call,
                                                            ArtifactRef image, JsonMapper json) {
        DeepSeekGenerationProviderAdapter provider = new DeepSeekGenerationProviderAdapter(json);
        DeepSeekWire.Request request = provider.mapVisionRequest(call, Map.of(image, "data:image/png;base64," + "a".repeat(1024 * 1024)));
        ChatCompletionsSseProtocolAdapter<DeepSeekWire.Request> protocol = new ChatCompletionsSseProtocolAdapter<>(json, rig.generation);
        ConnectionRuntime.Lease<HttpConnectionRuntime.Handle> lease = rig.runtime.acquire(rig.connection, call.runtime()).block(WAIT);
        try {
            assertFalse(protocol.exchange(request, lease, call).collectList().block(WAIT).isEmpty());
            assertTrue(rig.requestBody.get().length() > 1024 * 1024);
        } finally {
            rig.runtime.release(lease).block(WAIT);
        }
    }

    @Test
    public void registeredRouteRequiresExactProviderAndProtocolBeforeNetwork() throws Exception {
        try (var rig = new Rig()) {
            var call = rig.call();
            assertEquals(List.of(rig.route.key()), rig.gateway.routes());
            assertTrue(rig.gateway.supportsModel(call.binding(), rig.connection));
            var protocolV2 = new com.arte.core.pojo.reference.DefinitionRef("protocol", rig.connection.protocol().id(), "v2");
            var wrongProvider = changedRoute(rig.connection, "different-provider", rig.connection.protocol());
            var wrongProtocol = changedRoute(rig.connection, rig.connection.providerId(), protocolV2);
            for (var rejected : List.of(wrongProvider, wrongProtocol)) {
                var gateway = new DefaultModelGateway(rig.catalog, rig.catalog, (ref, context) -> Mono.just(rejected),
                        List.of(rig.route), Clock.systemUTC());
                assertFalse(gateway.supportsModel(call.binding(), rejected));
                var failure = failed(gateway.generate(call).collectList().block(WAIT), "PROVIDER_PROTOCOL_NOT_SUPPORTED");
                assertEquals(ExecutionError.SideEffect.NONE, failure.error().sideEffect());
            }
            assertEquals(0, rig.requests.get());
            assertEquals(0, rig.credentialReads.get());
            assertEquals(0, rig.releases.get());
            assertThrows(IllegalArgumentException.class, () -> new DefaultModelGateway(rig.catalog, rig.catalog,
                    rig.catalog::resolveConnection, List.of(rig.route, rig.route), Clock.systemUTC()));
        }
    }

    private static ConnectionDefinition changedRoute(ConnectionDefinition connection, String providerId,
                                                     com.arte.core.pojo.reference.DefinitionRef protocol) {
        return new ConnectionDefinition(connection.definition(), providerId, protocol, connection.endpoint(),
                connection.credential(), connection.state(), connection.connectTimeout(), connection.responseTimeout(),
                connection.maxResponseBytes());
    }

    @Test
    public void continuationIsValidatedBeforeBorrowingConnectionAndThenReplayedOverHttp() throws Exception {
        try (var rig = new Rig(65536, 65536, true, false, 65536, false, true)) {
            var base = rig.call();
            var tools = toolSet(base);
            var toolCall = new ToolCall("original-tool-call", tools.entries().getFirst().binding().tool().tool().definition(),
                    new StructuredValue.ObjectValue(Map.of()));
            var assistant = new ChatMessage("prior-assistant", ChatMessage.Role.ASSISTANT,
                    List.of(new ChatMessage.Text("previous")), List.of(toolCall), null);
            var toolResult = new ChatMessage("tool-result", ChatMessage.Role.TOOL,
                    List.of(new ChatMessage.Text("tool response")), List.of(), toolCall.callId());
            var requestInput = new GenerationRequest(List.of(base.request().input().messages().getFirst(), assistant, toolResult),
                    new GenerationOptions(128, null, null, List.of(), "high"), tools.descriptions(), new GenerationRequest.TextOutput());
            var original = base.request().context();
            var child = new ExecutionContext(original.executionId(), original.traceId(), original.authorization(), original.deadline(),
                    "fixed-run", original.budgetRef(), original.releaseRef(), original.idempotencyKey());
            var request = new InvocationRequest<>(base.request().capability(), base.request().binding(), base.request().kind(), requestInput,
                    new ExecutionOptions(child.deadline(), 1, 4096, 1, 1, Duration.ofSeconds(8)), child);
            var call = new GatewayCall<>(request, base.binding(), base.attempt(), ExecutionRuntimeContext.start(child));
            var reference = ProviderContinuationRef.of(rig.route.key(), "earlier-invocation", "earlier-attempt");
            var scope = ProviderContinuationStore.Scope.from(call, rig.connection);
            var raw = """
                    {"role":"assistant","content":"previous","reasoning_content":"exact  reasoning",
                     "tool_calls":[{"id":"original-tool-call","type":"function","function":{"name":"tool_0","arguments":"{ }"}}]}
                    """;
            var material = new ProviderContinuationMaterial(CanonicalJson.digest(assistant), raw.getBytes(StandardCharsets.UTF_8));
            var loads = new AtomicInteger();
            var store = new ProviderContinuationStore() {
                public Mono<StoreOutcome<ProviderContinuationRef>> save(ExecutionCommands.Guard guard, Scope source, ProviderContinuationMaterial value) {
                    return Mono.error(new AssertionError("Gateway must not write continuation material"));
                }

                public Mono<List<ProviderContinuationMaterial>> load(Scope target, List<ProviderContinuationRef> references) {
                    assertEquals(scope, target);
                    assertEquals(List.of(reference), references);
                    return loads.getAndIncrement() == 0 ? Mono.error(GenerationException.beforeSend("PROVIDER_CONTINUATION_MISSING"))
                            : Mono.just(List.of(material));
                }
            };
            var gateway = new DefaultModelGateway(rig.catalog, rig.catalog, rig.catalog::resolveConnection,
                    List.of(rig.route), Clock.systemUTC(), () -> store);
            assertEquals(ExecutionError.SideEffect.NONE, failed(gateway.generate(call, tools, List.of(reference)).collectList().block(WAIT),
                    "PROVIDER_CONTINUATION_MISSING").error().sideEffect());
            assertEquals(0, rig.credentialReads.get());
            assertEquals(0, rig.requests.get());
            assertTrue(result(gateway.generate(call, tools, List.of(reference)).collectList().block(WAIT)).complete());
            assertTrue(rig.requestBody.get().contains("\"reasoning_content\":\"exact  reasoning\""));
            assertTrue(rig.requestBody.get().contains("\"arguments\":\"{ }\""));
            assertEquals(2, loads.get());
            assertEquals(1, rig.requests.get());
        }
    }

    private static ToolSetSnapshot toolSet(GatewayCall<GenerationRequest> call) {
        var fixture = com.arte.ai.tool.discovery.LocalToolFixtures.fixture("text", "v1");
        var owner = com.arte.ai.common.execution.ExecutionOwners.from(call.request().context());
        var empty = com.arte.ai.tool.discovery.LocalToolFixtures.object();
        var binding = new ToolBindingResolution(new com.arte.core.pojo.reference.DefinitionRef("binding", "selected", "p1-" + "1".repeat(64)),
                new com.arte.core.pojo.reference.DefinitionRef("binding", "selected", "r1"), owner, fixture.revision(),
                fixture.revision().tool().checksum(), empty, com.arte.ai.serialization.ToolCatalogDigests.configuration(empty),
                fixture.revision().tool().defaultPolicy(), Set.of(), Map.of());
        return new ToolSetSnapshot(owner, List.of(new ToolSetSnapshot.Entry("tool_0", binding, binding.effectivePolicy(), fixture.schema())));
    }

    @Test
    public void explicitToolRoundUsesTheSameBoundedGatewayAndNeverFallsBackWithoutItsSnapshot() throws Exception {
        try (var rig = new Rig(65536, 65536, true)) {
            var base = rig.call();
            var snapshot = toolSet(base);
            var input = new GenerationRequest(base.request().input().messages(), base.request().input().options(), snapshot.descriptions(), new GenerationRequest.TextOutput());
            var options = base.request().options();
            var request = new InvocationRequest<>(base.request().capability(), base.request().binding(), base.request().kind(), input,
                    new ExecutionOptions(options.deadline(), 1, options.maxOutputBytes(), 1, 1, options.requestedTimeout()), base.request().context());
            var call = new GatewayCall<>(request, base.binding(), base.attempt(), base.runtime());
            assertEquals("TOOL_SET_REQUIRED", assertThrows(GenerationException.class, () -> rig.gateway.generate(call).collectList().block(WAIT)).getMessage());
            assertEquals(0, rig.requests.get());
            rig.reply.set(Reply.sse("data: {\"id\":\"chat-1\",\"model\":\"deepseek-actual\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call-1\",\"type\":\"function\",\"function\":{\"name\":\"tool_0\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n" + DONE));
            var result = result(rig.gateway.generate(call, snapshot).collectList().block(WAIT));
            assertTrue(result.complete());
            assertEquals(snapshot.entries().getFirst().binding().tool().tool().definition(), result.outputs().getFirst().toolCalls().getFirst().tool());
            assertTrue(rig.requestBody.get().contains("\"tools\":[{\"type\":\"function\""));
            assertEquals(1, rig.requests.get());
            rig.reply.set(Reply.sse(success()));
            assertTrue(result(rig.run()).complete());
        }
    }

    @Test
    public void repeatedSuccessfulStreamsReuseTheSameTcpConnection() throws Exception {
        try (var rig = new Rig()) {
            rig.gateway.generate(rig.call()).collectList().block(WAIT);
            awaitReleases(rig, 1);
            rig.gateway.generate(rig.call()).collectList().block(WAIT);
            awaitReleases(rig, 2);
            assertEquals(2, rig.requests.get());
            assertEquals(rig.remotePorts.getFirst(), rig.remotePorts.getLast());
            assertEquals(2, rig.credentialReads.get());
        }
    }

    @Test
    public void gatewayRechecksLiveEgressAfterBorrowingBeforeSending() throws Exception {
        try (var rig = new Rig(65536, 65536, false, false, 65536, true)) {
            var failure = failed(rig.run(), "EGRESS_ORIGIN_DENIED");
            assertEquals(ExecutionError.SideEffect.NONE, failure.error().sideEffect());
            assertEquals(ExecutionError.Certainty.KNOWN, failure.error().certainty());
            assertEquals(2, rig.originChecks.get());
            assertEquals(0, rig.credentialReads.get());
            assertEquals(0, rig.requests.get());
            awaitReleases(rig, 1);
        }
    }

    @Test
    public void outboundAuthorityRevokedBeforeSendNeverReachesTheProvider() throws Exception {
        try (var rig = new Rig()) {
            var checks = new java.util.ArrayList<String>();
            Mono<Void> authority = Mono.defer(() -> {
                checks.add("caller");
                return Mono.error(new org.springframework.security.access.AccessDeniedException("fixture revoked"));
            });
            var signals = rig.gateway.generate(rig.call())
                    .contextWrite(context -> com.arte.ai.spi.auth.OutboundInvocationAuthority.bind(context,
                            Mono.fromRunnable(() -> checks.add("adapter"))))
                    .contextWrite(context -> com.arte.ai.spi.auth.OutboundInvocationAuthority.bind(context, authority))
                    .collectList().block(WAIT);
            var failure = failed(signals, "OUTBOUND_AUTHORIZATION_CHANGED");
            assertEquals(ExecutionError.SideEffect.NONE, failure.error().sideEffect());
            assertEquals(ExecutionError.Certainty.KNOWN, failure.error().certainty());
            assertEquals(java.util.List.of("adapter", "caller"), checks);
            assertEquals(0, rig.requests.get());
            awaitReleases(rig, 1);
        }
    }

    @Test
    public void builtInRouteRechecksSourceAfterCredentialsAndSkipsTheDuplicateRead() throws Exception {
        try (var rig = new Rig()) {
            rig.revokeSourceAfterCredentialRead = true;
            var nativeRoute = new GenerationRoute<>(rig.route.provider(), rig.route.protocol(), rig.runtime);
            var gateway = new DefaultModelGateway(rig.catalog, rig.catalog, rig.catalog::resolveConnection, List.of(nativeRoute), Clock.systemUTC());
            var signals = gateway.generateWithSourceCheck(rig.callWithSource(), Mono.defer(() ->
                    Mono.error(new AssertionError("The native HTTP route owns the final source check")))).collectList().block(WAIT);
            var failure = failed(signals, "SOURCE_UNAVAILABLE");
            assertEquals(ExecutionError.Certainty.KNOWN, failure.error().certainty());
            assertEquals(ExecutionError.SideEffect.NONE, failure.error().sideEffect());
            assertEquals(1, rig.credentialReads.get());
            assertEquals(1, rig.sourceChecks.get());
            assertEquals(0, rig.requests.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void routeWithoutBothSourceCheckGuaranteesKeepsTheWorkerCheck(boolean builtinRuntime) throws Exception {
        try (var rig = new Rig()) {
            // 每次只缺一项能力，证明内置协议、运行时和连接授权全部核实后才能委托。
            rig.revokeSourceAfterCredentialRead = !builtinRuntime;
            var gateway = builtinRuntime ? new DefaultModelGateway(rig.catalog, rig.catalog, rig.catalog::resolveConnection,
                    List.of(new GenerationRoute<>(rig.route.provider(), rig.route.protocol(), rig.runtime)), Clock.systemUTC()) : rig.gateway;
            var denied = new org.springframework.security.access.AccessDeniedException("fixture revoked");
            assertSame(denied, assertThrows(org.springframework.security.access.AccessDeniedException.class, () ->
                    gateway.generateWithSourceCheck(rig.callWithSource(), Mono.error(denied)).collectList().block(WAIT)));
            assertEquals(0, rig.credentialReads.get());
            assertEquals(0, rig.requests.get());
        }
    }

    @Test
    public void modelAccessRevokedDuringCredentialReadStaysKnownUnsent() throws Exception {
        try (var rig = new Rig()) {
            rig.revokeModelOnCredentialRead.set(true);
            var failure = failed(rig.run(), "AI_CONFIGURATION_NOT_AVAILABLE");
            assertEquals(2, rig.modelAuthorizationChecks.get());
            assertEquals(1, rig.credentialReads.get());
            assertEquals(0, rig.requests.get());
            assertEquals(ExecutionError.Certainty.KNOWN, failure.error().certainty());
            assertEquals(ExecutionError.SideEffect.NONE, failure.error().sideEffect());
            assertFalse(failure.error().retryable());
            awaitReleases(rig, 1);
        }
    }

    @Test
    public void credentialVersionRotatedAfterReadNeverReachesTheProvider() throws Exception {
        try (var rig = new Rig()) {
            var original = rig.connection;
            var secret = original.credential();
            rig.connectionAfterCredentialRead.set(new ConnectionDefinition(
                    original.definition(), original.providerId(), original.protocol(), original.endpoint(),
                    new com.arte.core.pojo.reference.DefinitionRef(secret.type(), secret.id(), "rotated"), original.state(),
                    original.connectTimeout(), original.responseTimeout(), original.maxResponseBytes()));
            var failure = failed(rig.run(), "CONNECTION_CONFIGURATION_CHANGED");
            assertEquals(2, rig.modelAuthorizationChecks.get());
            assertEquals(1, rig.credentialReads.get());
            assertEquals(0, rig.requests.get());
            assertEquals(ExecutionError.Certainty.KNOWN, failure.error().certainty());
            assertEquals(ExecutionError.SideEffect.NONE, failure.error().sideEffect());
            awaitReleases(rig, 1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void httpBorrowReusesTheGatewayConnectionOnlyForPreparedTextChat(boolean prepared) throws Exception {
        try (var rig = new Rig()) {
            var gateway = new DefaultModelGateway(rig.catalog, rig.catalog, rig.connections,
                    List.of(new GenerationRoute<>(rig.route.provider(), rig.route.protocol(), rig.runtime)), Clock.systemUTC());
            var call = rig.call();
            var generation = gateway.generate(call);
            if (prepared) {
                var now = Clock.systemUTC().instant();
                var messages = call.request().input().messages();
                var snapshot = new ContextSnapshot("text-snapshot", null, call.binding().definition(), messages,
                        List.of(), new ContextBudget(call.binding().contextWindowTokens(), 128, 128, 0),
                        TextInputs.estimatedTokens(messages), true, TextInputs.TOKENIZER,
                        List.of(), TextInputs.contentDigest(messages), now, now.plusSeconds(20));
                generation = generation.contextWrite(context -> context.put(ContextSnapshot.class, snapshot));
            }
            assertInstanceOf(GenerationSignal.Result.class, generation.collectList().block(WAIT).getLast());
            assertEquals(prepared ? 3 : 4, rig.connectionResolutions.get());
            assertEquals(2, rig.modelAuthorizationChecks.get());
            assertEquals(1, rig.credentialReads.get());
            assertEquals(1, rig.requests.get());
        }
    }

    @Test
    public void resourceWarmupDoesNotSendAndDoneWithAnOpenHttpTailHasBoundedDrain() throws Exception {
        try (var rig = new Rig()) {
            rig.runtime.warmupResources();
            assertEquals(0, rig.requests.get());
            assertEquals(0, rig.credentialReads.get());
            rig.reply.set(new Reply(200, "text/event-stream", success(), ": late tail\n\n", 2000));
            var signals = rig.gateway.generate(rig.call()).collectList().block(Duration.ofSeconds(1));
            assertTrue(signals.stream().anyMatch(signal -> signal instanceof GenerationSignal.Result));
            assertFalse(signals.stream().anyMatch(signal -> signal instanceof GenerationSignal.Failure));
            assertEquals(1, rig.requests.get());
        }
    }

    private record Reply(int status, String contentType, String body, String tail, long pauseMillis) {
        static Reply sse(String body) {
            return new Reply(200, "text/event-stream", body, "", 0);
        }
    }

    private static String chunk(String content, String finish, String usage) {
        var json = GenerationJson.mapper(65536);
        return "data: {\"id\":\"chat-1\",\"model\":\"deepseek-actual\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":"
                + json.writeValueAsString(content) + "},\"finish_reason\":" + json.writeValueAsString(finish) + "}],\"usage\":" + usage + "}\n\n";
    }

    private static final String KNOWN_USAGE = "{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}";
    private static final String DONE = "data: [DONE]\n\n";

    private static String success() {
        return chunk("你好", "stop", KNOWN_USAGE) + DONE;
    }

    private static final class Rig implements AutoCloseable {
        final HttpServer server;
        final java.util.concurrent.ExecutorService workers = Executors.newFixedThreadPool(2);
        final AtomicReference<Reply> reply = new AtomicReference<>(Reply.sse(success()));
        final AtomicReference<String> requestBody = new AtomicReference<>();
        final AtomicReference<String> requestAuth = new AtomicReference<>();
        final AtomicReference<String> requestPath = new AtomicReference<>();
        final AtomicReference<String> token = new AtomicReference<>("test-token-one");
        final AtomicInteger requests = new AtomicInteger(), credentialReads = new AtomicInteger(), releases = new AtomicInteger();
        final AtomicInteger connectionResolutions = new AtomicInteger();
        final AtomicInteger modelAuthorizationChecks = new AtomicInteger();
        final AtomicInteger sourceChecks = new AtomicInteger();
        boolean revokeSourceAfterCredentialRead;
        final java.util.concurrent.atomic.AtomicBoolean revokeModelOnCredentialRead = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean modelRevoked = new java.util.concurrent.atomic.AtomicBoolean();
        final AtomicReference<ConnectionDefinition> connectionAfterCredentialRead = new AtomicReference<>();
        final AtomicInteger originChecks = new AtomicInteger();
        final List<Integer> remotePorts = new java.util.concurrent.CopyOnWriteArrayList<>();
        final TestAiConfiguration properties;
        final com.arte.ai.config.ChatCompletionsSseOptions generation;
        final TestControlCatalog catalog;
        final ExecutionContextFactory factory;
        final ConnectionManager connections;
        final HttpConnectionRuntime runtime;
        final ConnectionDefinition connection;
        final GenerationRoute<DeepSeekWire.Request, SseFrame, HttpConnectionRuntime.Handle> route;
        final DefaultModelGateway gateway;

        Rig() throws Exception {
            this(65536, 65536);
        }

        Rig(int responseLimit, int frameLimit) throws Exception {
            this(responseLimit, frameLimit, false);
        }

        Rig(int responseLimit, int frameLimit, boolean toolSupport) throws Exception {
            this(responseLimit, frameLimit, toolSupport, false);
        }

        Rig(int responseLimit, int frameLimit, boolean toolSupport, boolean tightenAtSend) throws Exception {
            this(responseLimit, frameLimit, toolSupport, tightenAtSend, frameLimit);
        }

        Rig(int responseLimit, int frameLimit, boolean toolSupport, boolean tightenAtSend, int bufferLimit) throws Exception {
            this(responseLimit, frameLimit, toolSupport, tightenAtSend, bufferLimit, false);
        }

        Rig(int responseLimit, int frameLimit, boolean toolSupport, boolean tightenAtSend, int bufferLimit, boolean revokeEgressAtSend) throws Exception {
            this(responseLimit, frameLimit, toolSupport, tightenAtSend, bufferLimit, revokeEgressAtSend, false);
        }

        Rig(int responseLimit, int frameLimit, boolean toolSupport, boolean tightenAtSend, int bufferLimit,
            boolean revokeEgressAtSend, boolean thinking) throws Exception {
            this(responseLimit, frameLimit, toolSupport, tightenAtSend, bufferLimit, revokeEgressAtSend, thinking, false);
        }

        Rig(int responseLimit, int frameLimit, boolean toolSupport, boolean tightenAtSend, int bufferLimit,
            boolean revokeEgressAtSend, boolean thinking, boolean responses) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(workers);
            server.createContext("/", exchange -> {
                remotePorts.add(exchange.getRemoteAddress().getPort());
                requests.incrementAndGet();
                requestPath.set(exchange.getRequestURI().getPath());
                requestAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                var response = reply.get();
                exchange.getResponseHeaders().set("Content-Type", response.contentType());
                if (response.status() == 302) {
                    exchange.getResponseHeaders().set("Location", "/redirect-target");
                }
                exchange.sendResponseHeaders(response.status(), 0);
                try (var out = exchange.getResponseBody()) {
                    out.write(response.body().getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    if (response.pauseMillis() > 0) {
                        Thread.sleep(response.pauseMillis());
                    }
                    out.write(response.tail().getBytes(StandardCharsets.UTF_8));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (java.io.IOException cancelled) { /* 客户端取消时服务端连接关闭是预期行为。 */ } finally {
                    exchange.close();
                }
            });
            server.start();
            var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var base = AdmissionFixture.properties();
            var old = base.connections().getFirst();
            var protocol = responses ? OpenAiResponsesProtocolAdapter.DEFINITION : ChatCompletionsSseProtocolAdapter.DEFINITION;
            connection = new ConnectionDefinition(old.definition(), responses ? "openai" : "deepseek", protocol,
                    URI.create(origin + "/v1"), old.credential(), old.state(), old.connectTimeout(), old.responseTimeout(), responseLimit);
            var binding = base.bindings().getFirst();
            var capability = binding.capability();
            if (toolSupport || thinking) {
                var features = new java.util.HashSet<>(capability.features());
                if (toolSupport) features.add(CapabilityDescriptor.Feature.TOOL_CALLS);
                if (thinking) features.add(CapabilityDescriptor.Feature.THINKING);
                capability = new CapabilityDescriptor(capability.definition(), capability.kind(), capability.inputSchema(), capability.outputSchema(),
                        features, capability.sideEffect(), capability.availability());
            }
            String model = responses ? OpenAiResponsesProviderAdapter.MODEL : thinking ? "deepseek-flash" : "deepseek-chat";
            properties = new TestAiConfiguration(true, base.releaseRef(), base.limits(),
                    base.grants(), List.of(capability), List.of(new ResolvedBinding(binding.definition(), capability, binding.connection(),
                    model, binding.contextWindowTokens(), binding.rate())), List.of(connection), base.rates(), base.budgets());
            generation = new com.arte.ai.config.ChatCompletionsSseOptions(frameLimit, 65536, null);
            var clock = Clock.systemUTC();
            var resolver = new TestAuthorizationResolver(properties);
            var authorization = com.arte.ai.testing.TestAuthorizations.create(resolver, properties, clock);
            factory = new ExecutionContextFactory(resolver, clock);
            var originalCatalog = new TestControlCatalog(properties, authorization, clock);
            var policy = new AtomicReference<>(com.arte.ai.infrastructure.control.ExecutionPolicies.from(properties.limits()));
            var policyProvider = new com.arte.ai.spi.control.AiExecutionPolicyProvider() {
                public Mono<com.arte.ai.pojo.control.AiExecutionPolicy> current(com.arte.ai.common.execution.ExecutionContext context) {
                    return Mono.fromSupplier(policy::get);
                }
            };
            var boundaryGuard = new com.arte.ai.infrastructure.control.ConfigurationAiAdmissionAuthorizationGuard(
                    new com.arte.ai.infrastructure.control.ControlConfigurationReader(properties.source(), reactor.core.scheduler.Schedulers.immediate()), authorization,
                    originalCatalog.entitlementAdapter(), originalCatalog.readAdapter(), policyProvider, properties.limits(), clock);
            catalog = tightenAtSend ? new TestControlCatalog(properties, authorization, clock, null, null,
                    originalCatalog.entitlementAdapter(), policyProvider, boundaryGuard) : originalCatalog;
            ConnectionCredentialResolver credentials = (secret, context) -> Mono.fromSupplier(() -> {
                credentialReads.incrementAndGet();
                if (token.get() == null) {
                    throw GenerationException.beforeSend("CREDENTIAL_NOT_AVAILABLE");
                }
                if (revokeModelOnCredentialRead.get()) {
                    modelRevoked.set(true);
                }
                return new ConnectionCredentialResolver.BearerCredential(token.get());
            });
            connections = new ConnectionManager() {
                public Mono<ConnectionDefinition> resolve(com.arte.core.pojo.reference.DefinitionRef ref, com.arte.ai.common.execution.ExecutionContext context) {
                    connectionResolutions.incrementAndGet();
                    return catalog.resolveConnection(ref, context);
                }

                public Mono<ConnectionDefinition> resolveCurrent(com.arte.core.pojo.reference.DefinitionRef ref, GatewayCall<?> call) {
                    modelAuthorizationChecks.incrementAndGet();
                    var rotated = connectionAfterCredentialRead.get();
                    if (rotated != null && credentialReads.get() > 0) {
                        return Mono.just(rotated);
                    }
                    if (modelRevoked.get()) {
                        return Mono.error(new com.arte.ai.application.support.AdmissionException(
                                com.arte.core.enums.ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
                    }
                    if (tightenAtSend) {
                        var p = policy.get();
                        policy.set(new com.arte.ai.pojo.control.AiExecutionPolicy(p.maxInputBytes(), 64, p.maxOutputBytes(), p.maximumTimeout(), p.snapshotRetention()));
                        return catalog.resolveCurrentConnection(ref, call);
                    }
                    return resolve(ref, call.runtime().execution());
                }

                @Override
                public boolean checksSourceEgress() {
                    return revokeSourceAfterCredentialRead;
                }

                @Override
                public Mono<Void> requireSourceEgress(GatewayCall<?> call) {
                    if (!revokeSourceAfterCredentialRead) return com.arte.ai.api.control.ConnectionManager.super.requireSourceEgress(call);
                    assertEquals(1, credentialReads.get());
                    assertEquals(1, ((GenerationRequest) call.request().input()).sources().size());
                    sourceChecks.incrementAndGet();
                    return Mono.error(new org.springframework.security.access.AccessDeniedException("fixture source revoked"));
                }
            };
            var egress = revokeEgressAtSend ? new HttpEgressPolicy(() -> {
                throw new AssertionError("Runtime must use the live egress source");
            }, () -> 0, () -> Mono.fromSupplier(() ->
                    new HttpEgressPolicy.Snapshot(1, originChecks.getAndIncrement() == 0 ? List.of(origin) : List.of())))
                    : new HttpEgressPolicy(() -> List.of(origin));
            runtime = new HttpConnectionRuntime(connections, authorization, credentials, new com.arte.ai.config.HttpRuntimeOptions(2, 1, 1, Duration.ofSeconds(2), bufferLimit), clock, egress);
            ConnectionRuntime<HttpConnectionRuntime.Handle> tracking = new ConnectionRuntime<>() {
                public Mono<Lease<HttpConnectionRuntime.Handle>> acquire(ConnectionDefinition definition, ExecutionRuntimeContext context) {
                    return runtime.acquire(definition, context);
                }

                public Mono<Void> release(Lease<HttpConnectionRuntime.Handle> lease) {
                    return runtime.release(lease).doOnSuccess(ignored -> releases.incrementAndGet());
                }

                public Mono<Void> invalidate(com.arte.core.pojo.reference.DefinitionRef ref, com.arte.ai.common.execution.ExecutionContext context) {
                    return runtime.invalidate(ref, context);
                }
            };
            route = new GenerationRoute<>(
                    new DeepSeekGenerationProviderAdapter(properties.capabilities(), GenerationJson.mapper(frameLimit)),
                    new ChatCompletionsSseProtocolAdapter<>(GenerationJson.mapper(frameLimit), generation), tracking);
            gateway = new DefaultModelGateway(catalog, catalog, catalog::resolveConnection, List.of(route), clock);
        }

        GatewayCall<GenerationRequest> call() {
            return call(Duration.ofSeconds(8), 4096);
        }

        GatewayCall<GenerationRequest> callWithSource() {
            var original = call();
            var request = original.request();
            var input = request.input();
            var reference = new com.arte.core.pojo.reference.ResourceVersionRef("article", "article-1", "v1", null, null, null);
            var source = new com.arte.ai.common.reference.SourceRef("citation-1", reference, "a".repeat(64));
            var withSource = new GenerationRequest(input.messages(), input.options(), input.tools(), input.outputFormat(), List.of(source), null);
            return new GatewayCall<>(new InvocationRequest<>(request.capability(), request.binding(), request.kind(), withSource,
                    request.options(), request.context()), original.binding(), original.attempt(), original.runtime());
        }

        GatewayCall<GenerationRequest> call(Duration duration, int maxOutputBytes) {
            var context = factory.create(UsernamePasswordAuthenticationToken.authenticated("alice", "unused", List.of()),
                    new ExecutionContextRequest("tenant", "workspace", AdmissionFixture.REGULAR, Duration.ofSeconds(8), null,
                            "alice-budget", "release-v1", "generation-test")).block(WAIT);
            if (!duration.equals(Duration.ofSeconds(8))) {
                context = new com.arte.ai.common.execution.ExecutionContext(context.executionId(), context.traceId(), context.authorization(),
                        Clock.systemUTC().instant().plus(duration), null, context.budgetRef(), context.releaseRef(), context.idempotencyKey());
            }
            var input = new GenerationRequest(List.of(new ChatMessage("user-message", ChatMessage.Role.USER,
                    List.of(new ChatMessage.Text("你好")), List.of(), null)),
                    new GenerationOptions(128, new BigDecimal("0.7"), new BigDecimal("0.9"), List.of("END")), List.of(), new GenerationRequest.TextOutput());
            var request = new InvocationRequest<>(AdmissionFixture.CAP, AdmissionFixture.BINDING,
                    com.arte.ai.pojo.control.CapabilityDescriptor.Kind.GENERATION, input,
                    new ExecutionOptions(context.deadline(), 1, maxOutputBytes, 0, 0, Duration.ofSeconds(8)), context);
            var now = Clock.systemUTC().instant();
            // Gateway 层测试的结构化发送事实；生产环境必须由第 5 步先耐久提交这些事实。
            var attempt = new Attempt("attempt-1", context.executionId(), 1, "worker-test", 1, now.plusSeconds(20), 1,
                    Attempt.State.RUNNING, Attempt.Dispatch.MAY_HAVE_EXECUTED, "remote-request-1", "reservation-1", Usage.unknown(), null, now, now);
            return new GatewayCall<>(request, properties.bindings().getFirst(), attempt, ExecutionRuntimeContext.start(context));
        }

        List<GenerationSignal> run() {
            return gateway.generate(call()).collectList().block(WAIT);
        }

        @Override
        public void close() {
            runtime.close();
            server.stop(0);
            workers.shutdownNow();
        }
    }

    private static GenerationSignal.Failure failed(List<GenerationSignal> signals, String code) {
        assertEquals(1, signals.stream().filter(signal -> !(signal instanceof GenerationSignal.Delta)).count());
        var failure = (GenerationSignal.Failure) signals.getLast();
        assertEquals(code, failure.error().code());
        return failure;
    }

    private static ModelResult result(List<GenerationSignal> signals) {
        assertEquals(1, signals.stream().filter(signal -> !(signal instanceof GenerationSignal.Delta)).count());
        return ((GenerationSignal.Result) signals.getLast()).result();
    }

    private static String text(ModelResult result) {
        return ((ChatMessage.Text) result.outputs().getFirst().content().getFirst()).text();
    }

    private static void awaitReleases(Rig rig, int expected) throws InterruptedException {
        var limit = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (rig.releases.get() < expected && System.nanoTime() < limit) {
            Thread.sleep(10);
        }
        assertEquals(expected, rig.releases.get());
    }

    @Test
    public void providerTimingIncludesSentHeadersAndFirstFrameWithoutCredentialsOrText() throws Exception {
        var messages = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var logger = (org.apache.logging.log4j.core.Logger) org.apache.logging.log4j.LogManager.getLogger(com.arte.ai.application.support.InvocationTiming.class);
        var previous = logger.getLevel();
        var additive = logger.isAdditive();
        var appender = new org.apache.logging.log4j.core.appender.AbstractAppender("timing-test", null, null, false,
                org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
            @Override
            public void append(org.apache.logging.log4j.core.LogEvent event) {
                messages.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(org.apache.logging.log4j.Level.INFO);
        logger.setAdditive(false);
        try (var rig = new Rig()) {
            var call = rig.call();
            rig.gateway.generate(call).collectList().block(WAIT);
            // [DONE] 经 takeUntil 结束正常模型响应，下游停止消费会取消协议正文流。
            for (var stage : List.of("PROVIDER_REQUEST_SENT", "PROVIDER_HEADERS", "PROVIDER_FIRST_DATA_FRAME", "PROVIDER_STREAM_END_CANCEL")) {
                assertTrue(messages.stream().anyMatch(message -> message.contains("stage=" + stage)
                        && message.contains("invocationId=" + call.runtime().execution().executionId())
                        && message.contains("attemptId=" + call.attempt().attemptId())), messages.toString());
            }
            assertFalse(messages.toString().contains("test-token"));
            assertFalse(messages.toString().contains("你好"));
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previous);
            logger.setAdditive(additive);
            appender.stop();
        }
    }

    @Test
    public void coldSingleRequestPreservesWhitespaceAndMapsActualModelAndFinalUsage() throws Exception {
        try (var rig = new Rig()) {
            rig.reply.set(Reply.sse(": heartbeat\n\n" + chunk("你", null, "null") + chunk(" \n", null, "null")
                    + chunk("好", "stop", "null")
                    + "data: {\"id\":\"chat-1\",\"model\":\"deepseek-actual\",\n"
                    + "data: \"choices\":[],\"usage\":" + KNOWN_USAGE + "}\n\n" + DONE));
            var stream = rig.gateway.generate(rig.call());
            assertEquals(0, rig.requests.get());
            assertEquals(0, rig.credentialReads.get());
            var signals = stream.collectList().block(WAIT);
            var model = result(signals);
            assertTrue(model.complete());
            assertEquals("你 \n好", text(model));
            assertEquals("deepseek-actual", model.model().modelId());
            assertEquals(new Usage(Usage.Basis.PROVIDER_REPORTED, 3L, 2L, 5L), model.usage());
            assertEquals(1, rig.requests.get());
            assertEquals(1, rig.releases.get());
            assertEquals("/v1/chat/completions", rig.requestPath.get());
            assertEquals("Bearer test-token-one", rig.requestAuth.get());
            var request = GenerationJson.mapper(65536).readTree(rig.requestBody.get());
            assertEquals("deepseek-chat", request.get("model").asString());
            assertTrue(request.get("stream").asBoolean());
            assertTrue(request.get("stream_options").get("include_usage").asBoolean());
            assertEquals("disabled", request.get("thinking").get("type").asString());
            assertEquals(128, request.get("max_tokens").asInt());
            assertEquals("END", request.get("stop").get(0).asString());
            assertEquals("user", request.get("messages").get(0).get("role").asString());
            // 同一池下一次发送重新解析凭据；没有请求级凭据缓存。
            rig.token.set("test-token-two");
            result(rig.run());
            assertEquals("Bearer test-token-two", rig.requestAuth.get());
            assertEquals(2, rig.credentialReads.get());
        }
    }

    @Test
    public void eofAfterFinishIsFailureAndRetainsPartialContentAndReportedUsage() throws Exception {
        try (var rig = new Rig()) {
            rig.reply.set(Reply.sse(chunk("partial", "stop", KNOWN_USAGE)));
            var failure = failed(rig.run(), "PROVIDER_STREAM_INTERRUPTED");
            assertEquals(ExecutionError.Certainty.UNKNOWN, failure.error().certainty());
            assertFalse(failure.partialResult().complete());
            assertEquals("partial", text(failure.partialResult()));
            assertEquals(5L, failure.usage().totalTokens().longValue());
            assertEquals(1, rig.releases.get());
        }
    }

    @Test
    public void missingUsageRemainsUnknownAndLengthIsAnIncompleteResult() throws Exception {
        try (var rig = new Rig()) {
            rig.reply.set(Reply.sse(chunk("truncated", "length", "null") + DONE));
            var result = result(rig.run());
            assertFalse(result.complete());
            assertEquals(ModelResult.FinishReason.LENGTH, result.finishReason());
            assertEquals(Usage.unknown(), result.usage());
        }
    }

    @Test
    public void doneWithoutFinishIsFailure() throws Exception {
        try (var rig = new Rig()) {
            rig.reply.set(Reply.sse(chunk("partial", null, "null") + DONE));
            assertEquals("partial", text(failed(rig.run(), "INVALID_PROVIDER_COMPLETION").partialResult()));
        }
    }

    @Test
    public void invalidJsonAndChangingIdentityDoNotDiscardPreviousText() throws Exception {
        try (var rig = new Rig()) {
            rig.reply.set(Reply.sse(chunk("partial", null, "null") + "data: {broken secret response\n\n"));
            assertEquals("partial", text(failed(rig.run(), "INVALID_PROVIDER_RESPONSE").partialResult()));
            rig.reply.set(Reply.sse(chunk("partial", null, "null") + chunk("bad", "stop", "null").replace("chat-1", "chat-2") + DONE));
            failed(rig.run(), "PROVIDER_RESPONSE_IDENTITY_CHANGED");
        }
    }

    @Test
    public void outputAndWireAndFrameLimitsTerminateWithoutRetry() throws Exception {
        try (var rig = new Rig()) {
            rig.reply.set(Reply.sse(chunk("a", null, "null") + chunk("你好", "stop", "null") + DONE));
            var failure = failed(rig.gateway.generate(rig.call(Duration.ofSeconds(8), 4)).collectList().block(WAIT), "OUTPUT_LIMIT_EXCEEDED");
            assertEquals("a", text(failure.partialResult()));
            assertEquals(1, rig.requests.get());
        }
        try (var rig = new Rig(256, 65536)) {
            rig.reply.set(Reply.sse(": " + "x".repeat(300) + "\n\n" + success()));
            failed(rig.run(), "RESPONSE_LIMIT_EXCEEDED");
            assertEquals(1, rig.requests.get());
        }
        try (var rig = new Rig(65536, 1024)) {
            rig.reply.set(Reply.sse(chunk("x".repeat(2048), "stop", "null") + DONE));
            failed(rig.run(), "SSE_FRAME_LIMIT_EXCEEDED");
            assertEquals(1, rig.requests.get());
        }
    }

    @Test
    public void largerHttpBufferCannotExpandTheProtocolFrameLimit() throws Exception {
        try (var rig = new Rig(65536, 1024, false, false, 8192)) {
            rig.reply.set(Reply.sse(chunk("x".repeat(2048), "stop", "null") + DONE));
            failed(rig.run(), "SSE_FRAME_LIMIT_EXCEEDED");
            assertEquals(1, rig.requests.get());
        }
    }

    @Test
    public void rejectionAndServerFailureAreClassifiedWithoutBodyLeakOrRetry() throws Exception {
        try (var rig = new Rig()) {
            rig.reply.set(new Reply(401, "application/json", "secret-provider-error", "", 0));
            var rejected = failed(rig.run(), "PROVIDER_HTTP_401");
            assertEquals(ExecutionError.Certainty.KNOWN, rejected.error().certainty());
            assertEquals(ExecutionError.SideEffect.NONE, rejected.error().sideEffect());
            assertEquals(Usage.unknown(), rejected.usage());
            assertFalse(rejected.toString().contains("secret-provider-error"));
            rig.reply.set(new Reply(500, "application/json", "secret-provider-error", "", 0));
            var unknown = failed(rig.run(), "PROVIDER_HTTP_500");
            assertEquals(ExecutionError.Certainty.UNKNOWN, unknown.error().certainty());
            assertTrue(unknown.error().retryable());
            assertEquals(2, rig.requests.get());
            assertEquals(2, rig.releases.get());
        }
    }

    @Test
    public void redirectsAreNotFollowedAndJsonCannotMasqueradeAsSse() throws Exception {
        try (var rig = new Rig()) {
            rig.reply.set(new Reply(302, "text/plain", "redirect", "", 0));
            failed(rig.run(), "PROVIDER_HTTP_302");
            assertEquals(1, rig.requests.get());
            assertEquals("/v1/chat/completions", rig.requestPath.get());
            rig.reply.set(new Reply(200, "application/json", "{}", "", 0));
            failed(rig.run(), "INVALID_PROVIDER_CONTENT_TYPE");
        }
    }

    @Test
    public void cancellationAndAbsoluteDeadlinePreserveReceivedContentAndReleaseLease() throws Exception {
        try (var rig = new Rig()) {
            result(rig.run()); // 预热本地 HTTP；期限断言不依赖首次类加载耗时。
            rig.reply.set(new Reply(200, "text/event-stream", chunk("partial", null, "null"), success(), 1200));
            var cancelled = rig.call();
            var signals = rig.gateway.generate(cancelled).doOnNext(signal -> {
                if (signal instanceof GenerationSignal.Delta(GenerationEvent event) && event instanceof GenerationEvent.TextDelta) {
                    cancelled.runtime().cancellation().cancel("local cancellation");
                }
            }).collectList().block(WAIT);
            assertNotNull(signals);
            assertEquals("partial", text(failed(signals, "INVOCATION_CANCELLED").partialResult()));
            awaitReleases(rig, 2);
        }
        try (var rig = new Rig()) {
            result(rig.run());
            rig.reply.set(new Reply(200, "text/event-stream", chunk("partial", null, "null"), success(), 1200));
            var timed = rig.gateway.generate(rig.call(Duration.ofMillis(500), 4096)).collectList().block(WAIT);
            assertNotNull(timed);
            assertEquals("partial", text(failed(timed, "INVOCATION_TIMED_OUT").partialResult()));
            awaitReleases(rig, 2);
        }
    }

    @Test
    public void downstreamCancellationReleasesLeaseWithoutSettingDurableCancel() throws Exception {
        try (var rig = new Rig()) {
            rig.reply.set(new Reply(200, "text/event-stream", chunk("partial", null, "null"), success(), 1000));
            var call = rig.call();
            rig.gateway.generate(call).take(1).collectList().block(WAIT);
            awaitReleases(rig, 1);
            assertFalse(call.runtime().cancellation().isCancelled());
            result(rig.run()); // 一个活动连接上限，取消后下一次借用仍可完成。
        }
    }

    @Test
    public void unavailableCredentialsPreventHttpRequestAndReleaseLease() throws Exception {
        try (var rig = new Rig()) {
            rig.token.set(null);
            var signals = rig.run();
            var failure = (GenerationSignal.Failure) signals.getLast();
            assertEquals("CREDENTIAL_NOT_AVAILABLE", failure.error().code());
            assertEquals(ExecutionError.SideEffect.NONE, failure.error().sideEffect());
            assertEquals(0, rig.requests.get());
            assertEquals(1, rig.releases.get());
        }
    }

    @Test
    public void runtimeReleaseIsIdempotentAndInvalidationRevokesExistingHandles() throws Exception {
        try (var rig = new Rig()) {
            var call = rig.call();
            var lease = rig.runtime.acquire(rig.connection, call.runtime()).block(WAIT);
            rig.runtime.invalidate(rig.connection.definition(), call.runtime().execution()).block(WAIT);
            assertThrows(GenerationException.class, lease::handle);
            rig.runtime.release(lease).block(WAIT);
            rig.runtime.release(lease).block(WAIT);
            result(rig.run());
        }
    }

    @Test
    public void enabledThinkingUsesProviderParametersAndKeepsReasoningSeparateFromTheAnswer() throws Exception {
        try (var rig = new Rig(65536, 65536, false, false, 65536, false, true)) {
            var base = rig.call();
            assertEquals("off", rig.gateway.thinking(base.binding(), rig.connection).defaultValue());
            var input = new GenerationRequest(base.request().input().messages(), new GenerationOptions(128, null, null, List.of(), "high"),
                    List.of(), new GenerationRequest.TextOutput());
            var request = new InvocationRequest<>(base.request().capability(), base.request().binding(), base.request().kind(),
                    input, base.request().options(), base.request().context());
            var call = new GatewayCall<>(request, base.binding(), base.attempt(), base.runtime());
            rig.reply.set(Reply.sse(chunk(null, null, "null").replace("\"content\":", "\"reasoning_content\":\"推理😀\",\"content\":")
                    + chunk("answer", "stop", KNOWN_USAGE) + DONE));
            var signals = rig.gateway.generate(call).collectList().block(WAIT);
            assertInstanceOf(GenerationSignal.ThinkingText.class, signals.getFirst());
            assertEquals("推理😀", ((GenerationSignal.ThinkingText) signals.getFirst()).text());
            var answer = ((GenerationSignal.Result) signals.getLast()).result();
            assertEquals("answer", text(answer));
            assertEquals(2L, answer.usage().outputTokens());
            var sent = GenerationJson.mapper(65536).readTree(rig.requestBody.get());
            assertEquals("enabled", sent.path("thinking").path("type").asString());
            assertEquals("high", sent.path("reasoning_effort").asString());
            assertFalse(sent.has("tools"));
            assertEquals(128, sent.path("max_tokens").asInt());
            assertEquals(1, rig.requests.get());
        }
    }

    @Test
    public void qwenAcceptsOnlyReviewedSnapshotAndModeAndSeparatesItsOutputLimits() throws Exception {
        try (var rig = new Rig(65536, 65536, true, false, 65536, false, true)) {
            var base = rig.call();
            var connection = new ConnectionDefinition(rig.connection.definition(), "qwen", rig.connection.protocol(),
                    QwenGenerationProviderAdapter.ENDPOINT, rig.connection.credential(), rig.connection.state(),
                    rig.connection.connectTimeout(), rig.connection.responseTimeout(), rig.connection.maxResponseBytes());
            var binding = new ResolvedBinding(base.binding().definition(), base.binding().capability(), connection.definition(),
                    QwenGenerationProviderAdapter.MODEL, base.binding().contextWindowTokens(), base.binding().rate());
            var providerJson = GenerationJson.mapper(65536);
            var provider = new QwenGenerationProviderAdapter(providerJson);
            var route = new GenerationRoute<>(provider, new ChatCompletionsSseProtocolAdapter<>(providerJson, rig.generation),
                    rig.route.runtime());
            var gateway = new DefaultModelGateway(rig.catalog, rig.catalog, (ref, context) -> Mono.just(connection),
                    List.of(route), Clock.systemUTC());

            assertTrue(gateway.supportsModel(binding, connection));
            assertFalse(gateway.supportsModel(base.binding(), connection));
            assertFalse(gateway.supportsModel(binding, rig.connection));
            var thoughtOptions = new GenerationOptions(128, null, null, List.of(), "on");
            assertEquals(List.of("off", "on"), gateway.thinking(binding, connection).options().stream()
                    .map(option -> option.value()).toList());
            assertTrue(gateway.supportsThinking(binding, connection, thoughtOptions, false));
            assertFalse(gateway.supportsThinking(binding, connection, thoughtOptions, true));
            assertFalse(gateway.supportsThinkingToolChat(binding, connection, thoughtOptions));
            assertFalse(gateway.supportsThinking(binding, connection, new GenerationOptions(128, null, null, List.of(), "high"), false));
            assertFalse(gateway.supportsThinking(binding, connection, new GenerationOptions(63, null, null, List.of(), "on"), false));

            var input = base.request().input();
            var thought = new InvocationRequest<>(base.request().capability(), base.request().binding(), base.request().kind(),
                    new GenerationRequest(input.messages(), thoughtOptions, input.tools(), input.outputFormat()),
                    base.request().options(), base.request().context());
            var call = new GatewayCall<>(thought, binding, base.attempt(), base.runtime());
            var request = providerJson.valueToTree(provider.mapRequest(call));
            assertTrue(request.path("enable_thinking").asBoolean());
            assertEquals(64, request.path("max_tokens").asInt());
            assertEquals(48, request.path("thinking_budget").asInt());
            assertFalse(request.has("reasoning_effort"));
            var plain = providerJson.valueToTree(provider.mapRequest(new GatewayCall<>(base.request(), binding, base.attempt(), base.runtime())));
            assertFalse(plain.path("enable_thinking").asBoolean());
            assertEquals(128, plain.path("max_tokens").asInt());
            assertFalse(plain.has("thinking_budget"));

            var wrongModel = new SseFrame.Data("{\"id\":\"id\",\"model\":\"qwen-plus\",\"choices\":[]}");
            var signals = provider.mapStream(Flux.just(wrongModel, new SseFrame.Done()), call).collectList().block(WAIT);
            failed(signals, "UNEXPECTED_PROVIDER_MODEL");
            assertEquals(0, rig.requests.get());
        }
    }

    @Test
    public void qwen4MaxUsesNativeEffortAndOneOutputBudgetOnItsReviewedEndpoint() throws Exception {
        try (var rig = new Rig(65536, 65536, true, false, 65536, false, true)) {
            var base = rig.call();
            var source = rig.connection;
            var connection = new ConnectionDefinition(source.definition(), "qwen", source.protocol(),
                    QwenGenerationProviderAdapter.QWEN4_MAX_ENDPOINT, source.credential(), source.state(),
                    source.connectTimeout(), source.responseTimeout(), source.maxResponseBytes());
            var binding = new ResolvedBinding(base.binding().definition(), base.binding().capability(), connection.definition(),
                    QwenGenerationProviderAdapter.QWEN4_MAX, 1_000_000L, base.binding().rate());
            var json = GenerationJson.mapper(65536);
            var provider = new QwenGenerationProviderAdapter(json);
            var route = new GenerationRoute<>(provider, new ChatCompletionsSseProtocolAdapter<>(json, rig.generation), rig.route.runtime());
            var gateway = new DefaultModelGateway(rig.catalog, rig.catalog, (ref, context) -> Mono.just(connection), List.of(route), Clock.systemUTC());

            assertTrue(gateway.supportsModel(binding, connection));
            var wrongHost = new ConnectionDefinition(source.definition(), "qwen", source.protocol(), QwenGenerationProviderAdapter.ENDPOINT,
                    source.credential(), source.state(), source.connectTimeout(), source.responseTimeout(), source.maxResponseBytes());
            assertFalse(gateway.supportsModel(binding, wrongHost));
            var alias = new ResolvedBinding(binding.definition(), binding.capability(), binding.connection(), "qwen4-max-preview",
                    binding.contextWindowTokens(), binding.rate());
            assertFalse(gateway.supportsModel(alias, connection));
            assertEquals(List.of("off", "low", "high", "xhigh"),
                    gateway.thinking(binding, connection).options().stream().map(option -> option.value()).toList());

            for (String effort : List.of("off", "low", "high", "xhigh")) {
                boolean enabled = !effort.equals("off");
                int max = enabled ? 262_144 : 131_072;
                var options = new GenerationOptions(max, null, null, List.of(), effort);
                var call = withGenerationOptions(base, binding, options);
                var request = json.valueToTree(provider.mapRequest(call));
                assertEquals(enabled, request.path("enable_thinking").asBoolean());
                assertEquals(enabled, request.has("reasoning_effort"));
                if (enabled) assertEquals(effort, request.path("reasoning_effort").asString());
                assertTrue(request.has("preserve_thinking"));
                assertFalse(request.path("preserve_thinking").asBoolean());
                assertEquals(max, request.path("max_completion_tokens").asInt());
                assertFalse(request.has("max_tokens") || request.has("thinking_budget"));
                assertEquals("UNSUPPORTED_GENERATION_FEATURE", assertThrows(GenerationException.class, () ->
                        provider.mapRequest(withGenerationOptions(base, binding, new GenerationOptions(max + 1, null, null, List.of(), effort)))).getMessage());
            }
            var options = new GenerationOptions(256, null, null, List.of(), "low");
            assertFalse(gateway.supportsThinkingToolChat(binding, connection, options));
            assertFalse(gateway.supportsThinking(binding, connection, new GenerationOptions(256, null, null, List.of(), "on"), false));
            assertEquals(0, rig.requests.get());
        }
    }

    private static GatewayCall<GenerationRequest> withGenerationOptions(GatewayCall<GenerationRequest> base, ResolvedBinding binding,
                                                                   GenerationOptions generation) {
        var request = base.request();
        var input = request.input();
        return new GatewayCall<>(new InvocationRequest<>(request.capability(), request.binding(), request.kind(),
                new GenerationRequest(input.messages(), generation, input.tools(), input.outputFormat()),
                request.options(), request.context()), binding, base.attempt(), base.runtime());
    }

    @Test
    public void qwen4MaxAllowsAnEmptyArgumentFrameOnlyForAnExistingToolProposal() throws Exception {
        try (var rig = new Rig(65536, 65536, true)) {
            var base = rig.call();
            var binding = new ResolvedBinding(base.binding().definition(), base.binding().capability(), base.binding().connection(),
                    QwenGenerationProviderAdapter.QWEN4_MAX, base.binding().contextWindowTokens(), base.binding().rate());
            var tools = toolSet(base);
            var input = new GenerationRequest(base.request().input().messages(), base.request().input().options(),
                    tools.descriptions(), new GenerationRequest.TextOutput());
            var options = base.request().options();
            var call = new GatewayCall<>(new InvocationRequest<>(base.request().capability(), base.request().binding(), base.request().kind(),
                    input, new ExecutionOptions(options.deadline(), 1, options.maxOutputBytes(), 1, 1, options.requestedTimeout()),
                    base.request().context()), binding, base.attempt(), base.runtime());
            var provider = new QwenGenerationProviderAdapter(GenerationJson.mapper(65536));
            var first = toolFrame("""
                    {"index":0,"id":"call-1","type":"function","function":{"name":"tool_0","arguments":""}}
                    """, "null");
            var placeholder = toolFrame("""
                    {"index":0,"type":"function","function":{"arguments":""}}
                    """, "null");
            var last = toolFrame("""
                    {"index":0,"id":"","type":"function","function":{"arguments":"{}"}}
                    """, "\"tool_calls\"");
            var signals = provider.mapStream(Flux.just(first, placeholder, last, new SseFrame.Done()), call, tools).collectList().block(WAIT);
            var output = result(signals);
            assertEquals("call-1", output.outputs().getFirst().toolCalls().getFirst().callId());
            assertEquals(2, signals.stream().filter(s -> s instanceof GenerationSignal.Delta delta &&
                    delta.event() instanceof GenerationEvent.ToolCallDelta).count());
            failed(provider.mapStream(Flux.just(placeholder, first, last, new SseFrame.Done()), call, tools).collectList().block(WAIT),
                    "INVALID_TOOL_CALL");
        }
    }

    private static SseFrame.Data toolFrame(String proposal, String finish) {
        return new SseFrame.Data("""
                {"id":"response","model":"qwen4-max","choices":[{"index":0,"delta":{"tool_calls":[%s]},"finish_reason":%s}]}
                """.formatted(proposal, finish));
    }

    @Test
    public void invalidUsageAndUnexpectedThinkingAreRejectedRatherThanSilentlyOmitted() throws Exception {
        try (var rig = new Rig()) {
            rig.reply.set(Reply.sse(chunk("partial", "stop", "{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":6}") + DONE));
            failed(rig.run(), "INVALID_PROVIDER_USAGE");
            rig.reply.set(Reply.sse(chunk("partial", null, "null")
                    + chunk("ignored", "stop", "null").replace("\"content\":", "\"reasoning_content\":\"unexpected\",\"content\":") + DONE));
            assertEquals("partial", text(failed(rig.run(), "UNSUPPORTED_PROVIDER_OUTPUT").partialResult()));
        }
    }

    @Test
    public void leaseCapacityIsBoundedAndAReleasedHandleCannotBeReused() throws Exception {
        try (var rig = new Rig()) {
            var call = rig.call();
            var first = rig.runtime.acquire(rig.connection, call.runtime()).block(WAIT);
            var second = rig.runtime.acquire(rig.connection, call.runtime()).block(WAIT);
            assertThrows(GenerationException.class, () -> rig.runtime.acquire(rig.connection, call.runtime()).block(WAIT));
            rig.runtime.release(first).block(WAIT);
            assertThrows(GenerationException.class, first::handle);
            rig.runtime.release(second).block(WAIT);
            result(rig.run());
        }
    }

    @Test
    void openAiResponsesUsesControlledPostAndSeparatesSummaryFromAnswerAndBilling() throws Exception {
        try (var rig = new Rig(65536, 65536, false, false, 65536, false, true, true)) {
            var base = rig.call();
            var provider = new OpenAiResponsesProviderAdapter(GenerationJson.mapper(65536));
            var protocol = new OpenAiResponsesProtocolAdapter(GenerationJson.mapper(65536), rig.generation);
            var call = withGenerationOptions(base, base.binding(), new GenerationOptions(256, null, null, List.of(), "low"));
            var canonical = new ConnectionDefinition(rig.connection.definition(), "openai", protocol.definition(), OpenAiResponsesProviderAdapter.ENDPOINT,
                    rig.connection.credential(), rig.connection.state(), rig.connection.connectTimeout(), rig.connection.responseTimeout(), rig.connection.maxResponseBytes());
            assertTrue(provider.supportsBinding(call.binding(), canonical));
            assertFalse(provider.supportsBinding(call.binding(), rig.connection));
            assertFalse(provider.supportsThinking(call.binding(), call.request().input().options(), true));
            assertThrows(GenerationException.class, () -> provider.mapRequest(withGenerationOptions(base, base.binding(),
                    new GenerationOptions(256, BigDecimal.ONE, null, List.of(), "low"))));
            assertThrows(GenerationException.class, () -> provider.mapRequest(withGenerationOptions(base, base.binding(),
                    new GenerationOptions(15, null, null, List.of()))));
            assertThrows(GenerationException.class, () -> provider.mapRequest(withGenerationOptions(base, base.binding(),
                    new GenerationOptions(256, null, null, List.of(), "bogus"))));

            rig.reply.set(Reply.sse(responsesDelta("response.reasoning_text.delta", "private")
                    + responsesDelta("response.reasoning_summary_text.delta", "摘要")
                    + responsesDelta("response.output_text.delta", "答")
                    + responsesTerminal("completed", null, "答案", true)));
            var lease = rig.runtime.acquire(rig.connection, call.runtime()).block(WAIT);
            List<GenerationSignal> signals;
            try {
                signals = provider.mapStream(protocol.exchange(provider.mapRequest(call), lease, call), call).collectList().block(WAIT);
            } finally {
                rig.runtime.release(lease).block(WAIT);
            }
            var summaries = signals.stream().filter(GenerationSignal.ThinkingText.class::isInstance)
                    .map(GenerationSignal.ThinkingText.class::cast).toList();
            assertEquals(List.of(new GenerationSignal.ThinkingText("摘要", com.arte.ai.pojo.thinking.ThinkingContracts.BlockKind.SUMMARY)), summaries);
            var result = result(signals.stream().filter(signal -> !(signal instanceof GenerationSignal.ThinkingText)).toList());
            assertEquals("答案", text(result));
            assertEquals(new Usage(Usage.Basis.PROVIDER_REPORTED, 3L, 5L, 8L), result.usage());
            var payload = GenerationJson.mapper(65536).readTree(rig.requestBody.get());
            assertEquals("/v1/responses", rig.requestPath.get());
            assertEquals("Bearer test-token-one", rig.requestAuth.get());
            assertEquals(OpenAiResponsesProviderAdapter.MODEL, payload.path("model").asString());
            assertEquals(256, payload.path("max_output_tokens").asInt());
            assertEquals("auto", payload.path("reasoning").path("summary").asString());
            assertEquals("low", payload.path("reasoning").path("effort").asString());
            assertFalse(payload.path("store").asBoolean());
            assertFalse(payload.has("previous_response_id") || payload.has("tools") || payload.has("include"));
            assertEquals(1, rig.requests.get());
        }
    }

    @Test
    void openAiCompatibleResponsesUsesTheReviewedModelForRequestsAndResults() throws Exception {
        try (Rig rig = new Rig(65536, 65536, false, false, 65536, false, false, true)) {
            String model = "gpt-6-astra";
            JsonMapper json = GenerationJson.mapper(65536);
            OpenAiResponsesProviderAdapter provider = OpenAiResponsesProviderAdapter.compatible(json);
            OpenAiResponsesProtocolAdapter protocol = new OpenAiResponsesProtocolAdapter(json, rig.generation);
            GatewayCall<GenerationRequest> base = rig.call();
            ResolvedBinding binding = new ResolvedBinding(base.binding().definition(), base.binding().capability(),
                    base.binding().connection(), model, base.binding().contextWindowTokens(), base.binding().rate());
            GatewayCall<GenerationRequest> call = withGenerationOptions(base, binding, new GenerationOptions(64, null, null, List.of()));
            ConnectionDefinition reviewed = new ConnectionDefinition(rig.connection.definition(), provider.providerId(), protocol.definition(),
                    URI.create("https://gateway.example.test:58317/v1"), rig.connection.credential(), rig.connection.state(),
                    rig.connection.connectTimeout(), rig.connection.responseTimeout(), rig.connection.maxResponseBytes());
            ConnectionDefinition insecure = new ConnectionDefinition(reviewed.definition(), reviewed.providerId(), reviewed.protocol(),
                    URI.create("http://gateway.example.test:58317/v1"), reviewed.credential(), reviewed.state(),
                    reviewed.connectTimeout(), reviewed.responseTimeout(), reviewed.maxResponseBytes());
            assertTrue(provider.supportsBinding(binding, reviewed));
            assertTrue(OpenAiResponsesProviderAdapter.supportsProbe(reviewed, model));
            assertFalse(OpenAiResponsesProviderAdapter.supportsProbe(insecure, model));
            assertFalse(new OpenAiResponsesProviderAdapter(json).supportsBinding(binding, reviewed));
            assertNull(provider.thinking(binding));

            rig.reply.set(Reply.sse(responsesDelta("response.output_text.delta", "OK")
                    + responsesTerminal("completed", null, "OK", true).replace(OpenAiResponsesProviderAdapter.MODEL, model)));
            ConnectionRuntime.Lease<HttpConnectionRuntime.Handle> lease = rig.runtime.acquire(rig.connection, call.runtime()).block(WAIT);
            List<GenerationSignal> signals;
            try {
                signals = provider.mapStream(protocol.exchange(provider.mapRequest(call), lease, call), call).collectList().block(WAIT);
            } finally {
                rig.runtime.release(lease).block(WAIT);
            }
            ModelResult answer = result(signals);
            assertEquals("OK", text(answer));
            assertEquals(new ModelResult.ModelIdentity(provider.providerId(), model, null), answer.model());
            assertEquals(new Usage(Usage.Basis.PROVIDER_REPORTED, 3L, 5L, 8L), answer.usage());
            JsonNode payload = json.readTree(rig.requestBody.get());
            assertEquals("/v1/responses", rig.requestPath.get());
            assertEquals(model, payload.path("model").asString());
            assertFalse(payload.has("reasoning") || payload.has("truncation"));
            assertFalse(payload.path("store").asBoolean());
            failed(provider.mapStream(Flux.just(responseFrame("completed", null, "OK", true)), call)
                    .collectList().block(WAIT), "UNEXPECTED_PROVIDER_MODEL");
        }
    }

    @Test
    void openAiGpt62SolUsesReasoningWithoutSamplingParameters() throws Exception {
        try (var rig = new Rig(65536, 65536, false, false, 65536, false, false, true)) {
            var provider = OpenAiResponsesProviderAdapter.compatible(GenerationJson.mapper(65536));
            var base = rig.call();
            var binding = new ResolvedBinding(base.binding().definition(), base.binding().capability(),
                    base.binding().connection(), "gpt-6.2-sol", 1_050_000L, base.binding().rate());
            var options = new GenerationOptions(128, new java.math.BigDecimal("0.5"), new java.math.BigDecimal("0.9"), List.of());

            var request = provider.mapRequest(withGenerationOptions(base, binding, options));

            assertEquals("gpt-6.2-sol", request.model());
            assertEquals("low", request.reasoning().effort());
            assertNull(request.temperature());
            assertNull(request.topP());
        }
    }

    @Test
    void openAiResponsesRequiresTerminalEvidenceAndKeepsMissingUsageUnknown() throws Exception {
        try (var rig = new Rig(65536, 65536, false, false, 65536, false, true, true)) {
            var base = rig.call();
            var provider = new OpenAiResponsesProviderAdapter(GenerationJson.mapper(65536));
            var call = withGenerationOptions(base, base.binding(), new GenerationOptions(256, null, null, List.of()));
            assertEquals("none", provider.mapRequest(call).reasoning().effort());
            assertNull(provider.mapRequest(call).reasoning().summary());
            var delta = new SseFrame.Data("{\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}");
            var disconnected = failed(provider.mapStream(Flux.just(delta, new SseFrame.Done()), call).collectList().block(WAIT),
                    "MISSING_GENERATION_TERMINAL");
            assertEquals(ExecutionError.Certainty.UNKNOWN, disconnected.error().certainty());
            assertEquals("partial", text(disconnected.partialResult()));
            var incomplete = result(provider.mapStream(Flux.just(responseFrame("incomplete", "max_output_tokens", "partial", true)), call)
                    .collectList().block(WAIT));
            assertEquals(ModelResult.FinishReason.LENGTH, incomplete.finishReason());
            assertFalse(incomplete.complete());
            assertEquals(5L, incomplete.usage().outputTokens());
            var completed = provider.mapStream(Flux.just(responseFrame("completed", null, "final", false)), call).collectList().block(WAIT);
            assertTrue(result(completed).complete());
            assertEquals(Usage.unknown(), result(completed).usage());
            assertTrue(completed.stream().noneMatch(GenerationSignal.ThinkingText.class::isInstance));
            var retryable = provider.mapStream(Flux.error(GenerationException.http(429)), call).collectList().block(WAIT);
            assertTrue(failed(retryable, "PROVIDER_HTTP_429").error().retryable());
            var afterSend = provider.mapStream(Flux.error(GenerationException.http(500)), call).collectList().block(WAIT);
            assertEquals(ExecutionError.Certainty.UNKNOWN, failed(afterSend, "PROVIDER_HTTP_500").error().certainty());
        }
    }

    private static String responsesDelta(String type, String text) {
        return "data: " + GenerationJson.mapper(65536).writeValueAsString(Map.of("type", type, "delta", text)) + "\n\n";
    }

    private static String responsesTerminal(String status, String reason, String text, boolean withUsage) {
        return "data: " + responseFrame(status, reason, text, withUsage).json() + "\n\n";
    }

    private static SseFrame.Data responseFrame(String status, String reason, String text, boolean withUsage) {
        var response = new java.util.HashMap<String, Object>();
        response.put("id", "resp_fixture");
        response.put("model", OpenAiResponsesProviderAdapter.MODEL);
        response.put("status", status);
        response.put("output", List.of(
                Map.of("type", "reasoning", "summary", List.of(Map.of("type", "summary_text", "text", "摘要"))),
                Map.of("type", "message", "role", "assistant", "content", List.of(Map.of("type", "output_text", "text", text)))));
        if (reason != null) response.put("incomplete_details", Map.of("reason", reason));
        if (withUsage) response.put("usage", Map.of("input_tokens", 3, "output_tokens", 5, "total_tokens", 8,
                "output_tokens_details", Map.of("reasoning_tokens", 4)));
        return new SseFrame.Data(GenerationJson.mapper(65536).writeValueAsString(Map.of("type", "response." + status, "response", response)));
    }

    @Test
    public void rejectedExecutionOptionsFailBeforeNetworkAndDoNotImplyRemoteExecution() throws Exception {
        try (var rig = new Rig()) {
            var valid = rig.call();
            var request = new InvocationRequest<>(valid.request().capability(), valid.request().binding(), valid.request().kind(),
                    valid.request().input(), new ExecutionOptions(valid.request().options().deadline(), 2, 4096, 1, 1, Duration.ofSeconds(8)),
                    valid.request().context());
            var call = new GatewayCall<>(request, valid.binding(), valid.attempt(), valid.runtime());
            var failure = failed(rig.gateway.generate(call).collectList().block(WAIT), "GENERATION_PREFLIGHT_REJECTED");
            assertEquals(ExecutionError.SideEffect.NONE, failure.error().sideEffect());
            assertEquals(0, rig.requests.get());
            assertEquals(0, rig.credentialReads.get());
        }
    }

    @Test
    public void policyTightenedAtHttpExchangePreventsCredentialReadAndNetworkAndIsProvenUnsent() throws Exception {
        try (var rig = new Rig(65536, 65536, false, true)) {
            var failure = failed(rig.run(), "AI_EXECUTION_LIMIT_EXCEEDED");
            assertEquals(ExecutionError.SideEffect.NONE, failure.error().sideEffect());
            assertEquals(ExecutionError.Certainty.KNOWN, failure.error().certainty());
            assertEquals(0, rig.requests.get());
            assertEquals(0, rig.credentialReads.get());
        }
    }

    @Test
    public void aSingleLeaseCannotTransmitASecondHttpRequest() throws Exception {
        try (var rig = new Rig()) {
            var call = rig.call();
            var provider = new DeepSeekGenerationProviderAdapter(rig.properties.capabilities(), GenerationJson.mapper(65536));
            var protocol = new ChatCompletionsSseProtocolAdapter<DeepSeekWire.Request>(GenerationJson.mapper(65536), rig.generation);
            var lease = rig.runtime.acquire(rig.connection, call.runtime()).block(WAIT);
            try {
                protocol.exchange(provider.mapRequest(call), lease, call).collectList().block(WAIT);
                assertThrows(GenerationException.class, () -> protocol.exchange(provider.mapRequest(call), lease, call).collectList().block(WAIT));
                assertEquals(1, rig.requests.get());
            } finally {
                rig.runtime.release(lease).block(WAIT);
            }
        }
    }
}
