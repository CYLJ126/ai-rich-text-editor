package com.arte.ainew.admission;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.execution.*;
import com.arte.ainew.application.gateway.DefaultModelGateway;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionError;
import com.arte.ainew.common.execution.ExecutionEvent;
import com.arte.ainew.config.ChatCompletionsSseOptions;
import com.arte.ainew.config.HttpRuntimeOptions;
import com.arte.ainew.config.NewAiEventProperties;
import com.arte.ainew.config.NewAiExecutionProperties;
import com.arte.ainew.context.ExecutionContextFactory;
import com.arte.ainew.infrastructure.http.*;
import com.arte.ainew.infrastructure.provider.qwen.QwenGenerationProviderAdapter;
import com.arte.ainew.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ainew.pojo.budget.BudgetCommands;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.budget.BudgetSettlement;
import com.arte.ainew.pojo.budget.Money;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.control.ControlConfiguration;
import com.arte.ainew.pojo.control.ResolvedBinding;
import com.arte.ainew.pojo.execution.*;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.GenerationEvent;
import com.arte.ainew.pojo.generation.GenerationSignal;
import com.arte.ainew.pojo.generation.ModelResult;
import com.arte.ainew.pojo.model.ModelDrafts;
import com.arte.ainew.spi.adapter.GenerationRoute;
import com.arte.ainew.spi.credential.ConnectionCredentialResolver;
import com.arte.ainew.spi.persistence.ExecutionEventStore;
import com.arte.ainew.spi.persistence.ExecutionOutboxStore;
import com.arte.ainew.testing.TestAiConfiguration;
import com.arte.ainew.testing.TestAuthorizationResolver;
import com.arte.ainew.web.ConversationExceptionHandler;
import com.arte.ainew.web.ConversationHttpContext;
import com.arte.ainew.web.NewAiHttpContext;
import com.arte.ainew.web.controller.NewAiChatController;
import com.arte.ainew.web.controller.NewAiConversationController;
import com.arte.ainew.web.controller.NewAiInvocationController;
import com.arte.ainew.web.request.InvocationRequests;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.FluxExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * WebFlux、隔离 H2、真实派发及结果事件存储。真实千问调用需显式开启。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/7 15:24 ✾
 */
public class InvocationHttpIntegrationTest {
    private static final String STATUS = "/ai-new/invocation/getInvocationStatus";
    private static final String RESULT = "/ai-new/invocation/getInvocationResult";
    private static final String EVENTS = "/ai-new/invocation/invocationEvent";
    private static final Map<String, String> SCOPE = Map.of("tenantId", "tenant", "workspaceId", "workspace");
    private static final String OUTPUT = "你好 世界\n  保留空白  ";
    private final JsonMapper json = JsonMapper.builder().build();
    private final com.arte.ainew.application.execution.LiveTextNotifier liveText = new com.arte.ainew.application.execution.LiveTextNotifier();
    private volatile reactor.core.publisher.Sinks.One<Void> outputGate;
    private final AtomicInteger modelCalls = new AtomicInteger();
    private JdbcTemplate jdbc;
    private Scheduler database;
    private Scheduler timer;
    private AdmissionFixture fixture;
    private InvocationDispatchWorker worker;
    private LocalValidatorFactoryBean validator;
    private WebTestClient client;
    private Authentication authentication;
    private boolean clearAfterRequestCapture;
    private String mode = "success";
    private reactor.core.publisher.Sinks.Many<GenerationSignal> controlled;
    private final CountDownLatch gatewaySubscribed = new CountDownLatch(1);
    private LocalExecutionEventNotifier notifier;
    private ExecutionEventPublisher publisher;
    private DefaultExecutionEventService eventService;
    private com.arte.ainew.spi.persistence.ThinkingSnapshotStore thinkingSnapshots;
    private final AtomicBoolean thinkingReadable = new AtomicBoolean(true);
    private final AtomicInteger wakeups = new AtomicInteger();

    private HttpConnectionRuntime qwenRuntime;

    private static TestAiConfiguration qwenProperties(boolean max) {
        var base = AdmissionFixture.properties();
        var original = base.capabilities().getFirst();
        var features = EnumSet.copyOf(original.features());
        features.add(CapabilityDescriptor.Feature.THINKING);
        features.add(CapabilityDescriptor.Feature.USAGE_REPORTING);
        var capability = new CapabilityDescriptor(original.definition(), original.kind(), original.inputSchema(), original.outputSchema(),
                features, original.sideEffect(), original.availability());
        var binding = new ResolvedBinding(AdmissionFixture.BINDING, capability, AdmissionFixture.CONNECTION,
                max ? QwenGenerationProviderAdapter.QWEN4_MAX : QwenGenerationProviderAdapter.MODEL, 1024L, AdmissionFixture.RATE);
        var old = base.connections().getFirst();
        var connection = new ConnectionDefinition(old.definition(), "qwen", ChatCompletionsSseProtocolAdapter.DEFINITION,
                max ? QwenGenerationProviderAdapter.QWEN4_MAX_ENDPOINT : QwenGenerationProviderAdapter.ENDPOINT,
                old.credential(), old.state(), old.connectTimeout(), old.responseTimeout(), 1_048_576);
        return new TestAiConfiguration(base.enabled(), base.dataSourceBean(), base.releaseRef(), base.persistence(), base.limits(),
                base.grants(), List.of(capability), List.of(binding), List.of(connection), base.rates(), base.budgets());
    }

    @BeforeEach
    public void setup(TestInfo testInfo) {
        boolean max = testInfo.getTags().contains("qwen4-max-live");
        boolean qwenLive = max || testInfo.getTags().contains("qwen-live");
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("arte-ai-new-ddl-mysql.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        database = Schedulers.newBoundedElastic(4, 128, "invocation-http-db");
        timer = Schedulers.newSingle("invocation-http-timer");
        thinkingSnapshots = new com.arte.ainew.persistence.mybatis.JdbcThinkingSnapshotStore(
                dataSource, new JacksonExecutionRecordCodec(), database);
        notifier = new LocalExecutionEventNotifier();
        fixture = new AdmissionFixture(dataSource, database, new JacksonExecutionRecordCodec(),
                qwenLive ? qwenProperties(max) : AdmissionFixture.properties(), () -> {
                    wakeups.incrementAndGet();
                    notifier.wakePublisher();
                });
        fixture.initializeBudget("alice");
        var authorization = authorization(fixture.properties, Clock.systemUTC());
        DefaultModelGateway qwenGateway;
        if (qwenLive) {
            String key = System.getenv("ARTE_QWEN_TEST_KEY");
            var connection = fixture.properties.connections().getFirst();
            var egress = new HttpEgressPolicy(() -> List.of(URI.create("https://" + connection.endpoint().getHost())));
            var probe = new HttpModelConnectionValidator(1, egress).validate(new ModelDrafts.Probe(connection,
                    fixture.properties.bindings().getFirst().remoteOperation(), key)).block(Duration.ofSeconds(20));
            assertEquals(new ModelDrafts.ProbeResult(true, "MODEL_FOUND"), probe);
            qwenRuntime = new HttpConnectionRuntime(fixture.catalog::resolveConnection, authorization,
                    (reference, current) -> Mono.just(new ConnectionCredentialResolver.BearerCredential(key)),
                    new HttpRuntimeOptions(2, 4, 4, Duration.ofSeconds(10), 65536), Clock.systemUTC(), egress);
            var providerJson = GenerationJson.mapper(65536);
            qwenGateway = new DefaultModelGateway(fixture.catalog, fixture.catalog, fixture.catalog::resolveConnection,
                    List.of(new GenerationRoute<>(new QwenGenerationProviderAdapter(providerJson),
                            new ChatCompletionsSseProtocolAdapter<>(providerJson, new ChatCompletionsSseOptions(65536, 65536, null)),
                            qwenRuntime)), Clock.systemUTC());
        } else {
            qwenGateway = null;
        }
        var settings = new NewAiExecutionProperties(true, false, 4, Duration.ofSeconds(1),
                Duration.ofMinutes(1), Duration.ofMinutes(1), Duration.ofDays(1));
        var previewStore = new com.arte.ainew.spi.persistence.ExecutionEventStore() {
            public Mono<StoreOutcome<List<ExecutionEvent<?>>>> appendBatch(ExecutionCommands.Append command) {
                return Mono.defer(() -> (outputGate == null ? Mono.<Void>empty() : outputGate.asMono())
                        .then(fixture.executions.appendBatch(command)));
            }

            public Mono<StoreOutcome<Page>> replay(ExecutionOwner owner, ExecutionEvent.Cursor cursor, int limit) {
                return fixture.executions.replay(owner, cursor, limit);
            }

            public Mono<StoreOutcome<ExecutionEvent.Cursor>> discardThrough(ExecutionOwner owner, String id, long sequence) {
                return fixture.executions.discardThrough(owner, id, sequence);
            }
        };
        var dispatcher = new GenerationDispatcher(authorization, fixture.catalog, fixture.catalog, fixture.catalog.readAdapter(), fixture.catalog.policyProvider(), fixture.catalog.admissionGuard(), fixture.executions, previewStore, fixture.executions, fixture.payloads, fixture.payloads, fixture.executions, call -> Flux.defer(() -> {
                    modelCalls.incrementAndGet();
            if (qwenGateway != null) return qwenGateway.generate(call);
                    if (mode.equals("controlled")) {
                        gatewaySubscribed.countDown();
                        return controlled.asFlux();
                    }
                    boolean complete = mode.equals("success");
                    var usage = complete ? new Usage(Usage.Basis.PROVIDER_REPORTED, 3L, 2L, 5L) : Usage.unknown();
                    var result = new ModelResult("test-result", new ModelResult.ModelIdentity("test-provider", "test-model", null),
                            List.of(new ChatMessage("answer", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text(OUTPUT)), List.of(), null)),
                            complete ? ModelResult.FinishReason.STOP : ModelResult.FinishReason.LENGTH, complete, null, usage, List.of());
                    GenerationSignal terminal = mode.equals("unknown")
                            ? new GenerationSignal.Failure(new ExecutionError("STREAM_INTERRUPTED", ExecutionError.Phase.INVOCATION,
                            false, ExecutionError.SideEffect.POSSIBLE, ExecutionError.Certainty.UNKNOWN, "safe-correlation"), usage, result)
                            : new GenerationSignal.Result(result);
                    return Flux.just(new GenerationSignal.Delta(new GenerationEvent.TextDelta(OUTPUT)), terminal);
        }), fixture.properties.deployment(), settings, Clock.systemUTC(), liveText).thinkingSnapshots(thinkingSnapshots);
        var coordinator = new DefaultInvocationCoordinator(fixture.coordinator, dispatcher, fixture.executions, null);
        publisher = new ExecutionEventPublisher(fixture.executions, notifier, settings, timer);
        worker = new InvocationDispatchWorker(fixture.executions, fixture.executions, coordinator, settings, timer);
        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        configureHttp(fixture.properties, Clock.systemUTC());
        login("alice");
    }

    private AdmissionAuthorization authorization(TestAiConfiguration properties, Clock clock) {
        return com.arte.ainew.testing.TestAuthorizations.create(new TestAuthorizationResolver(properties), properties, clock);
    }

    private void configureHttp(TestAiConfiguration properties, Clock clock) {
        var factory = new ExecutionContextFactory(new TestAuthorizationResolver(properties), clock);
        var http = new NewAiHttpContext(factory, properties.deployment());
        var authorization = authorization(properties, clock);
        eventService = new DefaultExecutionEventService(authorization, fixture.executions, fixture.executions, fixture.payloads, notifier, clock,
                new InvocationBudgetStatusResolver(fixture.executions, fixture.executions), liveText,
                (owner, invocations) -> Mono.just(thinkingReadable.get() ? Set.copyOf(invocations.keySet()) : Set.of()),
                fixture.executions, fixture.payloads).thinkingSnapshots(thinkingSnapshots, null, fixture.executions);
        client = WebTestClient.bindToController(
                new NewAiConversationController(fixture.conversations, new ConversationHttpContext(http, properties.deployment())),
                new NewAiChatController(fixture.chat, fixture.catalog, http, properties.deployment()),
                new NewAiInvocationController(new DefaultExecutionControl(authorization, fixture.executions, fixture.coordinator), eventService, http, properties.deployment(), new InvocationBudgetStatusResolver(fixture.executions, fixture.executions), new com.arte.ainew.application.conversation.ConversationExecutionPolicy(fixture.executions)))
                .controllerAdvice(new ConversationExceptionHandler()).validator(validator)
                .webFilter((exchange, chain) -> {
                    Authentication captured = authentication;
                    if (clearAfterRequestCapture) authentication = null;
                    return chain.filter(exchange.mutate().principal(Mono.justOrEmpty(captured)).build());
                }).configureClient().responseTimeout(Duration.ofSeconds(10)).build();
    }

    @AfterEach
    public void cleanup() {
        authentication = null;
        if (worker != null) worker.stop();
        if (publisher != null) publisher.stop();
        if (validator != null) validator.close();
        if (qwenRuntime != null) qwenRuntime.close();
        jdbc.execute("DROP ALL OBJECTS");
        database.dispose();
        timer.dispose();
    }

    private void login(String name) {
        authentication = UsernamePasswordAuthenticationToken.authenticated(name, "unused", List.of());
    }

    private WebTestClient.RequestBodySpec post(String path) {
        return client.post().uri(path).contentType(MediaType.APPLICATION_JSON).header("Accept-Language", "en");
    }

    private JsonNode send(String path, Map<String, ?> request, int status) {
        return read(post(path).accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON).bodyValue(request), status);
    }

    private JsonNode read(WebTestClient.RequestHeadersSpec<?> request, int status) {
        var result = request.exchange().expectBody().returnResult();
        assertEquals(status, result.getStatus().value());
        assertEquals(MediaType.APPLICATION_JSON, result.getResponseHeaders().getContentType());
        return json.readTree(result.getResponseBody());
    }

    private FluxExchangeResult<byte[]> watch(Map<String, ?> request) {
        return post("/ai-new/invocation/watchInvocation").accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
                .bodyValue(request).exchange()
                .expectStatus().isOk().expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                .returnResult(byte[].class);
    }

    private JsonNode cancelHttp(String id, String key, int status) {
        return read(post("/ai-new/invocation/cancelInvocation").header("Idempotency-Key", key).bodyValue(query(id)), status);
    }

    @Test
    public void cancelHttpPersistsCommandAndReplaysTheOriginalReceipt() throws Exception {
        var id = submit();
        var receipt = cancelHttp(id, "cancel-key", 202).path("data");
        assertEquals("ACCEPTED", receipt.path("outcome").asString());
        assertEquals("CANCEL", receipt.path("command").asString());
        assertEquals(id, receipt.path("executionId").asString());
        assertEquals(receipt, cancelHttp(id, "cancel-key", 202).path("data"));
        assertEquals("CANCELLED", send(STATUS, query(id), 200).path("data").path("state").asString());
        assertEquals("ALREADY_TERMINAL", cancelHttp(id, "new-key", 200).path("data").path("outcome").asString());
        dispatch();
        assertEquals(0, modelCalls.get());
    }

    @Test
    public void cancelHttpChecksIdentityAndRequiresIdempotencyKey() throws Exception {
        var id = submit();
        login("bob");
        cancelHttp(id, "foreign", 404);
        cancelHttp("missing", "missing", 404);
        login("alice");
        read(post("/ai-new/invocation/cancelInvocation").bodyValue(query(id)), 400);
        cancelHttp(id, " ", 400);
        assertEquals("ACCEPTED", send(STATUS, query(id), 200).path("data").path("state").asString());
    }

    private String submit() throws Exception {
        return submit("private user input");
    }

    private String submit(String text) throws Exception {
        var created = read(post("/ai-new/conversation/createConversation").header("Idempotency-Key", "create-" + UUID.randomUUID())
                .bodyValue(Map.of("scope", SCOPE, "title", "HTTP invocation")), 200);
        var conversationId = created.path("data").path("conversationId").asString();
        var request = Map.of("scope", SCOPE, "conversationId", conversationId, "expectedVersion", 0,
                "text", text, "capability", AdmissionFixture.CAP, "binding", AdmissionFixture.BINDING,
                "budgetRef", "alice-budget", "maxInputTokens", 768,
                "generationOptions", Map.of("maxOutputTokens", 128, "stopSequences", List.of()), "timeoutSeconds", 60);
        var accepted = read(post("/ai-new/chat/turnsForChat").header("Idempotency-Key", "submit-" + UUID.randomUUID())
                .bodyValue(request), 202);
        return accepted.path("data").path("invocationId").asString();
    }

    private String submitThinking() {
        return submitThinking("private input", "high", 128);
    }

    private String submitThinking(String text, String effort, int maxOutputTokens) {
        var created = read(post("/ai-new/conversation/createConversation").header("Idempotency-Key", "create-thinking")
                .bodyValue(Map.of("scope", SCOPE, "title", "HTTP thinking")), 200);
        String conversationId = created.path("data").path("conversationId").asString();
        var context = fixture.context("alice", "submit-thinking");
        var msg = new ChatMessage("question", ChatMessage.Role.USER, List.of(new ChatMessage.Text(text)), List.of(), null);
        var selection = new com.arte.ainew.pojo.context.ContextRequest(List.of(msg), null, List.of(), List.of(), null,
                new com.arte.ainew.pojo.context.ContextBudget(1024, 768, maxOutputTokens, 0),
                com.arte.ainew.pojo.context.ContextRequest.HistoryMode.DEFAULT, null);
        var request = new com.arte.ainew.pojo.entry.EntryRequests.Chat(conversationId, 0, null, null,
                selection, AdmissionFixture.CAP, AdmissionFixture.BINDING,
                new com.arte.ainew.pojo.generation.GenerationOptions(maxOutputTokens, null, null, List.of(), effort),
                new ExecutionOptions(context.deadline(), 1, fixture.properties.limits().maxOutputBytes(), 0, 0, fixture.properties.limits().maximumTimeout()));
        return fixture.chat.prepareCommand(request, context, "thinking-turn", null).flatMap(fixture.coordinator::submit)
                .block(AdmissionFixture.TIMEOUT).executionId();
    }

    @Test
    @Tag("qwen-live")
    @EnabledIfEnvironmentVariable(named = "ARTE_QWEN_TEST_KEY", matches = ".+")
    public void liveQwenPersistsTextAndThinkingAndReplaysOnlyToAuthorizedReaders() throws Exception {
        verifyLiveQwen(QwenGenerationProviderAdapter.MODEL, "on");
    }

    @Test
    @Tag("qwen4-max-live")
    @EnabledIfEnvironmentVariable(named = "ARTE_QWEN_TEST_KEY", matches = ".+")
    public void liveQwen4MaxPersistsTextAndThinkingAndReplaysOnlyToAuthorizedReaders() throws Exception {
        verifyLiveQwen(QwenGenerationProviderAdapter.QWEN4_MAX, "low");
    }

    private void verifyLiveQwen(String model, String effort) throws Exception {
        var plain = submit("Reply with the number 42. Output only the number.");
        var thought = submitThinking("Compute 6 times 7. Give only the final number.", effort, 256);
        assertEquals(2, worker.pollOnce().block(Duration.ofSeconds(90)));

        for (var id : List.of(plain, thought)) {
            var status = send(STATUS, query(id), 200).path("data");
            assertEquals("SUCCEEDED", status.path("state").asString(), status.toString());
            assertEquals("SETTLED", status.path("budgetState").asString());
            var answer = send(RESULT, query(id), 200).path("data").path("result").path("value");
            assertEquals(model, answer.path("model").path("modelId").asString());
            assertTrue(answer.path("outputs").get(0).path("content").get(0).path("text").asString().contains("42"));
            int tokens = answer.path("usage").path("outputTokens").asInt();
            assertTrue(tokens > 0 && tokens <= (id.equals(plain) ? 128 : 256));
        }

        var thinkingEndpoint = "/ai-new/invocation/getInvocationThinking";
        assertEquals("DISABLED", send(thinkingEndpoint, query(plain), 200).path("data").path("state").asString());
        var block = send(thinkingEndpoint, query(thought), 200).path("data").path("snapshot").path("blocks").get(0);
        assertNotNull(block);
        String reasoning = block.path("text").asString();
        assertFalse(reasoning.isBlank());
        assertFalse(send(RESULT, query(thought), 200).toString().contains(json.writeValueAsString(reasoning)));
        var reconnect = watchThinking(thought).collectList().block(Duration.ofSeconds(10));
        assertTrue(json.readTree(reconnect.getFirst().data()).path("reset").asBoolean());
        assertTrue(json.readTree(reconnect.getLast().data()).path("terminal").asBoolean());
        thinkingReadable.set(false);
        send(thinkingEndpoint, query(thought), 403);
        assertEquals(2, modelCalls.get());
    }

    @Test
    public void thinkingStreamsBeforeAnswerReconnectsAndStopsOnRevocation() throws Exception {
        mode = "controlled";
        controlled = reactor.core.publisher.Sinks.many().unicast().onBackpressureBuffer();
        String id = submitThinking();
        var work = worker.pollOnce().toFuture();
        try {
            assertTrue(gatewaySubscribed.await(5, TimeUnit.SECONDS));
            controlled.tryEmitNext(new GenerationSignal.ThinkingText("私有思考😀"));
            var firstDelta = watchThinking(id).filter(frame -> "thinking-delta".equals(frame.event()))
                    .next().block(Duration.ofSeconds(5));
            assertEquals("私有思考😀", json.readTree(firstDelta.data()).path("text").asString());
            assertFalse(work.isDone());

            var revoked = watchThinking(id).filter(frame -> "error".equals(frame.event())).next().toFuture();
            thinkingReadable.set(false);
            assertEquals(403, json.readTree(revoked.get(5, TimeUnit.SECONDS).data()).path("httpStatus").asInt());
            send("/ai-new/invocation/getInvocationThinking", query(id), 403);
            thinkingReadable.set(true);

            login("bob");
            send("/ai-new/invocation/getInvocationThinking", query(id), 404);
            login("alice");

            controlled.tryEmitNext(new GenerationSignal.ThinkingText(" 接续内容"));
            finishThinkingTestModel();
            assertEquals(1, work.get(5, TimeUnit.SECONDS));
            var view = send("/ai-new/invocation/getInvocationThinking", query(id), 200).path("data");
            assertEquals("COMPLETE", view.path("state").asString());
            assertTrue(view.path("terminal").asBoolean());
            assertEquals("私有思考😀 接续内容", view.path("snapshot").path("blocks").get(0).path("text").asString());
            var reconnect = watchThinking(id).collectList().block(Duration.ofSeconds(5));
            assertTrue(json.readTree(reconnect.getFirst().data()).path("reset").asBoolean());
            assertEquals("私有思考😀 接续内容", json.readTree(reconnect.get(1).data()).path("text").asString());
            assertTrue(json.readTree(reconnect.getLast().data()).path("terminal").asBoolean());
            assertFalse(send(RESULT, query(id), 200).toString().contains("私有思考"));
            assertFalse(send(EVENTS, replay(id, 0, 256), 200).toString().contains("私有思考"));
            assertEquals(1, modelCalls.get());
        } finally {
            work.cancel(true);
        }
    }

    @Test
    public void thinkingStorageFailurePreservesAnswerAndBudget() {
        mode = "controlled";
        controlled = reactor.core.publisher.Sinks.many().unicast().onBackpressureBuffer();
        String id = submitThinking();
        jdbc.execute("ALTER TABLE arte_ai_thinking_snapshot ADD CONSTRAINT reject_test_snapshot CHECK (version_no < 0)");
        controlled.tryEmitNext(new GenerationSignal.ThinkingText("missing"));
        finishThinkingTestModel();
        dispatch();
        var state = send(STATUS, query(id), 200).path("data");
        assertEquals("SUCCEEDED", state.path("state").asString());
        assertEquals("SETTLED", state.path("budgetState").asString());
        assertTrue(send(RESULT, query(id), 200).toString().contains("保留空白"));
        assertEquals("UNAVAILABLE", send("/ai-new/invocation/getInvocationThinking", query(id), 200)
                .path("data").path("state").asString());
        assertEquals(1, modelCalls.get());
    }

    private void finishThinkingTestModel() {
        var usage = new Usage(Usage.Basis.PROVIDER_REPORTED, 3L, 2L, 5L);
        var model = new ModelResult("thinking-test", new ModelResult.ModelIdentity("test-provider", "test-model", null),
                List.of(new ChatMessage("answer", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text(OUTPUT)), List.of(), null)),
                ModelResult.FinishReason.STOP, true, null, usage, List.of());
        controlled.tryEmitNext(new GenerationSignal.Delta(new GenerationEvent.TextDelta(OUTPUT)));
        controlled.tryEmitNext(new GenerationSignal.Result(model));
        controlled.tryEmitComplete();
    }

    private Flux<org.springframework.http.codec.ServerSentEvent<String>> watchThinking(String id) {
        return post("/ai-new/invocation/watchInvocationThinking").accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(query(id)).exchange().expectStatus().isOk()
                .returnResult(new org.springframework.core.ParameterizedTypeReference<org.springframework.http.codec.ServerSentEvent<String>>() {
                })
                .getResponseBody();
    }

    private Map<String, Object> query(String id) {
        var request = new LinkedHashMap<String, Object>();
        request.put("scope", SCOPE);
        request.put("invocationId", id);
        return request;
    }

    private Map<String, Object> replay(String id, long after, int limit) {
        var request = query(id);
        request.put("afterSequence", after);
        request.put("limit", limit);
        return request;
    }

    private void dispatch() {
        assertEquals(1, worker.pollOnce().block(Duration.ofSeconds(10)).intValue());
    }

    @Test
    public void idleWatchReauthorizesAndRevocationEndsItWithoutPeriodicEventQueries() throws Exception {
        var id = submit();
        var revoked = new AtomicBoolean();
        var reads = new AtomicInteger();
        var authorizations = new AtomicInteger();
        var resolver = new TestAuthorizationResolver(fixture.properties);
        var authorization = com.arte.ainew.testing.TestAuthorizations.create((name, tenant, workspace, scopes) -> Mono.defer(() ->
        {
            authorizations.incrementAndGet();
            return revoked.get() ? Mono.error(new AccessDeniedException("revoked")) : resolver.resolve(name, tenant, workspace, scopes);
        }), fixture.properties, Clock.systemUTC());
        ExecutionEventStore tracked = new ExecutionEventStore() {
            @Override
            public Mono<StoreOutcome<List<ExecutionEvent<?>>>> appendBatch(ExecutionCommands.Append command) {
                return fixture.executions.appendBatch(command);
            }

            @Override
            public Mono<StoreOutcome<Page>> replay(ExecutionOwner owner, ExecutionEvent.Cursor cursor, int limit) {
                reads.incrementAndGet();
                return fixture.executions.replay(owner, cursor, limit);
            }

            @Override
            public Mono<StoreOutcome<ExecutionEvent.Cursor>> discardThrough(ExecutionOwner owner, String invocationId, long through) {
                return fixture.executions.discardThrough(owner, invocationId, through);
            }
        };
        var service = new DefaultExecutionEventService(authorization, fixture.executions, tracked, fixture.payloads, notifier, Clock.systemUTC(), null, liveText);
        var first = new CountDownLatch(1);
        var ended = new CountDownLatch(1);
        var errors = new CopyOnWriteArrayList<Throwable>();
        var subscription = service.watchCombined(new ExecutionEvent.Cursor(id, 0), fixture.context("alice", "revocable-watch"))
                .subscribe(event -> first.countDown(), error -> {
                    errors.add(error);
                    ended.countDown();
                });
        try {
            assertTrue(first.await(5, TimeUnit.SECONDS));
            assertEquals(1, authorizations.get());
            assertEquals(1, liveText.subscriberCount());
            var message = fixture.executions.claim(com.arte.ainew.pojo.execution.OutboxMessage.Kind.EVENT,
                    "duplicate-publisher", Duration.ofMinutes(1), 1).block().getFirst();
            notifier.publish(message);
            notifier.publish(message);
            revoked.set(true);
            assertTrue(ended.await(13, TimeUnit.SECONDS));
            assertEquals(1, errors.size());
            assertTrue(errors.getFirst() instanceof AccessDeniedException);
            assertEquals(1, reads.get());
            assertEquals(2, authorizations.get());
            assertEquals(0, liveText.subscriberCount());
        } finally {
            subscription.dispose();
        }
    }

    @Test
    public void eventTransactionRollbackDoesNotWakePublisherOrExposeRunningState() throws Exception {
        var id = submit();
        jdbc.execute("ALTER TABLE arte_ai_outbox ADD CONSTRAINT reject_new_events CHECK (sequence_no < 2)");
        var invocation = fixture.executions.find(AdmissionFixture.owner("alice-id"), id).block();
        assertThrows(RuntimeException.class, () -> fixture.executions.createAttempt(new ExecutionCommands.CreateAttempt(
                new ExecutionCommands.Version(AdmissionFixture.owner("alice-id"), id, invocation.version()),
                "rollback-attempt", "worker", Duration.ofMinutes(1))).block());
        assertEquals(1, wakeups.get());
        assertEquals("ACCEPTED", fixture.executions.find(AdmissionFixture.owner("alice-id"), id).block().state().name());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_attempt", Long.class).longValue());
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_event", Long.class).longValue());
    }

    @Test
    public void slowWatchReceivesBudgetSettlementBeforeStreamCompletes() throws Exception {
        var id = submit();
        dispatch();
        var events = eventService.watch(new ExecutionEvent.Cursor(id, 0), fixture.context("alice", "slow-budget"))
                .delayElements(Duration.ofMillis(30)).collectList().block(Duration.ofSeconds(5));
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L), events.stream().map(ExecutionEvent::sequence).toList());
        assertEquals(new ExecutionPayload.BudgetChanged(com.arte.ainew.pojo.execution.InvocationBudgetState.SETTLED, 1, 2), events.getLast().payload());
    }

    @Test
    public void alreadyDeliveredTerminalCursorClosesWithoutWaitingForLease() throws Exception {
        var id = submit();
        dispatch();
        assertTrue(eventService.watch(new ExecutionEvent.Cursor(id, 6), fixture.context("alice", "caught-up"))
                .collectList().block(Duration.ofSeconds(2)).isEmpty());
    }

    @Test
    public void sseReplaysCommittedTextAndKeepsOtherPayloadsPrivate() throws Exception {
        var id = submit();
        dispatch();
        var request = query(id);
        request.put("afterSequence", 0);
        var stream = watch(request);
        assertEquals(StandardCharsets.UTF_8, stream.getResponseHeaders().getContentType().getCharset());
        assertEquals("no", stream.getResponseHeaders().getFirst("X-Accel-Buffering"));
        var frames = new ByteArrayOutputStream();
        stream.getResponseBody().doOnNext(frames::writeBytes).then().block(Duration.ofSeconds(5));
        var body = frames.toString(StandardCharsets.UTF_8);
        assertFalse(body.contains("\\u4f60"), body);
        assertTrue(body.contains("event:invocation"), body);
        assertTrue(body.contains("TERMINAL"), body);
        assertFalse(body.contains("private user input"));
        var notifications = Arrays.stream(body.split("\n")).filter(line -> line.startsWith("data:"))
                .map(line -> json.readTree(line.substring(5))).toList();
        assertEquals(OUTPUT, notifications.stream().filter(value -> value.path("kind").asString().equals("OUTPUT"))
                .map(value -> value.path("text").asString()).reduce("", String::concat));
        assertTrue(notifications.stream().filter(value -> !value.path("kind").asString().equals("OUTPUT"))
                .noneMatch(value -> value.has("text")));
        assertFalse(body.contains("authorization"));
        assertEquals(1, modelCalls.get());
    }

    @Test
    public void preparedWatchReusesImmediateQualificationAndRejectsASecondSubscription() throws Exception {
        var id = submit();
        var checks = new AtomicInteger();
        var resolver = new TestAuthorizationResolver(fixture.properties);
        var authorization = com.arte.ainew.testing.TestAuthorizations.create((name, tenant, workspace, scopes) -> {
            checks.incrementAndGet();
            return resolver.resolve(name, tenant, workspace, scopes);
        }, fixture.properties, Clock.systemUTC());
        var service = new DefaultExecutionEventService(authorization, fixture.executions, fixture.executions, fixture.payloads,
                notifier, Clock.systemUTC(), null, liveText);
        var prepared = service.prepareWatch(new ExecutionEvent.Cursor(id, 0), fixture.context("alice", "prepared-watch")).block();
        assertTrue(prepared.validation().successful());
        assertEquals(1, checks.get());
        var first = new CountDownLatch(1);
        var subscription = prepared.updates().subscribe(ignored -> first.countDown());
        try {
            assertTrue(first.await(5, TimeUnit.SECONDS));
            assertEquals(1, checks.get());
            assertEquals(1, liveText.subscriberCount());
            assertThrows(IllegalStateException.class, () -> prepared.updates().next().block(Duration.ofSeconds(1)));
        } finally {
            subscription.dispose();
        }
        assertEquals(0, liveText.subscriberCount());
    }

    @Test
    public void delayedPreparedWatchChecksQualificationAgainBeforeTextSubscription() throws Exception {
        var id = submit();
        var checks = new AtomicInteger();
        var revoked = new AtomicBoolean();
        var instant = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        var clock = new Clock() {
            public java.time.ZoneId getZone() {
                return java.time.ZoneOffset.UTC;
            }

            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            public java.time.Instant instant() {
                return instant.get();
            }
        };
        var resolver = new TestAuthorizationResolver(fixture.properties);
        var authorization = com.arte.ainew.testing.TestAuthorizations.create((name, tenant, workspace, scopes) -> {
            checks.incrementAndGet();
            return revoked.get() ? Mono.error(new AccessDeniedException("revoked")) : resolver.resolve(name, tenant, workspace, scopes);
        }, fixture.properties, clock);
        var service = new DefaultExecutionEventService(authorization, fixture.executions, fixture.executions, fixture.payloads,
                notifier, clock, null, liveText);
        var prepared = service.prepareWatch(new ExecutionEvent.Cursor(id, 0), fixture.context("alice", "delayed-watch")).block();
        revoked.set(true);
        instant.updateAndGet(value -> value.plusSeconds(2));
        assertThrows(AccessDeniedException.class, () -> prepared.updates().next().block(Duration.ofSeconds(1)));
        assertEquals(2, checks.get());
        assertEquals(0, liveText.subscriberCount());
    }

    @Test
    public void liveTextReachesBrowserWhileOutputTransactionAndEventPublisherAreBlocked() throws Exception {
        mode = "controlled";
        controlled = reactor.core.publisher.Sinks.many().unicast().onBackpressureBuffer();
        outputGate = reactor.core.publisher.Sinks.one();
        var id = submit();
        var request = query(id);
        request.put("afterSequence", 0);
        var frames = new ByteArrayOutputStream();
        var streaming = watch(request).getResponseBody().doOnNext(frames::writeBytes).then().toFuture();
        java.util.concurrent.CompletableFuture<Integer> work = null;
        try {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (liveText.subscriberCount() == 0 && System.nanoTime() < end) Thread.sleep(5);
            assertEquals(1, liveText.subscriberCount());
            work = worker.pollOnce().toFuture();
            assertTrue(gatewaySubscribed.await(5, TimeUnit.SECONDS));
            controlled.tryEmitNext(new GenerationSignal.Delta(new GenerationEvent.TextDelta("你")));
            controlled.tryEmitNext(new GenerationSignal.Delta(new GenerationEvent.TextDelta(OUTPUT.substring(1))));
            end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!frames.toString(StandardCharsets.UTF_8).contains("保留空白")
                    && System.nanoTime() < end) Thread.sleep(5);
            var body = frames.toString(StandardCharsets.UTF_8);
            assertTrue(body.contains("event:text-delta"), body);
            assertTrue(body.contains("保留空白"), body);
            assertTrue(body.contains("\"offset\":1"), body);
            assertFalse(body.contains("\"kind\":\"OUTPUT\""), body);
            assertFalse(work.isDone());
            assertTrue(fixture.executions.replay(AdmissionFixture.owner("alice-id"), new ExecutionEvent.Cursor(id, 0), 256).block()
                    .value().events().stream().noneMatch(event -> event.kind() == ExecutionEvent.Kind.OUTPUT));
            outputGate.tryEmitEmpty();
            var model = new ModelResult("controlled", new ModelResult.ModelIdentity("test-provider", "test-model", null),
                    List.of(new ChatMessage("answer", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text(OUTPUT)), List.of(), null)),
                    ModelResult.FinishReason.STOP, true, null, new Usage(Usage.Basis.PROVIDER_REPORTED, 3L, 2L, 5L), List.of());
            controlled.tryEmitNext(new GenerationSignal.Result(model));
            controlled.tryEmitComplete();
            assertEquals(1, work.get(5, TimeUnit.SECONDS).intValue());
            publisher.pollOnce().block();
            streaming.get(5, TimeUnit.SECONDS);
            assertEquals(0, liveText.subscriberCount());
            assertEquals("SUCCEEDED", send(STATUS, query(id), 200).path("data").path("state").asString());
            assertEquals(1, modelCalls.get());
        } finally {
            outputGate.tryEmitEmpty();
            if (work != null) work.cancel(true);
            streaming.cancel(true);
        }
    }

    @Test
    public void sseShowsFirstAndSparseTextBeforeModelFinishesAndReplaysBySequence() throws Exception {
        mode = "controlled";
        controlled = reactor.core.publisher.Sinks.many().unicast().onBackpressureBuffer();
        var id = submit();
        var owner = AdmissionFixture.owner("alice-id");
        var request = query(id);
        request.put("afterSequence", 0);
        var frames = new ByteArrayOutputStream();
        var streaming = watch(request).getResponseBody().doOnNext(frames::writeBytes).then().toFuture();
        var work = worker.pollOnce().toFuture();
        try {
            assertTrue(gatewaySubscribed.await(5, TimeUnit.SECONDS));
            controlled.tryEmitNext(new GenerationSignal.Delta(new GenerationEvent.TextDelta("你")));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            List<ExecutionEvent<?>> outputs = List.of();
            while (outputs.isEmpty() && System.nanoTime() < end) {
                outputs = fixture.executions.replay(owner, new ExecutionEvent.Cursor(id, 0), 256).block().value().events().stream()
                        .filter(event -> event.kind() == ExecutionEvent.Kind.OUTPUT).toList();
                if (outputs.isEmpty()) Thread.sleep(10);
            }
            assertEquals(1, outputs.size());
            assertFalse(work.isDone());
            publisher.pollOnce().block();
            end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!frames.toString(StandardCharsets.UTF_8).contains("\"text\":\"你\"") && System.nanoTime() < end)
                Thread.sleep(10);
            assertTrue(frames.toString(StandardCharsets.UTF_8).contains("\"text\":\"你\""));
            assertFalse(frames.toString(StandardCharsets.UTF_8).contains("TERMINAL"));
            controlled.tryEmitNext(new GenerationSignal.Delta(new GenerationEvent.TextDelta(OUTPUT.substring(1))));
            // 未达到 32 条，也未结束模型流，必须由时间阈值提交第二段。
            end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (outputs.size() < 2 && System.nanoTime() < end) {
                outputs = fixture.executions.replay(owner, new ExecutionEvent.Cursor(id, 0), 256).block().value().events().stream()
                        .filter(event -> event.kind() == ExecutionEvent.Kind.OUTPUT).toList();
                if (outputs.size() < 2) Thread.sleep(10);
            }
            assertEquals(2, outputs.size());
            assertFalse(work.isDone());
            var replay = eventService.watch(new ExecutionEvent.Cursor(id, outputs.getFirst().sequence()), fixture.context("alice", "resume"))
                    .filter(event -> event.kind() == ExecutionEvent.Kind.OUTPUT).next().block(Duration.ofSeconds(3));
            assertEquals(outputs.getLast().sequence(), replay.sequence());
            var model = new ModelResult("controlled", new ModelResult.ModelIdentity("test-provider", "test-model", null),
                    List.of(new ChatMessage("answer", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text(OUTPUT)), List.of(), null)),
                    ModelResult.FinishReason.STOP, true, null, new Usage(Usage.Basis.PROVIDER_REPORTED, 3L, 2L, 5L), List.of());
            controlled.tryEmitNext(new GenerationSignal.Result(model));
            controlled.tryEmitComplete();
            assertEquals(1, work.get(5, TimeUnit.SECONDS).intValue());
            publisher.pollOnce().block();
            streaming.get(5, TimeUnit.SECONDS);
            assertEquals("SUCCEEDED", send(STATUS, query(id), 200).path("data").path("state").asString());
            assertEquals(1, modelCalls.get());
        } finally {
            work.cancel(true);
            streaming.cancel(true);
        }
    }

    @Test
    public void activeSseFlushesAcceptedAndThenPushesLiveTerminal() throws Exception {
        var id = submit();
        var request = query(id);
        request.put("afterSequence", 0);
        var frames = new ByteArrayOutputStream();
        var streaming = watch(request).getResponseBody().doOnNext(frames::writeBytes).then().toFuture();
        try {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!frames.toString(StandardCharsets.UTF_8).contains("ACCEPTED") && System.nanoTime() < end) {
                Thread.sleep(10);
            }
            assertTrue(frames.toString(StandardCharsets.UTF_8).contains("ACCEPTED"));
            assertFalse(frames.toString(StandardCharsets.UTF_8).contains("TERMINAL"));
            dispatch();
            publisher.pollOnce().block();
            streaming.get(5, TimeUnit.SECONDS);
            assertTrue(frames.toString(StandardCharsets.UTF_8).contains("TERMINAL"));
            assertEquals(1, modelCalls.get());
        } finally {
            streaming.cancel(true);
        }
    }

    @Test
    public void ssePreflightReturnsHttpErrorsForForeignAndExpiredCursors() throws Exception {
        var id = submit();
        login("bob");
        var request = query(id);
        request.put("afterSequence", 0);
        send("/ai-new/invocation/watchInvocation", request, 404);
        login("alice");
        dispatch();
        publisher.pollOnce().block();
        assertTrue(fixture.executions.discardThrough(AdmissionFixture.owner("alice-id"), id, 1).block().successful());
        read(post("/ai-new/invocation/watchInvocation").accept(MediaType.TEXT_EVENT_STREAM).bodyValue(request), 410);
    }

    private BudgetReservation terminalWithReservedBudget(String id) {
        var owner = AdmissionFixture.owner("alice-id");
        var invocation = fixture.executions.find(owner, id).block();
        var attempt = fixture.executions.createAttempt(new ExecutionCommands.CreateAttempt(
                new ExecutionCommands.Version(owner, id, invocation.version()), "budget-attempt", "budget-worker", Duration.ofMinutes(1))).block().value();
        invocation = fixture.executions.find(owner, id).block();
        var account = fixture.executions.account(owner, "alice-budget").block();
        var reservation = fixture.executions.reserve(new BudgetCommands.Reserve(
                ExecutionCommands.Guard.from(owner, invocation, attempt), "budget-reservation", new Money(BigDecimal.ONE, account.limit().currency()),
                account.rateVersion(), Duration.ofHours(1))).block().value();
        attempt = fixture.executions.findAttempt(owner, id, attempt.attemptId()).block();
        assertTrue(fixture.executions.commitCompletion(new ExecutionCommands.Complete(
                ExecutionCommands.Guard.from(owner, invocation, attempt), "cancel-before-dispatch",
                new ExecutionPayload.Terminal(Invocation.State.CANCELLED, null, null), Usage.unknown(), null)).block().successful());
        return reservation;
    }

    private void releaseBudget(BudgetReservation reservation) {
        var command = new BudgetCommands.Settle(AdmissionFixture.owner("alice-id"), reservation.version(),
                new BudgetSettlement("release", reservation.reservationId(), BudgetSettlement.State.RELEASED,
                        Usage.unknown(), new Money(BigDecimal.ZERO, reservation.reserved().currency()), Instant.now()),
                BudgetCommands.Evidence.PROVEN_NOT_DISPATCHED, "not-dispatched");
        assertTrue(fixture.executions.settle(command).block().successful());
        assertEquals(StoreOutcome.Code.REPLAYED, fixture.executions.settle(command).block().code());
    }

    @Test
    public void terminalDoesNotCloseWatchBeforeBudgetSettlementCommits() throws Exception {
        var id = submit();
        var reservation = terminalWithReservedBudget(id);
        assertEquals("RESERVED", send(STATUS, query(id), 200).path("data").path("budgetState").asString());
        var events = new CopyOnWriteArrayList<ExecutionEvent<?>>();
        var terminal = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var errors = new CopyOnWriteArrayList<Throwable>();
        var watch = eventService.watch(new ExecutionEvent.Cursor(id, 0), fixture.context("alice", "budget-watch"))
                .subscribe(event -> {
                            events.add(event);
                            if (event.kind() == ExecutionEvent.Kind.TERMINAL) terminal.countDown();
                        },
                        error -> {
                            errors.add(error);
                            closed.countDown();
                        }, closed::countDown);
        try {
            assertTrue(terminal.await(5, TimeUnit.SECONDS));
            assertFalse(closed.await(150, TimeUnit.MILLISECONDS));
            releaseBudget(reservation);
            assertEquals(5, publisher.pollOnce().block().intValue());
            assertTrue(closed.await(5, TimeUnit.SECONDS));
            assertTrue(errors.isEmpty(), errors.toString());
            assertEquals(List.of(1L, 2L, 3L, 4L, 5L), events.stream().map(ExecutionEvent::sequence).toList());
            assertEquals("RELEASED", send(STATUS, query(id), 200).path("data").path("budgetState").asString());
            assertEquals(0, fixture.executions.account(AdmissionFixture.owner("alice-id"), "alice-budget").block().held().amount().signum());
            assertEquals(0, modelCalls.get());
        } finally {
            watch.dispose();
        }
    }

    private RedissonClient isolatedRedis() {
        String address = System.getProperty("arte.ai-new.test.redis-address");
        Assumptions.assumeTrue(address != null && address.startsWith("redis://127.0.0.1:"), "Run with an isolated Redis test endpoint");
        var config = new Config();
        config.useSingleServer().setAddress(address).setConnectionMinimumIdleSize(1).setConnectionPoolSize(2)
                .setSubscriptionConnectionMinimumIdleSize(1).setSubscriptionConnectionPoolSize(2);
        return Redisson.create(config);
    }

    private void awaitReady(RedisExecutionEventBroadcast bus) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!bus.isReady() && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        assertTrue(bus.isReady());
    }

    @Test
    public void redisLiveTextReachesAuthorizedRemoteWatcherWithoutEventOutbox() throws Exception {
        var clientA = isolatedRedis();
        var clientB = isolatedRedis();
        var textB = new LiveTextNotifier();
        var options = new NewAiEventProperties(NewAiEventProperties.Transport.REDIS, "arte-test:" + UUID.randomUUID(), Duration.ofSeconds(2));
        var busA = new RedisExecutionEventBroadcast(clientA, notifier, options, liveText);
        var busB = new RedisExecutionEventBroadcast(clientB, new LocalExecutionEventNotifier(), options, textB);
        var remote = new DefaultExecutionEventService(authorization(fixture.properties, Clock.systemUTC()), fixture.executions,
                fixture.executions, fixture.payloads, notifier, Clock.systemUTC(), null, textB);
        var observed = new CopyOnWriteArrayList<com.arte.ainew.common.execution.LiveTextDelta>();
        var delivered = new CountDownLatch(2);
        var foreign = new AtomicInteger();
        reactor.core.Disposable watch = null;
        reactor.core.Disposable other = null;
        reactor.core.Disposable local = null;
        var localObserved = new CopyOnWriteArrayList<com.arte.ainew.common.execution.LiveTextDelta>();
        try {
            busA.start();
            busB.start();
            awaitReady(busA);
            awaitReady(busB);
            var id = submit();
            watch = remote.watchText(id, fixture.context("alice", "remote-text"))
                    .subscribe(delta -> {
                        observed.add(delta);
                        delivered.countDown();
                    });
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (textB.subscriberCount() == 0 && System.nanoTime() < end) Thread.sleep(5);
            assertEquals(1, textB.subscriberCount());
            other = textB.watch(AdmissionFixture.owner("bob-id"), id).subscribe(delta -> foreign.incrementAndGet());
            var first = new com.arte.ainew.common.execution.LiveTextDelta(AdmissionFixture.owner("alice-id"), id, "attempt", 0, "你🙂");
            var second = new com.arte.ainew.common.execution.LiveTextDelta(AdmissionFixture.owner("alice-id"), id, "attempt", 3, "\n 好");
            local = liveText.watch(AdmissionFixture.owner("alice-id"), id).subscribe(localObserved::add);
            liveText.emit(first);
            liveText.emit(second);
            busA.publishText(first).block(Duration.ofSeconds(3));
            busA.publishText(second).block(Duration.ofSeconds(3));
            assertTrue(delivered.await(3, TimeUnit.SECONDS));
            assertEquals(List.of(first, second), observed);
            assertEquals(List.of(first, second), localObserved); // Redis 不再把本地已显示的字回送第二次。
            assertEquals(0, foreign.get());
            assertEquals(0, modelCalls.get());
            assertTrue(fixture.executions.replay(AdmissionFixture.owner("alice-id"), new ExecutionEvent.Cursor(id, 0), 256).block()
                    .value().events().stream().noneMatch(event -> event.kind() == ExecutionEvent.Kind.OUTPUT));
            assertThrows(AdmissionException.class, () -> remote.watchText(id, fixture.context("bob", "denied-text")).next().block());
        } finally {
            if (watch != null) watch.dispose();
            if (other != null) other.dispose();
            if (local != null) local.dispose();
            busA.stop();
            busB.stop();
            clientA.shutdown();
            clientB.shutdown();
        }
        assertEquals(0, textB.subscriberCount());
    }

    @Test
    public void redisBroadcastReachesAnotherInstanceAndReconnectReplaysAcknowledgedEvents() throws Exception {
        var clientA = isolatedRedis();
        var clientB = isolatedRedis();
        var notifierB = new LocalExecutionEventNotifier();
        var options = new NewAiEventProperties(NewAiEventProperties.Transport.REDIS, "arte-test:" + UUID.randomUUID(), Duration.ofSeconds(2));
        var busA = new RedisExecutionEventBroadcast(clientA, notifier, options);
        var busB = new RedisExecutionEventBroadcast(clientB, notifierB, options);
        var remote = new DefaultExecutionEventService(authorization(fixture.properties, Clock.systemUTC()), fixture.executions,
                fixture.executions, fixture.payloads, notifierB, Clock.systemUTC());
        var settings = new NewAiExecutionProperties(true, false, 4, null, null, null, null);
        var redisPublisher = new ExecutionEventPublisher(fixture.executions, notifier, settings, timer, busA);
        var observed = new CopyOnWriteArrayList<ExecutionEvent<?>>();
        var errors = new CopyOnWriteArrayList<Throwable>();
        var accepted = new CountDownLatch(1);
        var terminal = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        reactor.core.Disposable watch = null;
        try {
            busA.start();
            busB.start();
            awaitReady(busA);
            awaitReady(busB);
            var id = submit();
            watch = remote.watch(new ExecutionEvent.Cursor(id, 0), fixture.context("alice", "remote"))
                    .subscribe(event -> {
                                observed.add(event);
                                if (event.kind() == ExecutionEvent.Kind.ACCEPTED) accepted.countDown();
                                if (event.kind() == ExecutionEvent.Kind.TERMINAL) terminal.countDown();
                            },
                            error -> {
                                errors.add(error);
                                closed.countDown();
                            }, closed::countDown);
            assertTrue(accepted.await(5, TimeUnit.SECONDS));
            var reservation = terminalWithReservedBudget(id);
            assertEquals(4, redisPublisher.pollOnce().block().intValue());
            assertTrue(terminal.await(5, TimeUnit.SECONDS));
            assertFalse(closed.await(100, TimeUnit.MILLISECONDS));
            // 订阅端断开；发布端成功发布并 ACK。重新订阅必须重放已 ACK 的数据库事件。
            busB.stop();
            releaseBudget(reservation);
            assertEquals(1, redisPublisher.pollOnce().block().intValue());
            assertFalse(closed.await(100, TimeUnit.MILLISECONDS));
            busB.start();
            awaitReady(busB);
            assertTrue(closed.await(5, TimeUnit.SECONDS));
            assertTrue(errors.isEmpty(), errors.toString());
            assertEquals(List.of(1L, 2L, 3L, 4L, 5L), observed.stream().map(ExecutionEvent::sequence).toList());
            assertFalse(settings.workerEnabled()); // HTTP-only 节点也订阅。
            assertEquals(0, modelCalls.get());
        } finally {
            if (watch != null) watch.dispose();
            busA.stop();
            busB.stop();
            clientA.shutdown();
            clientB.shutdown();
        }
    }

    @Test
    public void redisHintsAreOwnerIsolatedAndInvalidHintsAreSafe() throws Exception {
        var client = isolatedRedis();
        var options = new NewAiEventProperties(NewAiEventProperties.Transport.REDIS, "arte-test:" + UUID.randomUUID(), Duration.ofSeconds(2));
        var bus = new RedisExecutionEventBroadcast(client, notifier, options);
        var owner = AdmissionFixture.owner("alice-id");
        var delivered = new CountDownLatch(1);
        var other = new AtomicInteger();
        var expected = notifier.watch(owner, "inv").filter(seq -> seq > 0).subscribe(seq -> delivered.countDown());
        var foreign = notifier.watch(AdmissionFixture.owner("bob-id"), "inv").filter(seq -> seq > 0).subscribe(seq -> other.incrementAndGet());
        try {
            bus.start();
            awaitReady(bus);
            var topic = client.getTopic(options.channel(), StringCodec.INSTANCE);
            topic.publish("{invalid-json}");
            topic.publish(json.writeValueAsString(new RedisExecutionEventBroadcast.Signal(1, owner, "inv", 2)));
            assertTrue(delivered.await(5, TimeUnit.SECONDS));
            assertEquals(0, other.get());
        } finally {
            expected.dispose();
            foreign.dispose();
            bus.stop();
            client.shutdown();
        }
    }

    @Test
    public void failedBroadcastDoesNotAcknowledgeAndLeaseRecoveryPublishesIt() throws Exception {
        var id = submit();
        var settings = new NewAiExecutionProperties(true, false, 4, null, null, null, null);
        var failed = new ExecutionEventPublisher(fixture.executions, notifier, settings, timer,
                message -> Mono.error(new IllegalStateException("isolated transport failure")));
        assertEquals(0, failed.pollOnce().block().intValue());
        assertEquals(0, publisher.pollOnce().block().intValue());
        jdbc.update("UPDATE arte_ai_outbox SET lease_until=0 WHERE kind='EVENT'");
        assertEquals(1, publisher.pollOnce().block().intValue());
        assertEquals(1, fixture.executions.replay(AdmissionFixture.owner("alice-id"), new ExecutionEvent.Cursor(id, 0), 256).block().value().events().size());
    }

    @Test
    public void eventPublisherWakesAfterCommitAndLiveWatchHasNoReplaySubscriptionGap() throws Exception {
        var id = submit();
        assertEquals(1, wakeups.get());
        var observed = new CopyOnWriteArrayList<ExecutionEvent<?>>();
        var first = new CountDownLatch(1);
        var complete = new CountDownLatch(1);
        var errors = new CopyOnWriteArrayList<Throwable>();
        eventService.watch(new ExecutionEvent.Cursor(id, 0), fixture.context("alice", "watch"))
                .subscribe(event -> {
                    observed.add(event);
                    first.countDown();
                }, error -> {
                    errors.add(error);
                    complete.countDown();
                }, complete::countDown);
        assertTrue(first.await(5, TimeUnit.SECONDS));
        dispatch();
        assertEquals(6, wakeups.get());
        assertEquals(6, publisher.pollOnce().block().intValue());
        assertTrue(complete.await(5, TimeUnit.SECONDS));
        assertTrue(errors.isEmpty(), errors.toString());
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L), observed.stream().map(ExecutionEvent::sequence).toList());
        assertEquals(ExecutionEvent.Kind.BUDGET_CHANGED, observed.getLast().kind());
        assertEquals(0, publisher.pollOnce().block().intValue());
    }

    @Test
    public void commitAfterEmptyReplayBeforeStatusReadStillDeliversTerminal() throws Exception {
        var id = submit();
        var reads = new AtomicInteger();
        ExecutionEventStore racing = new ExecutionEventStore() {
            @Override
            public Mono<StoreOutcome<List<ExecutionEvent<?>>>> appendBatch(ExecutionCommands.Append command) {
                return fixture.executions.appendBatch(command);
            }

            @Override
            public Mono<StoreOutcome<Page>> replay(ExecutionOwner owner, ExecutionEvent.Cursor cursor, int limit) {
                return fixture.executions.replay(owner, cursor, limit).flatMap(page -> {
                    if (reads.incrementAndGet() == 1) {
                        // 首次读取完成后、结果交给订阅者前提交新事件并发布，制造原有空窗。
                        // 不在 JDBC 回调线程 block，否则有界池可能将嵌套事务调度回被占用的线程。
                        return worker.pollOnce().doOnNext(count -> assertEquals(Integer.valueOf(1), count))
                                .then(publisher.pollOnce()).thenReturn(page);
                    }
                    return Mono.just(page);
                });
            }

            @Override
            public Mono<StoreOutcome<ExecutionEvent.Cursor>> discardThrough(ExecutionOwner owner, String invocationId, long through) {
                return fixture.executions.discardThrough(owner, invocationId, through);
            }
        };
        var service = new DefaultExecutionEventService(authorization(fixture.properties, Clock.systemUTC()), fixture.executions,
                racing, fixture.payloads, notifier, Clock.systemUTC());
        var events = service.watch(new ExecutionEvent.Cursor(id, 1), fixture.context("alice", "race"))
                .collectList().block(Duration.ofSeconds(5));
        assertEquals(List.of(2L, 3L, 4L, 5L, 6L), events.stream().map(ExecutionEvent::sequence).toList());
        assertEquals(1, modelCalls.get());
    }

    @Test
    public void fullEventBatchesDrainImmediatelyWithoutWaitingForRecoveryScan() throws Exception {
        var acknowledged = new CountDownLatch(130);
        var position = new AtomicInteger();
        ExecutionOutboxStore batches = new ExecutionOutboxStore() {
            @Override
            public Mono<StoreOutcome<OutboxMessage>> defer(OutboxMessage message, Duration delay) {
                return Mono.error(new UnsupportedOperationException("Event batches do not defer dispatch"));
            }

            @Override
            public Mono<List<OutboxMessage>> claim(OutboxMessage.Kind kind, String worker, Duration lease, int limit) {
                int start = position.getAndAdd(limit);
                return Mono.just(java.util.stream.IntStream.range(start, Math.min(start + limit, 130))
                        .mapToObj(index -> new OutboxMessage("message-" + index, "batch-invocation", AdmissionFixture.owner("alice-id"),
                                kind, index + 1L, worker, 1, java.time.Instant.now().plus(lease))).toList());
            }

            @Override
            public Mono<StoreOutcome<OutboxMessage>> validateClaim(OutboxMessage message) {
                return Mono.just(StoreOutcome.applied(message));
            }

            @Override
            public Mono<StoreOutcome<OutboxMessage>> renewClaim(OutboxMessage message, Duration lease) {
                return Mono.just(StoreOutcome.applied(message));
            }

            @Override
            public Mono<StoreOutcome<OutboxMessage>> acknowledge(OutboxMessage message) {
                acknowledged.countDown();
                return Mono.just(StoreOutcome.applied(message));
            }
        };
        var settings = new NewAiExecutionProperties(true, false, 4, Duration.ofSeconds(1),
                Duration.ofMinutes(1), Duration.ofMinutes(1), Duration.ofDays(1));
        var eventPublisher = new ExecutionEventPublisher(batches, new LocalExecutionEventNotifier(), settings, timer);
        try {
            eventPublisher.start();
            assertTrue(acknowledged.await(2, TimeUnit.SECONDS), "All three batches must finish before the 5 second recovery timer");
        } finally {
            eventPublisher.stop();
        }
    }

    @Test
    public void publisherRunsFromCommitWakeupWithoutWaitingForRecoveryTimer() throws Exception {
        publisher.start();
        var id = submit();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_outbox WHERE kind='EVENT' AND delivered=0", Integer.class) != 0
                && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_outbox WHERE kind='EVENT' AND delivered=0", Integer.class).intValue());
        assertEquals("ACCEPTED", fixture.executions.find(AdmissionFixture.owner("alice-id"), id).block().state().name());
        assertEquals(0, modelCalls.get());
    }

    @Test
    public void acceptedThenCompletedInvocationIsQueriedWithoutExposingStoredRequestOrRedispatching() throws Exception {
        var id = submit();
        var accepted = send(STATUS, query(id), 200);
        assertEquals(ResultCodeEnum.SUCCESS.getDesc(Locale.ENGLISH), accepted.path("desc").asString());
        assertEquals("ACCEPTED", accepted.path("data").path("state").asString());
        assertFalse(accepted.path("data").path("resultAvailable").asBoolean());
        assertTrue(accepted.path("data").path("partial").isNull());
        assertEquals(0, modelCalls.get());
        dispatch();
        var status = send(STATUS, query(id), 200).path("data");
        assertEquals(id, status.path("invocationId").asString());
        assertEquals("GENERATION", status.path("kind").asString());
        assertEquals("SUCCEEDED", status.path("state").asString());
        assertTrue(status.path("resultAvailable").asBoolean());
        assertFalse(status.path("partial").asBoolean());
        assertFalse(status.path("conversation").path("turnId").asString().isBlank());
        for (var field : List.of("request", "context", "owner", "authorization", "requestDigest", "contextSnapshotId", "result")) {
            assertFalse(status.has(field), field);
        }
        assertFalse(status.toString().contains("private user input"));
        assertFalse(status.toString().contains("alice-budget"));
        var result = send(RESULT, query(id), 200).path("data");
        assertEquals(id, result.path("invocationId").asString());
        assertEquals("GENERATION", result.path("kind").asString());
        var model = result.path("result").path("value");
        assertTrue(model.path("complete").asBoolean());
        assertEquals(OUTPUT, model.path("outputs").get(0).path("content").get(0).path("text").asString());
        assertEquals(5, model.path("usage").path("totalTokens").asInt());
        send(RESULT, query(id), 200);
        send(EVENTS, replay(id, 0, 256), 200);
        assertEquals(1, modelCalls.get());
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_attempt", Long.class).longValue());
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_settlement", Long.class).longValue());
    }

    @Test
    public void batchSnapshotsReturnStatusAndCommittedResultWithBoundedOwnerScopedReads() throws Exception {
        var first = submit();
        dispatch();
        var second = submit();
        dispatch();
        var source = (javax.sql.DataSource) jdbc.getDataSource();
        var statements = new CopyOnWriteArrayList<String>();
        var counted = new org.springframework.jdbc.datasource.DelegatingDataSource(source) {
            @Override
            public java.sql.Connection getConnection() throws java.sql.SQLException {
                var connection = super.getConnection();
                return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{java.sql.Connection.class}, (proxy, method, args) -> {
                            if (method.getName().equals("prepareStatement")) statements.add((String) args[0]);
                            try {
                                return method.invoke(connection, args);
                            } catch (java.lang.reflect.InvocationTargetException error) {
                                throw error.getCause();
                            }
                        });
            }
        };
        var codec = new JacksonExecutionRecordCodec();
        var store = new com.arte.ainew.persistence.mybatis.MybatisExecutionPersistence(counted, codec, database);
        var payloads = new com.arte.ainew.persistence.mybatis.MybatisPayloadPersistence(counted, codec, database);
        var service = new DefaultExecutionEventService(authorization(fixture.properties, Clock.systemUTC()), store, store, payloads);
        var snapshots = service.snapshots(List.of(first, second, "missing", first), fixture.context("alice", "batch-read")).block();
        assertEquals(3, snapshots.size());
        assertEquals(first, snapshots.getFirst().invocationId());
        assertEquals(Invocation.State.SUCCEEDED, snapshots.getFirst().invocation().state());
        assertEquals(InvocationBudgetState.SETTLED, snapshots.getFirst().budgetState());
        assertNotNull(snapshots.getFirst().result());
        assertNull(snapshots.getLast().invocation());
        assertEquals(4, statements.size(), statements.toString());
        assertTrue(statements.stream().allMatch(sql -> sql.toUpperCase(Locale.ROOT).replaceAll("\\s+", " ").contains(" IN ")), statements.toString());
        assertFalse(statements.stream().anyMatch(sql -> sql.toUpperCase(Locale.ROOT).contains("FOR UPDATE")));
        statements.clear();
        var version = snapshots.getFirst().invocation().version();
        var reused = service.snapshots(List.of(first), Map.of(first, version), fixture.context("alice", "batch-reuse")).block().getFirst();
        assertNotNull(reused.invocation());
        assertNull(reused.result());
        assertEquals(3, statements.size());
        statements.clear();
        assertNull(service.snapshots(List.of(first), fixture.context("bob", "batch-other-owner")).block().getFirst().invocation());
        assertEquals(1, statements.size());
        var http = send("/ai-new/invocation/getInvocationSnapshots", Map.of("scope", SCOPE, "invocationIds", List.of(first, "missing")), 200).path("data");
        assertEquals("SUCCEEDED", http.get(0).path("status").path("state").asString());
        assertTrue(http.get(0).path("status").has("blocksConversation"));
        assertFalse(http.get(0).path("status").path("blocksConversation").asBoolean());
        assertEquals("GENERATION", http.get(0).path("result").path("kind").asString());
        assertTrue(http.get(1).path("missing").asBoolean());
        assertFalse(http.toString().contains("private user input"));
        assertFalse(http.get(0).path("status").has("context"));
        send("/ai-new/invocation/getInvocationSnapshots", Map.of("scope", SCOPE, "invocationIds", List.of()), 400);
        send("/ai-new/invocation/getInvocationSnapshots", Map.of("scope", SCOPE, "invocationIds", Collections.nCopies(21, first)), 400);
        jdbc.update("UPDATE arte_ai_result SET payload_digest=?", "0".repeat(64));
        assertThrows(IllegalStateException.class, () -> service.snapshots(List.of(first), fixture.context("alice", "batch-corrupt")).block());
        assertEquals(2, modelCalls.get());
    }

    @Test
    public void unavailableResultIsConflictAndOrphanBytesAreNotReturned() throws Exception {
        var id = submit();
        assertEquals(ResultCodeEnum.AI_RESULT_NOT_AVAILABLE.getCode(), send(RESULT, query(id), 409).path("code").asString());
        var owner = AdmissionFixture.owner("alice-id");
        var invocation = fixture.executions.find(owner, id).block();
        var attempt = fixture.executions.createAttempt(new ExecutionCommands.CreateAttempt(
                new ExecutionCommands.Version(owner, id, invocation.version()), "orphan-attempt", "test-worker", Duration.ofMinutes(1))).block().value();
        var result = new ModelResult("orphan", new ModelResult.ModelIdentity("test-provider", "test-model", null),
                List.of(new ChatMessage("orphan-answer", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text("uncommitted answer")), List.of(), null)),
                ModelResult.FinishReason.STOP, true, null, Usage.unknown(), List.of());
        assertTrue(fixture.payloads.put(owner, id, attempt.attemptId(), "orphan-result", new InvocationResult.Generation(result)).block().successful());
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_result", Long.class).longValue());
        assertEquals(ResultCodeEnum.AI_RESULT_NOT_AVAILABLE.getCode(), send(RESULT, query(id), 409).path("code").asString());
        assertEquals(0, modelCalls.get());
        var status = send(STATUS, query(id), 200).path("data");
        assertEquals("RUNNING", status.path("state").asString());
        assertFalse(status.path("resultAvailable").asBoolean());
    }

    @Test
    public void incompleteOutputIsReadableAndNotReportedAsSuccess() throws Exception {
        mode = "incomplete";
        var id = submit();
        dispatch();
        var status = send(STATUS, query(id), 200).path("data");
        assertEquals("FAILED", status.path("state").asString());
        assertEquals("MODEL_OUTPUT_INCOMPLETE", status.path("error").path("code").asString());
        assertTrue(status.path("partial").asBoolean());
        assertFalse(send(RESULT, query(id), 200).path("data").path("result").path("value").path("complete").asBoolean());
    }

    @Test
    public void unknownOutcomePreservesPartialOutputAndUnknownUsage() throws Exception {
        mode = "unknown";
        var id = submit();
        dispatch();
        var status = send(STATUS, query(id), 200).path("data");
        assertEquals("UNKNOWN", status.path("state").asString());
        assertEquals("PENDING_RECONCILIATION", status.path("budgetState").asString());
        assertTrue(status.has("blocksConversation"));
        assertFalse(status.path("blocksConversation").asBoolean());
        assertEquals("UNKNOWN", status.path("error").path("certainty").asString());
        assertTrue(status.path("partial").asBoolean());
        var result = send(RESULT, query(id), 200).path("data").path("result").path("value");
        assertFalse(result.path("complete").asBoolean());
        assertEquals("UNKNOWN", result.path("usage").path("basis").asString());
        assertTrue(result.path("usage").path("inputTokens").isNull());
        assertTrue(result.path("usage").path("outputTokens").isNull());
        send(STATUS, query(id), 200);
        assertEquals(1, modelCalls.get());
    }

    @Test
    public void eventPagesHaveExclusiveCursorsAndEmptyPageDoesNotEndInvocation() throws Exception {
        var id = submit();
        var first = send(EVENTS, replay(id, 0, 1), 200).path("data");
        assertEquals("ACCEPTED", first.path("events").get(0).path("kind").asString());
        assertEquals(1, first.path("nextCursor").path("afterSequence").asLong());
        assertEquals(id, first.path("nextCursor").path("executionId").asString());
        var empty = send(EVENTS, replay(id, 1, 1), 200).path("data");
        assertEquals(0, empty.path("events").size());
        assertEquals(1, empty.path("nextCursor").path("afterSequence").asLong());
        assertEquals("ACCEPTED", send(STATUS, query(id), 200).path("data").path("state").asString());
        dispatch();
        long after = 1;
        var kinds = new HashSet<String>();
        for (int i = 0; i < 8; i++) {
            var page = send(EVENTS, replay(id, after, 1), 200).path("data");
            if (page.path("events").isEmpty()) {
                assertEquals(after, page.path("nextCursor").path("afterSequence").asLong());
                break;
            }
            var event = page.path("events").get(0);
            assertTrue(event.path("sequence").asLong() > after);
            kinds.add(event.path("kind").asString());
            if (event.path("kind").asString().equals("OUTPUT")) {
                assertEquals(OUTPUT, event.path("payload").path("events").get(0).path("text").asString());
            }
            after = page.path("nextCursor").path("afterSequence").asLong();
        }
        assertEquals(java.util.Set.of("STARTED", "OUTPUT", "TERMINAL", "BUDGET_CHANGED"), kinds);
        assertEquals(1, modelCalls.get());
    }

    @Test
    public void expiredCursorReturnsGoneRatherThanSkippingDiscardedEvents() throws Exception {
        var id = submit();
        dispatch();
        jdbc.update("UPDATE arte_ai_outbox SET delivered=1 WHERE kind='EVENT'");
        assertTrue(fixture.executions.discardThrough(AdmissionFixture.owner("alice-id"), id, 1).block().successful());
        assertEquals(ResultCodeEnum.AI_CURSOR_EXPIRED.getCode(), send(EVENTS, replay(id, 0, 100), 410).path("code").asString());
        assertEquals(1, send(EVENTS, replay(id, 1, 100), 200).path("data").path("retainedAfterSequence").asLong());
    }

    @Test
    public void foreignAndMissingInvocationsHaveTheSameNotFoundResponseAcrossAllReads() throws Exception {
        var id = submit();
        dispatch();
        login("bob");
        for (var path : List.of(STATUS, RESULT, EVENTS)) {
            var foreign = path.equals(EVENTS) ? replay(id, 0, 100) : query(id);
            var missing = path.equals(EVENTS) ? replay("missing", 0, 100) : query("missing");
            assertEquals(send(path, missing, 404), send(path, foreign, 404));
        }
    }

    @Test
    public void anonymousWrongSpaceAndMissingReadGrantAreRejected() throws Exception {
        var id = submit();
        for (var path : List.of(STATUS, RESULT, EVENTS)) {
            var request = path.equals(EVENTS) ? replay(id, 0, 100) : query(id);
            authentication = null;
            send(path, request, 401);
            login("alice");
            request.put("scope", Map.of("tenantId", "tenant", "workspaceId", "other"));
            send(path, request, 403);
        }
        var original = fixture.properties;
        var grants = original.grants().stream().map(grant -> {
            var scopes = new HashSet<>(grant.scopes());
            scopes.remove(AdmissionAuthorization.READ);
            return new ControlConfiguration.Grant(grant.subjectName(), grant.subjectId(), grant.principalKind(), grant.tenantId(),
                    grant.workspaceId(), grant.grantRef(), grant.enabled(), scopes, grant.bindingIds(), grant.budgetRefs());
        }).toList();
        var restricted = new TestAiConfiguration(original.enabled(), original.dataSourceBean(), original.releaseRef(), original.persistence(),
                original.limits(), grants, original.capabilities(), original.bindings(), original.connections(), original.rates(), original.budgets());
        configureHttp(restricted, Clock.systemUTC());
        for (var path : List.of(STATUS, RESULT, EVENTS)) {
            send(path, path.equals(EVENTS) ? replay(id, 0, 100) : query(id), 403);
        }
        assertEquals(0, modelCalls.get());
    }

    @Test
    public void readingNeedsOnlyReadPermissionRatherThanInvokeOrConversationPermission() throws Exception {
        var id = submit();
        dispatch();
        var original = fixture.properties;
        var grants = original.grants().stream().map(grant -> new ControlConfiguration.Grant(grant.subjectName(), grant.subjectId(),
                grant.principalKind(), grant.tenantId(), grant.workspaceId(), grant.grantRef(), grant.enabled(),
                java.util.Set.of(AdmissionAuthorization.READ), grant.bindingIds(), grant.budgetRefs())).toList();
        var readOnly = new TestAiConfiguration(original.enabled(), original.dataSourceBean(), original.releaseRef(), original.persistence(),
                original.limits(), grants, original.capabilities(), original.bindings(), original.connections(), original.rates(), original.budgets());
        configureHttp(readOnly, Clock.systemUTC());
        send(STATUS, query(id), 200);
        send(RESULT, query(id), 200);
        send(EVENTS, replay(id, 0, 100), 200);
    }

    @Test
    public void nullFieldsMalformedJsonAndCursorBoundsAreBadRequests() throws Exception {
        for (var path : List.of(STATUS, RESULT, EVENTS)) {
            var original = path.equals(EVENTS) ? replay("id", 0, 100) : query("id");
            for (var field : original.keySet()) {
                var invalid = new LinkedHashMap<>(original);
                invalid.put(field, null);
                send(path, invalid, 400);
            }
            var invalid = new LinkedHashMap<>(original);
            invalid.put("invocationId", " ");
            send(path, invalid, 400);
            invalid.put("invocationId", "a".repeat(257));
            send(path, invalid, 400);
            invalid = new LinkedHashMap<>(original);
            invalid.put("scope", Map.of("tenantId", " ", "workspaceId", "workspace"));
            send(path, invalid, 400);
            read(post(path).bodyValue("{"), 400);
        }
        send(EVENTS, replay("id", -1, 100), 400);
        send(EVENTS, replay("id", 0, 0), 400);
        send(EVENTS, replay("id", 0, 257), 400);
        assertEquals(0, modelCalls.get());
    }

    @Test
    public void currentReadContextWorksAfterOriginalInvocationDeadline() throws Exception {
        var id = submit();
        dispatch();
        var afterDeadline = Clock.offset(Clock.systemUTC(), Duration.ofHours(1));
        configureHttp(fixture.properties, afterDeadline);
        send(STATUS, query(id), 200);
        send(RESULT, query(id), 200);
        send(EVENTS, replay(id, 0, 100), 200);
    }

    @Test
    public void committedButMissingResultBytesRemainAnInfrastructureError() throws Exception {
        var id = submit();
        dispatch();
        jdbc.update("DELETE FROM arte_ai_result");
        var error = send(RESULT, query(id), 500);
        assertFalse(error.path("success").asBoolean());
        assertFalse(error.toString().contains("Committed result bytes are missing"));
        assertTrue(send(STATUS, query(id), 200).path("data").path("resultAvailable").asBoolean());
    }

    @Test
    public void identityIsCapturedBeforeAsyncReadAndControllerDeclaresAuthentication() throws Exception {
        var id = submit();
        clearAfterRequestCapture = true;
        assertEquals(id, send(STATUS, query(id), 200).path("data").path("invocationId").asString());
        for (var name : List.of("getInvocationStatus", "getInvocationResult", "invocationEvent")) {
            var requestClass = name.equals("invocationEvent") ? InvocationRequests.Replay.class : InvocationRequests.Query.class;
            var method = NewAiInvocationController.class.getMethod(name, org.springframework.security.core.Authentication.class, requestClass, Locale.class);
            var authorization = AnnotatedElementUtils.findMergedAnnotation(method, PreAuthorize.class);
            if (authorization == null) {
                authorization = AnnotatedElementUtils.findMergedAnnotation(NewAiInvocationController.class, PreAuthorize.class);
            }
            assertNotNull(authorization);
            assertEquals("isAuthenticated()", authorization.value());
        }
    }

    @Test
    public void controllerIsAbsentUnlessBothAdmissionAndExecutionAreEnabled() {
        for (var properties : List.of(Map.<String, Object>of(), Map.<String, Object>of("arte.ai-new.enabled", "true"),
                Map.<String, Object>of("arte.ai-new-execution.enabled", "true"),
                Map.<String, Object>of("arte.ai-new.enabled", "true", "arte.ai-new-execution.enabled", "false"))) {
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("flags", properties));
                context.register(NewAiInvocationController.class);
                context.refresh();
                assertTrue(context.getBeansOfType(NewAiInvocationController.class).isEmpty());
            }
        }
    }
}
