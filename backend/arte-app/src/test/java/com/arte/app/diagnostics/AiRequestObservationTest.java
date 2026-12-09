package com.arte.app.diagnostics;

import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.context.ExecutionContextFactory;
import com.arte.ai.context.ExecutionContextRequest;
import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import com.arte.core.constant.CoreConstant;
import com.arte.core.diagnostics.ObservedScheduler;
import com.arte.core.diagnostics.RequestObservation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.core.ResolvableType;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.codec.ServerSentEventHttpMessageWriter;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

public class AiRequestObservationTest {
    private static final Duration WAIT = Duration.ofSeconds(5);
    private AiR2dbcTestDatabase database;
    private Scheduler scheduler;
    private WebTestClient client;
    private Probe controller;
    private Authentication login;

    @BeforeEach
    void setup() {
        RequestObservation.installReactorPropagation();
        database = AiR2dbcTestDatabase.connect(AiR2dbcTestDatabase.h2(
                "mem:metrics-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
        scheduler = new ObservedScheduler(Schedulers.newBoundedElastic(1, 16, "metrics-db"), "db");
        controller = new Probe(database, scheduler);
        login = UsernamePasswordAuthenticationToken.authenticated("same-account", null, List.of());
        client = WebTestClient.bindToController(controller)
                .webFilter(new AiHttpObservationWebFilter())
                .webFilter((exchange, chain) -> chain.filter(exchange.mutate().principal(Mono.just(login)).build()))
                .configureClient().responseTimeout(WAIT).build();
    }

    @AfterEach
    void cleanup() {
        RequestObservation.removeReactorPropagation();
        scheduler.dispose();
        database.execute("DROP ALL OBJECTS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/ai/probe", "/article/ai/probe"})
    void capturesAuthorizationAndTraceAcrossTimerAndSchedulerInWebFlux(String path) {
        var response = client.post().uri(path).header("X-Arte-Measurement-Id", "single-1")
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult();
        String trace = response.getResponseHeaders().getFirst("X-Arte-Trace-Id");
        assertEquals(trace, response.getResponseBody());
        var metric = controller.metric.get();
        var report = report(metric);
        assertEquals(path, report.get("path"));
        assertEquals("single-1", report.get("measurementId"));
        assertEquals(trace, report.get("traceId"));
        assertEquals(1L, report.get("initialAuthorizationCount"));
        assertTrue((Double) report.get("initialAuthorizationMs") >= 35);
        assertEquals(32L, report.get("responseBytes"));
        assertTrue((Double) report.get("mvcTotalMs") >= (Double) report.get("initialAuthorizationMs"));
        assertTrue((Double) report.get("serverFirstWriteMs") >= (Double) report.get("initialAuthorizationMs"));
        assertEquals(List.of(trace, trace), controller.traces);
        assertTrue(controller.noAuthenticationOnDb.get());
        assertNull(RequestObservation.current());
        assertNull(metric.finish(200));
    }

    @Test
    void measuresQueueFromSubmissionAndClearsContextForBackgroundTasks() throws Exception {
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        scheduler.schedule(() -> {
            holding.countDown();
            try {
                release.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        var metric = new RequestObservation("POST", "/ai/probe", null);
        var ran = new CountDownLatch(1);
        try {
            assertTrue(holding.await(1, TimeUnit.SECONDS));
            try (var ignored = RequestObservation.bind(metric)) {
                scheduler.schedule(ran::countDown);
            }
            Thread.sleep(55);
        } finally {
            release.countDown();
        }
        assertTrue(ran.await(2, TimeUnit.SECONDS));
        Mono.fromRunnable(() -> {
            assertNull(RequestObservation.current());
            assertNull(MDC.get(CoreConstant.LOG_TRACE_ID));
        }).subscribeOn(scheduler).block(WAIT);
        var queues = (Map<?, ?>) metric.finish(200).get("schedulerQueues");
        var queue = (Map<?, ?>) queues.get("db");
        assertEquals(1L, queue.get("tasks"));
        assertTrue((Double) queue.get("maxMs") >= 50);
    }

    @Test
    void failedSqlMetricKeepsCountersAndSanitizesMeasurementId() {
        var metric = new RequestObservation("POST", "/ai/probe", "unsafe\nheader");
        assertTrue(metric.sqlStarted());
        metric.sql(1_000_000, false, true, 42L);
        var report = metric.finish(500);
        assertEquals(1L, report.get("sqlCount"));
        assertEquals(1L, report.get("sqlErrors"));
        assertEquals(List.of(42L), report.get("mysqlConnectionIds"));
        assertNull(report.get("measurementId"));
    }

    @Test
    void cancelledRequestReportsItsInFlightSqlWithoutPretendingItHasCompleted() {
        var metric = new RequestObservation("POST", "/ai/probe", null);
        assertTrue(metric.sqlStarted());
        var report = metric.finish(504);
        assertEquals(1L, report.get("sqlCount"));
        assertEquals(0L, report.get("sqlCompletedCount"));
        assertEquals(1L, report.get("sqlInFlight"));
        metric.sql(1_000_000, false, false, null);
        assertEquals(1L, report.get("sqlInFlight"));
    }

    @Test
    void eventStreamKeepsItsRequestTraceUntilTheLastEvent() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/ai/stream"));
        var writer = new ServerSentEventHttpMessageWriter();
        var type = ResolvableType.forClassWithGenerics(ServerSentEvent.class, String.class);
        new AiHttpObservationWebFilter().filter(exchange.mutate().principal(Mono.just(login)).build(), observed ->
                controller.stream(observed).flatMap(response -> writer.write(response.getBody(), type,
                        MediaType.TEXT_EVENT_STREAM, observed.getResponse(), Map.of()))).block(WAIT);
        String trace = exchange.getResponse().getHeaders().getFirst("X-Arte-Trace-Id");
        String body = exchange.getResponse().getBodyAsString().block(WAIT);
        String frame = ServerSentEvent.builder(trace).build().format() + trace + "\n\n";
        assertEquals(frame.repeat(2), body);
        var report = report(controller.metric.get());
        assertEquals(trace, report.get("traceId"));
        assertEquals((long) body.getBytes(StandardCharsets.UTF_8).length, report.get("responseBytes"));
        assertEquals(List.of(trace, trace, trace), controller.traces);
        assertTrue(controller.noAuthenticationOnDb.get());
    }

    private static Map<String, Object> report(RequestObservation metric) {
        assertNotNull(metric);
        await().atMost(WAIT).until(() -> metric.report() != null);
        return metric.report();
    }

    @RestController
    static class Probe {
        final ExecutionContextFactory factory;
        final AiR2dbcTestDatabase database;
        final Scheduler scheduler;
        final List<String> traces = new CopyOnWriteArrayList<>();
        final AtomicBoolean noAuthenticationOnDb = new AtomicBoolean(true);
        final AtomicReference<RequestObservation> metric = new AtomicReference<>();

        Probe(AiR2dbcTestDatabase database, Scheduler scheduler) {
            this.database = database;
            this.scheduler = scheduler;
            factory = new ExecutionContextFactory((name, tenant, workspace, scopes) -> read().then(Mono.delay(Duration.ofMillis(40)))
                    .thenReturn(new ExecutionAuthorization(new ExecutionPrincipal("subject", name, ExecutionPrincipal.Kind.USER),
                            tenant, workspace, scopes, "grant")), Clock.systemUTC());
        }

        Mono<Integer> read() {
            return Mono.defer(() -> {
                metric.compareAndSet(null, RequestObservation.current());
                traces.add(MDC.get(CoreConstant.LOG_TRACE_ID));
                if (SecurityContextHolder.getContext().getAuthentication() != null) noAuthenticationOnDb.set(false);
                return database.sql("SELECT 1").mapValue(Integer.class).one();
            }).subscribeOn(scheduler);
        }

        private Mono<com.arte.ai.common.execution.ExecutionContext> authorize(ServerWebExchange exchange) {
            return exchange.getPrincipal().cast(Authentication.class).flatMap(login -> {
                var request = new ExecutionContextRequest("tenant", "workspace", Set.of("read"), Duration.ofSeconds(10),
                        RequestObservation.currentTraceId(), null, null, null);
                return factory.create(login, request);
            });
        }

        @PostMapping(value = {"/ai/probe", "/article/ai/probe"}, produces = MediaType.TEXT_PLAIN_VALUE)
        Mono<String> probe(ServerWebExchange exchange) {
            return authorize(exchange).flatMap(context -> Mono.delay(Duration.ofMillis(25))
                    .then(read()).thenReturn(context.traceId()));
        }

        @PostMapping(value = "/ai/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        Mono<ResponseEntity<Flux<ServerSentEvent<String>>>> stream(ServerWebExchange exchange) {
            return authorize(exchange).map(context -> {
                var body = Flux.range(1, 2).delayElements(Duration.ofMillis(25))
                        .concatMap(ignored -> read().thenReturn(ServerSentEvent.builder(context.traceId()).build()));
                return ResponseEntity.ok().body(body);
            });
        }
    }
}
