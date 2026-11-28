package com.arte.ai.admission;

import com.arte.app.platform.ai.R2dbcBudgetSettlementService;
import com.arte.app.platform.ai.R2dbcExecutionOutboxStore;
import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import com.arte.ai.application.execution.LocalExecutionEventNotifier;
import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.entry.DefaultChatService;
import com.arte.ai.application.execution.*;
import com.arte.ai.application.gateway.DefaultModelGateway;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.execution.ExecutionEvent;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.context.ExecutionRuntimeContext;
import com.arte.ai.infrastructure.http.ChatCompletionsSseProtocolAdapter;
import com.arte.ai.infrastructure.http.GenerationJson;
import com.arte.ai.infrastructure.http.HttpConnectionRuntime;
import com.arte.ai.infrastructure.provider.deepseek.DeepSeekGenerationProviderAdapter;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.persistence.mybatis.MybatisExecutionPersistence;
import com.arte.ai.pojo.budget.BudgetCommands;
import com.arte.ai.pojo.budget.BudgetReservation;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.entry.EntryRequests;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.adapter.GenerationRoute;
import com.arte.ai.spi.credential.ConnectionCredentialResolver;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.testing.TestAiConfiguration;
import com.arte.ai.testing.TestAuthorizationResolver;
import com.arte.ai.testing.TestAuthorizations;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.sun.net.httpserver.HttpServer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 执行与预算使用独立数据库和本地 HTTP／SSE。默认使用 H2，可显式指定本机 MySQL 以验证真实锁和提交。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 16:14 ✾
 */
public class DispatchIntegrationTest {
    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final String USAGE = "{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}";

    private static AiExecutionProperties retrySettings(AiExecutionProperties.DispatchLimits limits) {
        return new AiExecutionProperties(true, false, 4, Duration.ofMillis(100), Duration.ofSeconds(3),
                Duration.ofSeconds(3), Duration.ofDays(1), limits,
                new AiExecutionProperties.Retry(3, Duration.ofMillis(100), Duration.ofMillis(200)));
    }

    private static void pollAfterBackoff(Rig rig) throws Exception {
        Thread.sleep(230);
        rig.worker.pollOnce().block(WAIT);
    }

    private static String chunk(String text, String finish, String usage) {
        return "data: {\"id\":\"response\",\"model\":\"deepseek-actual\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\""
                + text + "\"},\"finish_reason\":" + (finish == null ? "null" : "\"" + finish + "\"")
                + "}],\"usage\":" + usage + "}\n\n";
    }

    private static final class Rig implements AutoCloseable {
        final DataSource dataSource;
        final Runnable cleanupDatabase;
        final reactor.core.scheduler.Scheduler db = Schedulers.newBoundedElastic(8, 256, "dispatch-db-test");
        final reactor.core.scheduler.Scheduler timer = Schedulers.newSingle("dispatch-timer-test");
        final java.util.concurrent.ExecutorService httpThreads = Executors.newFixedThreadPool(4);
        final HttpServer server;
        final AtomicInteger requests = new AtomicInteger();
        final LocalDispatchNotifier dispatchNotifier = new LocalDispatchNotifier();
        final List<String> requestBodies = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        final AtomicBoolean failSettlement = new AtomicBoolean();
        volatile String body = chunk("你好", "stop", USAGE) + "data: [DONE]\n\n";
        volatile String tail = "";
        volatile long pause;
        volatile int firstHttpStatus = 200;
        volatile int subsequentHttpStatus = 200;
        final JdbcTemplate jdbc;
        final AdmissionFixture fixture;
        final HttpConnectionRuntime transport;
        final DefaultModelGateway gateway;
        final AdmissionAuthorization authorization;
        final AiExecutionProperties settings;
        final DefaultInvocationCoordinator coordinator;
        final DefaultChatService chat;
        final DefaultExecutionControl control;
        final DefaultExecutionEventService reading;
        final InvocationDispatchWorker worker;
        final R2dbcExecutionOutboxStore outbox;

        Rig() throws Exception {
            this(false);
        }

        Rig(boolean insufficientBudget) throws Exception {
            this(insufficientBudget, retrySettings(null));
        }

        Rig(boolean insufficientBudget, AiExecutionProperties settings) throws Exception {
            this.settings = settings;
            String mysqlUrl = System.getenv("ARTE_R4_AI_MYSQL_ADMIN_URL");
            if (mysqlUrl == null) {
                var h2 = new JdbcDataSource();
                h2.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
                dataSource = h2;
                cleanupDatabase = () -> new JdbcTemplate(h2).execute("DROP ALL OBJECTS");
            } else {
                assertTrue(mysqlUrl.startsWith("jdbc:mysql://"), "Requires the isolated MySQL instance");
                URI url = URI.create(mysqlUrl.substring("jdbc:".length()));
                assertTrue("127.0.0.1".equals(url.getHost()) && "/mysql".equals(url.getPath())
                        && url.getUserInfo() == null && url.getFragment() == null, "Requires the isolated loopback mysql database");
                String password = System.getenv("ARTE_R4_MYSQL_ADMIN_PASSWORD");
                assertNotNull(password, "Set the isolated MySQL admin password");
                var admin = new JdbcTemplate(new DriverManagerDataSource(mysqlUrl, "root", password));
                String database = "arte_r4_test_" + UUID.randomUUID().toString().replace("-", "");
                admin.execute("CREATE DATABASE " + database + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
                cleanupDatabase = () -> admin.execute("DROP DATABASE " + database);
                dataSource = new DriverManagerDataSource(
                        mysqlUrl.replaceFirst("/mysql(?=\\?|$)", "/" + database), "root", password);
            }
            try {
                new ResourceDatabasePopulator(new ClassPathResource("arte-ai-ddl-mysql.sql")).execute(dataSource);
            } catch (RuntimeException exception) {
                cleanupDatabase.run();
                throw exception;
            }
            jdbc = new JdbcTemplate(dataSource);
            var database = AiR2dbcTestDatabase.connect(dataSource);
            var settlement = new R2dbcBudgetSettlementService(database.client(), database.transactions(),
                    new JacksonExecutionRecordCodec(), new LocalExecutionEventNotifier());
            outbox = new R2dbcExecutionOutboxStore(database.client(), database.transactions(), settlement, settings);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(httpThreads);
            server.createContext("/", exchange -> {
                int requestNumber = requests.incrementAndGet();
                requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                int status = requestNumber == 1 ? firstHttpStatus : subsequentHttpStatus;
                exchange.sendResponseHeaders(status, 0);
                if (status != 200) {
                    exchange.close();
                    return;
                }
                try (var output = exchange.getResponseBody()) {
                    output.write(body.getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    if (pause > 0) {
                        Thread.sleep(pause);
                    }
                    output.write(tail.getBytes(StandardCharsets.UTF_8));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                } catch (java.io.IOException cancelled) { /* 测试中的客户端取消可关闭服务端连接。 */ } finally {
                    exchange.close();
                }
            });
            server.start();
            var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var base = AdmissionFixture.properties();
            var old = base.connections().getFirst();
            var connection = new ConnectionDefinition(old.definition(), "deepseek", ChatCompletionsSseProtocolAdapter.DEFINITION,
                    URI.create(origin + "/v1"), old.credential(), old.state(), old.connectTimeout(), old.responseTimeout(), 65536);
            var binding = base.bindings().getFirst();
            var properties = new TestAiConfiguration(true, base.dataSourceBean(), base.releaseRef(), base.persistence(), base.limits(),
                    base.grants(), base.capabilities(), List.of(new ResolvedBinding(binding.definition(), binding.capability(),
                    binding.connection(), "deepseek-chat", binding.contextWindowTokens(), binding.rate())), List.of(connection),
                    base.rates(), insufficientBudget ? base.budgets().stream().map(budget ->
                    new ControlConfiguration.Budget(budget.budgetRef(), budget.owner(), AdmissionFixture.money("0.000001"), budget.rate())).toList()
                    : base.budgets());
            fixture = new AdmissionFixture(dataSource, db, new JacksonExecutionRecordCodec(), properties,
                    () -> {
                    }, dispatchNotifier::committed);
            var clock = Clock.systemUTC();
            authorization = TestAuthorizations.create(new TestAuthorizationResolver(properties), properties, clock);
            var generation = new com.arte.ai.config.ChatCompletionsSseOptions(65536, 65536, null);
            ConnectionCredentialResolver credentials = (secret, context) -> Mono.just(new ConnectionCredentialResolver.BearerCredential("local-test-token"));
            transport = new HttpConnectionRuntime(fixture.catalog::resolveConnection, authorization, credentials, new com.arte.ai.config.HttpRuntimeOptions(2, 4, 4, Duration.ofSeconds(2), 65536), clock, new com.arte.ai.infrastructure.http.HttpEgressPolicy(() -> List.of(origin)));
            gateway = new DefaultModelGateway(fixture.catalog, fixture.catalog, fixture.catalog::resolveConnection, List.of(new GenerationRoute<>(
                    new DeepSeekGenerationProviderAdapter(properties.capabilities(), GenerationJson.mapper(65536)),
                    new ChatCompletionsSseProtocolAdapter<>(GenerationJson.mapper(65536), generation), transport)), clock);
            coordinator = coordinator(budgetFault());
            chat = new DefaultChatService(authorization, fixture.conversations, fixture.catalog, fixture.contexts, coordinator, clock, fixture.executions, fixture.executions, fixture.properties.deployment());
            control = new DefaultExecutionControl(authorization, fixture.executions, coordinator);
            reading = new DefaultExecutionEventService(authorization, fixture.executions, fixture.executions, fixture.payloads);
            worker = new InvocationDispatchWorker(outbox, fixture.executions, coordinator, settings, timer, dispatchNotifier);
            fixture.initializeBudget("alice");
        }

        DefaultInvocationCoordinator coordinator(BudgetService budgets) {
            return coordinator(budgets, fixture.executions);
        }

        DefaultInvocationCoordinator coordinator(BudgetService budgets, ExecutionLookupStore lookups) {
            var dispatcher = new GenerationDispatcher(authorization, fixture.catalog, fixture.catalog, fixture.catalog.readAdapter(), fixture.catalog.policyProvider(), fixture.catalog.admissionGuard(), fixture.executions, fixture.executions, outbox, fixture.payloads, fixture.payloads, budgets, gateway, fixture.properties.deployment(), settings, Clock.systemUTC(), null)
                    .executionLookups(lookups);
            return new DefaultInvocationCoordinator(fixture.coordinator, dispatcher, fixture.executions, null);
        }

        BudgetService budgetFault() {
            return new BudgetService() {
                public Mono<StoreOutcome<BudgetReservation>> reserve(BudgetCommands.Reserve value) {
                    return fixture.executions.reserve(value);
                }

                public Mono<StoreOutcome<BudgetReservation>> settle(BudgetCommands.Settle value) {
                    return failSettlement.compareAndSet(true, false) ? Mono.error(new IllegalStateException("injected settlement failure"))
                            : fixture.executions.settle(value);
                }

                public Mono<BudgetCommands.Account> account(ExecutionOwner owner, String ref) {
                    return fixture.executions.account(owner, ref);
                }

                public Mono<BudgetReservation> reservation(ExecutionOwner owner, String ref) {
                    return fixture.executions.reservation(owner, ref);
                }
            };
        }

        Conversation conversation() {
            return fixture.conversations.create("test", null, List.of(), fixture.context("alice", "create")).block(WAIT);
        }

        AcceptedExecution submit(Conversation conversation, String key) {
            var context = fixture.context("alice", key);
            return chat.submit(fixture.chatRequest(conversation.conversationId(), 0, "hello", context), context).block(WAIT);
        }

        AcceptedExecution submitWithAttempts(Conversation conversation, String key, int attempts, Duration timeout) {
            var original = fixture.context("alice", key);
            var context = new ExecutionContext(original.executionId(), original.traceId(),
                    original.authorization(), Clock.systemUTC().instant().plus(timeout), original.parentExecutionId(),
                    original.budgetRef(), original.releaseRef(), original.idempotencyKey());
            var input = fixture.chatRequest(conversation.conversationId(), 0, "hello", context);
            var options = new ExecutionOptions(context.deadline(), attempts, input.options().maxOutputBytes(), 0, 0, timeout);
            return chat.submit(new com.arte.ai.pojo.entry.EntryRequests.Chat(input.conversationId(), input.expectedVersion(),
                    input.parentTurnId(), input.supersedesTurnId(), input.context(), input.capability(), input.binding(),
                    input.generationOptions(), options), context).block(WAIT);
        }

        Invocation invocation(AcceptedExecution value) {
            return fixture.executions.find(AdmissionFixture.owner("alice-id"), value.executionId()).block(WAIT);
        }

        Attempt attempt(Invocation value) {
            return fixture.executions.findAttempt(AdmissionFixture.owner("alice-id"),
                    value.request().context().executionId(), value.activeAttemptId()).block(WAIT);
        }

        BudgetCommands.Account account() {
            return fixture.executions.account(AdmissionFixture.owner("alice-id"), "alice-budget").block(WAIT);
        }

        void expireOutbox() {
            jdbc.update("UPDATE arte_ai_outbox SET lease_until=0 WHERE kind='DISPATCH'");
        }

        void expireAttempt(Attempt value) throws Exception {
            var expired = new Attempt(value.attemptId(), value.invocationId(), value.attemptNumber(), value.workerId(), value.fencingToken(),
                    value.createdAt().plusMillis(1), value.version(), value.state(), value.dispatch(), value.remoteRequestId(),
                    value.budgetReservationId(), value.usage(), value.error(), value.createdAt(), value.updatedAt());
            jdbc.update("UPDATE arte_ai_attempt SET workspace_snapshot=? WHERE id_key=?", fixture.codec.encode(expired), CanonicalJson.key(value.attemptId()));
            Thread.sleep(5);
        }

        @Override
        public void close() {
            worker.stop();
            transport.close();
            server.stop(0);
            httpThreads.shutdownNow();
            timer.dispose();
            db.dispose();
            cleanupDatabase.run();
        }
    }

    @Test
    public void cancelBeforeDispatchNeverCallsProviderAndWorkerCanRecover() throws Exception {
        try (var rig = new Rig()) {
            var accepted = rig.submit(rig.conversation(), "cancel-before-send");
            var context = rig.fixture.context("alice", "cancel");
            var receipt = rig.control.request(new ExecutionControlRequest("cancel", accepted.executionId(), "cancel-key", ControlReceipt.Command.CANCEL), context).block(WAIT);
            assertEquals(ControlReceipt.Outcome.ACCEPTED, receipt.outcome());
            assertEquals(Integer.valueOf(1), rig.worker.pollOnce().block(WAIT));
            assertEquals(0, rig.requests.get());
            assertEquals(Invocation.State.CANCELLED, rig.invocation(accepted).state());
            assertEquals(0, rig.account().held().amount().signum());
            assertEquals(0, rig.account().charged().amount().signum());
        }
    }

    @Test
    public void cancelReservedButUndispatchedAttemptRecoversBudgetRelease() throws Exception {
        try (var rig = new Rig()) {
            var accepted = rig.submit(rig.conversation(), "cancel-reserved");
            var invocation = rig.invocation(accepted);
            var owner = AdmissionFixture.owner("alice-id");
            var attempt = rig.fixture.executions.createAttempt(new ExecutionCommands.CreateAttempt(
                    new ExecutionCommands.Version(owner, accepted.executionId(), invocation.version()), "reserved-attempt", "crashed-worker", Duration.ofSeconds(3))).block(WAIT).value();
            invocation = rig.invocation(accepted);
            var reservation = rig.fixture.executions.reserve(new BudgetCommands.Reserve(
                    ExecutionCommands.Guard.from(owner, invocation, attempt), "reserved-budget", AdmissionFixture.money("1"), AdmissionFixture.RATE, Duration.ofHours(1))).block(WAIT).value();
            rig.control.request(new ExecutionControlRequest("cancel-reserved", accepted.executionId(), "cancel-reserved", ControlReceipt.Command.CANCEL),
                    rig.fixture.context("alice", "cancel")).block(WAIT);
            rig.failSettlement.set(true);
            // 第一次释放失败保留 Outbox；重投可释放，不发出模型请求。
            rig.worker.pollOnce().block(WAIT);
            assertEquals(0, rig.jdbc.queryForObject("SELECT delivered FROM arte_ai_outbox WHERE kind='DISPATCH'", Integer.class).intValue());
            assertEquals(BudgetReservation.State.RESERVED, rig.fixture.executions.reservation(owner, reservation.reservationId()).block(WAIT).state());
            rig.expireOutbox();
            rig.worker.pollOnce().block(WAIT);
            assertEquals(BudgetReservation.State.RELEASED, rig.fixture.executions.reservation(owner, reservation.reservationId()).block(WAIT).state());
            assertEquals(0, rig.account().held().amount().signum());
            assertEquals(0, rig.requests.get());
            assertEquals(Invocation.State.CANCELLED, rig.invocation(accepted).state());
        }
    }

    @Test
    public void cancelRunningHttpStreamAcrossInstancesPreservesPartialResultAndUnknownCost() throws Exception {
        try (var rig = new Rig()) {
            rig.body = chunk("已收到的部分回复", null, "null");
            rig.pause = 10000;
            rig.tail = chunk("迟到回复", "stop", USAGE) + "data: [DONE]\n\n";
            var accepted = rig.submit(rig.conversation(), "cancel-stream");
            var finished = rig.worker.pollOnce().toFuture();
            // 等首批耐久输出，确保确实在停止远端流而不是取消尚未派发的调用。
            for (int i = 0; i < 200; i++) {
                var events = rig.fixture.executions.replay(AdmissionFixture.owner("alice-id"), new ExecutionEvent.Cursor(accepted.executionId(), 0), 100).block(WAIT).value().events();
                if (events.stream().anyMatch(event -> event.kind() == ExecutionEvent.Kind.OUTPUT)) break;
                Thread.sleep(25);
            }
            assertEquals(1, rig.requests.get());
            var other = new MybatisExecutionPersistence(rig.dataSource, rig.fixture.codec, rig.db);
            var receipt = other.requestControl(AdmissionFixture.owner("alice-id"),
                    new ExecutionControlRequest("other-instance", accepted.executionId(), "stop-stream", ControlReceipt.Command.CANCEL)).block(WAIT).value();
            assertEquals(ControlReceipt.Outcome.ACCEPTED, receipt.outcome());
            finished.get(5, java.util.concurrent.TimeUnit.SECONDS);
            var invocation = rig.invocation(accepted);
            assertEquals(Invocation.State.UNKNOWN, invocation.state());
            assertEquals("INVOCATION_CANCELLED", invocation.error().code());
            assertNotNull(invocation.result());
            assertTrue(invocation.result().partial());
            var result = (InvocationResult.Generation) rig.reading.result(accepted.executionId(), rig.fixture.context("alice", "read-cancelled")).block(WAIT);
            assertEquals("已收到的部分回复", ((ChatMessage.Text) result.value().outputs().getFirst().content().getFirst()).text());
            var attempt = rig.attempt(invocation);
            assertEquals(BudgetReservation.State.PENDING_RECONCILIATION, rig.fixture.executions.reservation(AdmissionFixture.owner("alice-id"), attempt.budgetReservationId()).block(WAIT).state());
            assertTrue(rig.account().held().amount().signum() > 0);
            assertEquals(0, rig.account().charged().amount().signum());
            // 原 Outbox 重投仅恢复结算，不再次派发供应商。
            rig.expireOutbox();
            rig.worker.pollOnce().block(WAIT);
            assertEquals(1, rig.requests.get());
            assertEquals(Invocation.State.UNKNOWN, rig.invocation(accepted).state());
            // 用户主动停止只解除聊天占用：新问题是独立执行，不使用停止轮次的提问／部分回答。
            var held = rig.account().held();
            rig.pause = 0;
            rig.tail = "";
            rig.body = chunk("新问题的回答", "stop", USAGE) + "data: [DONE]\n\n";
            var nextContext = rig.fixture.context("alice", "after-stop");
            var next = rig.chat.submit(rig.fixture.chatRequest(invocation.conversation().conversationId(), 1,
                    "停止后重新提问", nextContext), nextContext).block(WAIT);
            assertNotEquals(accepted.executionId(), next.executionId());
            rig.worker.pollOnce().block(WAIT);
            assertEquals(2, rig.requests.get());
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(next).state());
            var payload = GenerationJson.mapper(65536).readTree(rig.requestBodies.get(1)).get("messages");
            assertEquals(1, payload.size());
            assertEquals("停止后重新提问", payload.get(0).get("content").asText());
            assertEquals(Invocation.State.UNKNOWN, rig.invocation(accepted).state());
            assertEquals(held, rig.account().held());
            assertEquals(BudgetReservation.State.PENDING_RECONCILIATION,
                    rig.fixture.executions.reservation(AdmissionFixture.owner("alice-id"), attempt.budgetReservationId()).block(WAIT).state());
        }
    }

    @Test
    public void nextRoundUsesOwnedCommittedHistoryAndReplayKeepsOriginalContext() throws Exception {
        try (var rig = new Rig()) {
            var conversation = rig.conversation();
            var first = rig.submit(conversation, "first");
            rig.worker.pollOnce().block(WAIT);
            var current = rig.fixture.context("alice", "second");
            var second = rig.chat.submit(rig.fixture.chatRequest(conversation.conversationId(), 1, "second question", current), current).block(WAIT);
            rig.worker.pollOnce().block(WAIT);
            var payload = GenerationJson.mapper(65536).readTree(rig.requestBodies.get(1)).get("messages");
            assertEquals(3, payload.size());
            assertEquals("user", payload.get(0).get("role").asText());
            assertEquals("hello", payload.get(0).get("content").asText());
            assertEquals("assistant", payload.get(1).get("role").asText());
            assertEquals("你好", payload.get(1).get("content").asText());
            assertEquals("second question", payload.get(2).get("content").asText());
            var snapshot = rig.fixture.contexts.find(rig.invocation(second).contextSnapshotId(), rig.fixture.context("alice", "read")).block(WAIT);
            assertEquals(List.of(rig.invocation(first).conversation().turnId()), snapshot.history().turnIds());
            var turn = rig.fixture.conversations.turn(conversation.conversationId(), rig.invocation(second).conversation().turnId(), current).block(WAIT);
            assertEquals("second question", ((ChatMessage.Text) turn.userMessage().content().getFirst()).text());
            var next = rig.fixture.context("alice", "third");
            rig.chat.submit(rig.fixture.chatRequest(conversation.conversationId(), 2, "third question", next), next).block(WAIT);
            rig.worker.pollOnce().block(WAIT);
            var replayContext = rig.fixture.context("alice", "second");
            assertEquals(second, rig.chat.submit(rig.fixture.chatRequest(conversation.conversationId(), 1, "second question", replayContext), replayContext).block(WAIT));
            var conflict = assertThrows(AdmissionException.class, () -> rig.chat.submit(
                    rig.fixture.chatRequest(conversation.conversationId(), 1, "changed question", replayContext), replayContext).block(WAIT));
            assertEquals(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT, conflict.getResultCode());
            assertEquals(3, rig.requests.get());
            assertEquals(3, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_turn", Long.class).longValue());
        }
    }

    @Test
    public void ordinaryUnknownCanSubmitAnIndependentQuestionWithoutResendingTheOriginal() throws Exception {
        try (var rig = new Rig()) {
            rig.body = chunk("partial", null, "null");
            var conversation = rig.conversation();
            var first = rig.submit(conversation, "first");
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.UNKNOWN, rig.invocation(first).state());
            var current = rig.fixture.context("alice", "second");
            var next = rig.chat.submit(rig.fixture.chatRequest(conversation.conversationId(), 1, "next", current), current).block(WAIT);
            var snapshot = rig.fixture.contexts.find(rig.invocation(next).contextSnapshotId(), rig.fixture.context("alice", "read")).block(WAIT);
            assertNull(snapshot.history());
            assertEquals(1, snapshot.messages().size());
            assertEquals("next", ((ChatMessage.Text) snapshot.messages().getFirst().content().getFirst()).text());
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.UNKNOWN, rig.invocation(first).state());
            assertEquals(2, rig.requests.get());
            assertEquals(2, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_turn", Long.class).longValue());
        }
    }

    @Test
    public void knownFailedPartialOutputIsExcludedFromNextRoundContext() throws Exception {
        try (var rig = new Rig()) {
            rig.body = chunk("partial", "length", USAGE) + "data: [DONE]\n\n";
            var conversation = rig.conversation();
            var first = rig.submit(conversation, "first");
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.FAILED, rig.invocation(first).state());
            rig.body = chunk("complete", "stop", USAGE) + "data: [DONE]\n\n";
            var current = rig.fixture.context("alice", "second");
            var second = rig.chat.submit(rig.fixture.chatRequest(conversation.conversationId(), 1, "next", current), current).block(WAIT);
            rig.worker.pollOnce().block(WAIT);
            var snapshot = rig.fixture.contexts.find(rig.invocation(second).contextSnapshotId(), rig.fixture.context("alice", "read")).block(WAIT);
            assertNull(snapshot.history());
            assertEquals(1, snapshot.messages().size());
            assertEquals("next", ((ChatMessage.Text) snapshot.messages().getFirst().content().getFirst()).text());
            assertEquals(2, rig.requests.get());
        }
    }

    @Test
    public void historyIsBoundedToTenRecentTurnsAndCapacityOverflowIsExplicit() throws Exception {
        try (var rig = new Rig()) {
            var conversation = rig.conversation();
            AcceptedExecution latest = null;
            for (int i = 0; i < 12; i++) {
                var current = rig.fixture.context("alice", "round-" + i);
                latest = rig.chat.submit(rig.fixture.chatRequest(conversation.conversationId(), i, "question-" + i, current), current).block(WAIT);
                rig.worker.pollOnce().block(WAIT);
            }
            var snapshot = rig.fixture.contexts.find(rig.invocation(latest).contextSnapshotId(), rig.fixture.context("alice", "read")).block(WAIT);
            assertEquals(10, snapshot.history().turnIds().size());
            assertEquals(21, snapshot.messages().size());
            assertEquals("question-1", ((ChatMessage.Text) snapshot.messages().getFirst().content().getFirst()).text());
            var current = rig.fixture.context("alice", "small-capacity");
            var original = rig.fixture.chatRequest(conversation.conversationId(), 12, "next", current);
            var selection = new ContextRequest(original.context().messages(), null, List.of(), List.of(), null,
                    new ContextBudget(1024, 128, 256, 0));
            var limited = new EntryRequests.Chat(original.conversationId(), original.expectedVersion(), null, null,
                    selection, original.capability(), original.binding(), original.generationOptions(), original.options());
            var error = assertThrows(AdmissionException.class, () -> rig.chat.submit(limited, current).block(WAIT));
            assertEquals(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED, error.getResultCode());
            assertEquals(12, rig.requests.get());
            assertEquals(12, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_turn", Long.class).longValue());
        }
    }

    @Test
    public void chatWorkerAndQueriesProduceDurableResultAndReportedCharge() throws Exception {
        try (var rig = new Rig()) {
            var accepted = rig.submit(rig.conversation(), "submit");
            assertEquals(Invocation.State.ACCEPTED, rig.invocation(accepted).state());
            assertEquals(1, rig.worker.pollOnce().block(WAIT).intValue());
            var completed = rig.control.status(accepted.executionId(), rig.fixture.context("alice", "status")).block(WAIT);
            assertEquals(Invocation.State.SUCCEEDED, completed.state());
            var result = (InvocationResult.Generation) rig.reading.result(accepted.executionId(), rig.fixture.context("alice", "result")).block(WAIT);
            assertEquals("你好", ((ChatMessage.Text) result.value().outputs().getFirst().content().getFirst()).text());
            assertEquals(Usage.Basis.PROVIDER_REPORTED, result.value().usage().basis());
            assertEquals(0, rig.account().held().amount().signum());
            assertEquals(0, rig.account().charged().amount().compareTo(new BigDecimal("0.000007")));
            assertEquals(1, rig.requests.get());
            assertEquals(0, rig.worker.pollOnce().block(WAIT).intValue());
            var page = rig.reading.replay(new ExecutionEvent.Cursor(accepted.executionId(), 0), 256,
                    rig.fixture.context("alice", "events")).block(WAIT).value();
            assertEquals(ExecutionEvent.Kind.BUDGET_CHANGED, page.events().getLast().kind());
            assertTrue(page.events().stream().anyMatch(event -> event.kind() == ExecutionEvent.Kind.TERMINAL));
            assertTrue(page.events().stream().anyMatch(event -> event.kind() == ExecutionEvent.Kind.OUTPUT));
            for (int i = 0; i < page.events().size(); i++) {
                assertEquals(i + 1, page.events().get(i).sequence());
            }
        }
    }

    @Test
    public void repeatedSubmissionAndRedeliveryPreserveIdentityAndCallModelOnce() throws Exception {
        try (var rig = new Rig()) {
            var conversation = rig.conversation();
            var first = rig.submit(conversation, "same-key");
            var repeated = rig.submit(conversation, "same-key");
            assertEquals(first, repeated);
            var message = rig.fixture.executions.claim(OutboxMessage.Kind.DISPATCH, "manual", Duration.ofSeconds(3), 1).block(WAIT).getFirst();
            rig.coordinator.dispatch(message, ExecutionRuntimeContext.start(rig.invocation(first).request().context())).block(WAIT);
            rig.expireOutbox();
            rig.worker.pollOnce().block(WAIT);
            assertEquals(1, rig.requests.get());
            assertEquals(1, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_attempt", Long.class).longValue());
            assertEquals(first, rig.submit(conversation, "same-key"));
            var stale = assertThrows(AdmissionException.class, () -> rig.coordinator.dispatch(message,
                    ExecutionRuntimeContext.start(rig.invocation(first).request().context())).block(WAIT));
            assertEquals(ResultCodeEnum.AI_LEASE_LOST, stale.getResultCode());
        }
    }

    @Test
    public void interruptedProviderKeepsPartialResultUnknownOutcomeAndHeldBudget() throws Exception {
        try (var rig = new Rig()) {
            rig.body = chunk("partial", null, "null");
            var accepted = rig.submit(rig.conversation(), "submit");
            rig.worker.pollOnce().block(WAIT);
            var invocation = rig.invocation(accepted);
            assertEquals(Invocation.State.UNKNOWN, invocation.state());
            assertEquals(ExecutionError.Certainty.UNKNOWN, invocation.error().certainty());
            assertTrue(invocation.result().partial());
            var result = (InvocationResult.Generation) rig.reading.result(accepted.executionId(), rig.fixture.context("alice", "result")).block(WAIT);
            assertFalse(result.value().complete());
            assertEquals("partial", ((ChatMessage.Text) result.value().outputs().getFirst().content().getFirst()).text());
            assertEquals(BudgetReservation.State.PENDING_RECONCILIATION, rig.fixture.executions.reservation(
                    AdmissionFixture.owner("alice-id"), rig.attempt(invocation).budgetReservationId()).block(WAIT).state());
            assertTrue(rig.account().held().amount().signum() > 0);
            assertEquals(0, rig.account().charged().amount().signum());
            assertEquals(1, rig.requests.get());
        }
    }

    @Test
    public void successfulOutputWithoutUsageDoesNotInventAFreeCall() throws Exception {
        try (var rig = new Rig()) {
            rig.body = chunk("answer", "stop", "null") + "data: [DONE]\n\n";
            var accepted = rig.submit(rig.conversation(), "submit");
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertTrue(rig.account().held().amount().signum() > 0);
            assertEquals(BudgetReservation.State.PENDING_RECONCILIATION, rig.fixture.executions.reservation(
                    AdmissionFixture.owner("alice-id"), rig.attempt(rig.invocation(accepted)).budgetReservationId()).block(WAIT).state());
        }
    }

    @Test
    public void knownTruncatedResponseFailsWithPartialBytesAndKnownCharge() throws Exception {
        try (var rig = new Rig()) {
            rig.body = chunk("partial", "length", USAGE) + "data: [DONE]\n\n";
            var accepted = rig.submit(rig.conversation(), "submit");
            rig.worker.pollOnce().block(WAIT);
            var invocation = rig.invocation(accepted);
            assertEquals(Invocation.State.FAILED, invocation.state());
            assertEquals("MODEL_OUTPUT_INCOMPLETE", invocation.error().code());
            assertTrue(invocation.result().partial());
            assertEquals(0, rig.account().held().amount().signum());
            assertEquals(0, rig.account().charged().amount().compareTo(new BigDecimal("0.000007")));
        }
    }

    @Test
    public void settlementFailureIsRecoveredFromTerminalWithoutAnotherModelRequest() throws Exception {
        try (var rig = new Rig()) {
            rig.failSettlement.set(true);
            var accepted = rig.submit(rig.conversation(), "submit");
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertTrue(rig.account().held().amount().signum() > 0);
            assertEquals(0, rig.jdbc.queryForObject("SELECT delivered FROM arte_ai_outbox WHERE kind='DISPATCH'", Integer.class).intValue());
            rig.expireOutbox();
            rig.worker.pollOnce().block(WAIT);
            assertEquals(0, rig.account().held().amount().signum());
            assertEquals(1, rig.requests.get());
            assertEquals(1, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_settlement", Long.class).longValue());
        }
    }

    @Test
    public void queriesReauthorizeAndRejectCrossOwnerOrMissingReadScope() throws Exception {
        try (var rig = new Rig()) {
            var accepted = rig.submit(rig.conversation(), "submit");
            var unavailable = assertThrows(AdmissionException.class, () -> rig.reading.result(accepted.executionId(),
                    rig.fixture.context("alice", "early")).block(WAIT));
            assertEquals(ResultCodeEnum.AI_RESULT_NOT_AVAILABLE, unavailable.getResultCode());
            rig.worker.pollOnce().block(WAIT);
            var denied = assertThrows(AdmissionException.class, () -> rig.reading.result(accepted.executionId(),
                    rig.fixture.context("bob", "other")).block(WAIT));
            assertEquals(ResultCodeEnum.AI_NOT_FOUND, denied.getResultCode());
            assertThrows(AccessDeniedException.class, () -> rig.control.status(accepted.executionId(),
                    rig.fixture.context("alice", "scope", Set.of(AdmissionAuthorization.INVOKE))).block(WAIT));
            assertEquals(1, rig.requests.get());
        }
    }

    private void expiredRecovery(boolean dispatched) throws Exception {
        try (var rig = new Rig()) {
            var accepted = rig.submit(rig.conversation(), "submit");
            var initial = rig.invocation(accepted);
            var owner = AdmissionFixture.owner("alice-id");
            var created = rig.fixture.executions.createAttempt(new ExecutionCommands.CreateAttempt(
                    new ExecutionCommands.Version(owner, accepted.executionId(), initial.version()), "abandoned", "old-worker",
                    Duration.ofSeconds(1))).block(WAIT).value();
            var running = rig.invocation(accepted);
            rig.fixture.executions.reserve(new BudgetCommands.Reserve(ExecutionCommands.Guard.from(owner, running, created),
                    "abandoned-reservation", AdmissionFixture.money("1"), AdmissionFixture.RATE, Duration.ofDays(1))).block(WAIT);
            var attempt = rig.attempt(running);
            if (dispatched) {
                attempt = rig.fixture.executions.markDispatch(new ExecutionCommands.Dispatch(
                        ExecutionCommands.Guard.from(owner, running, attempt), "original-remote-operation")).block(WAIT).value();
            }
            rig.expireAttempt(attempt);
            rig.worker.pollOnce().block(WAIT);
            assertEquals(dispatched ? Invocation.State.UNKNOWN : Invocation.State.INTERRUPTED, rig.invocation(accepted).state());
            assertEquals(0, rig.requests.get());
            assertEquals(dispatched ? BudgetReservation.State.PENDING_RECONCILIATION : BudgetReservation.State.RELEASED,
                    rig.fixture.executions.reservation(owner, "abandoned-reservation").block(WAIT).state());
            assertEquals(dispatched ? 1 : 0, rig.account().held().amount().signum());
            assertTrue(rig.attempt(rig.invocation(accepted)).fencingToken() > attempt.fencingToken());
        }
    }

    @Test
    public void expiredUndispatchedAttemptIsStoppedAndReleased() throws Exception {
        expiredRecovery(false);
    }

    @Test
    public void expiredPossiblySentAttemptIsUnknownAndNeverResent() throws Exception {
        expiredRecovery(true);
    }

    /**
     * ER-6 使用真实租约、自动扫描及单调计时，不通过改写过期时间模拟收尾时延。
     */
    @Test
    public void er6AutomaticLeaseRecoveryIsMeasuredWithoutAnotherProviderRequest() throws Exception {
        var settings = retrySettings(null);
        try (var rig = new Rig(false, settings)) {
            var conversation = rig.conversation();
            var accepted = rig.submit(conversation, "er6-worker-recovery");
            var owner = AdmissionFixture.owner("alice-id");
            var invocation = rig.invocation(accepted);
            var attempt = rig.fixture.executions.createAttempt(new ExecutionCommands.CreateAttempt(
                    new ExecutionCommands.Version(owner, accepted.executionId(), invocation.version()),
                    "er6-abandoned", "crashed-worker", settings.attemptLease())).block(WAIT).value();
            rig.fixture.executions.reserve(new BudgetCommands.Reserve(ExecutionCommands.Guard.from(owner, rig.invocation(accepted), attempt),
                    "er6-held", AdmissionFixture.money("1"), AdmissionFixture.RATE, Duration.ofDays(1))).block(WAIT);
            attempt = rig.fixture.executions.markDispatch(new ExecutionCommands.Dispatch(
                    ExecutionCommands.Guard.from(owner, rig.invocation(accepted), rig.attempt(rig.invocation(accepted))), "original-operation")).block(WAIT).value();
            var stale = ExecutionCommands.Guard.from(owner, rig.invocation(accepted), attempt);
            var abandoned = rig.fixture.executions.claim(OutboxMessage.Kind.DISPATCH, "crashed-worker", settings.outboxLease(), 1).block(WAIT).getFirst();
            Instant eligible = attempt.leaseExpiresAt().isAfter(abandoned.leaseExpiresAt()) ? attempt.leaseExpiresAt() : abandoned.leaseExpiresAt();
            var entered = new java.util.concurrent.atomic.AtomicReference<Instant>();
            var elapsed = new java.util.concurrent.atomic.AtomicLong();
            var done = new java.util.concurrent.CountDownLatch(1);
            var measured = new com.arte.ai.api.execution.InvocationCoordinator() {
                public Mono<AcceptedExecution> submit(InvocationSubmission<?> value) {
                    return rig.coordinator.submit(value);
                }

                public Mono<Void> dispatch(OutboxMessage message, ExecutionRuntimeContext runtime) {
                    return Mono.defer(() -> {
                        entered.compareAndSet(null, Instant.now());
                        long started = System.nanoTime();
                        return rig.coordinator.dispatch(message, runtime).doOnSuccess(ignored -> {
                            elapsed.set(System.nanoTime() - started);
                            done.countDown();
                        });
                    });
                }

                public Mono<Invocation> reconcile(ExecutionCommands.Version target, ExecutionRuntimeContext runtime) {
                    return rig.coordinator.reconcile(target, runtime);
                }

                public Mono<ControlReceipt> control(ExecutionControlRequest request, ExecutionContext context) {
                    return rig.coordinator.control(request, context);
                }
            };
            var replacement = new InvocationDispatchWorker(rig.outbox, rig.fixture.executions, measured, settings, rig.timer);
            replacement.start();
            try {
                assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS), "automatic recovery must complete");
                long discovered = Duration.between(eligible, entered.get()).toNanos();
                assertTrue(discovered >= 0, "must not recover before both leases expire");
                assertTrue(discovered <= settings.pollInterval().toNanos(), "discovery must fit one configured recovery scan");
                assertEquals(Invocation.State.UNKNOWN, rig.invocation(accepted).state());
                assertNull(rig.fixture.executions.conversationExecutionState(owner, conversation.conversationId()).block(WAIT).activeExecution());
                assertEquals(BudgetReservation.State.PENDING_RECONCILIATION, rig.fixture.executions.reservation(owner, "er6-held").block(WAIT).state());
                assertEquals(AdmissionFixture.money("1"), rig.account().held());
                assertEquals(0, rig.requests.get());
                assertFalse(rig.fixture.executions.commitCompletion(new ExecutionCommands.Complete(stale, "stale-worker",
                        new ExecutionPayload.Terminal(Invocation.State.UNKNOWN, null, new ExecutionError("STALE_WORKER", ExecutionError.Phase.INVOCATION,
                                false, ExecutionError.SideEffect.POSSIBLE, ExecutionError.Certainty.UNKNOWN, "isolated-trace")), Usage.unknown(), null)).block(WAIT).successful());
                String report = "{\"attemptLeaseMs\":" + settings.attemptLease().toMillis()
                        + ",\"outboxLeaseMs\":" + settings.outboxLease().toMillis() + ",\"pollIntervalMs\":" + settings.pollInterval().toMillis()
                        + ",\"discoveryMs\":" + discovered / 1_000_000.0 + ",\"handlerMs\":" + elapsed.get() / 1_000_000.0
                        + ",\"afterEligibleMs\":" + (discovered + elapsed.get()) / 1_000_000.0 + ",\"providerRequests\":0,\"status\":\"PASS\"}";
                System.out.println("ER6_WORKER_RECOVERY " + report);
                String destination = System.getProperty("arte.ai.test.er6-report");
                if (destination != null)
                    java.nio.file.Files.writeString(java.nio.file.Path.of(destination), report + "\n");
            } finally {
                replacement.stop();
            }
        }
    }

    @Test
    public void leaseHeartbeatsCoverSlowModelAndWorkerAcknowledgesAfterCompletion() throws Exception {
        try (var rig = new Rig()) {
            rig.body = chunk("partial", null, "null");
            rig.tail = chunk("done", "stop", USAGE) + "data: [DONE]\n\n";
            rig.pause = 4200;
            var accepted = rig.submit(rig.conversation(), "submit");
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertEquals(1, rig.requests.get());
            assertEquals(1, rig.jdbc.queryForObject("SELECT delivered FROM arte_ai_outbox WHERE kind='DISPATCH'", Integer.class).intValue());
            assertTrue(rig.attempt(rig.invocation(accepted)).version() >= 4);
        }
    }

    @Test
    public void slowCancellationReadDoesNotInterruptRunningModel() throws Exception {
        try (var rig = new Rig()) {
            rig.body = chunk("partial", null, "null");
            rig.tail = chunk("done", "stop", USAGE) + "data: [DONE]\n\n";
            rig.pause = 1100;
            AtomicInteger polls = new AtomicInteger();
            ExecutionLookupStore lookups = new ExecutionLookupStore() {
                @Override
                public Mono<Invocation> find(ExecutionOwner owner, String invocationId) {
                    return rig.fixture.executions.find(owner, invocationId);
                }

                @Override
                public Mono<Attempt> findAttempt(ExecutionOwner owner, String invocationId, String attemptId) {
                    return rig.fixture.executions.findAttempt(owner, invocationId, attemptId);
                }

                @Override
                public Mono<Boolean> cancellationRequested(ExecutionOwner owner, String invocationId) {
                    return Mono.defer(() -> {
                        Mono<Boolean> current = rig.fixture.executions.cancellationRequested(owner, invocationId);
                        if (polls.getAndIncrement() == 0) {
                            return Mono.delay(Duration.ofMillis(550)).then(current);
                        }
                        return current;
                    });
                }
            };
            var accepted = rig.submit(rig.conversation(), "slow-cancel-read");
            var worker = new InvocationDispatchWorker(rig.outbox, rig.fixture.executions,
                    rig.coordinator(rig.fixture.executions, lookups), rig.settings, rig.timer);

            worker.pollOnce().block(WAIT);

            assertTrue(polls.get() > 1);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertEquals(1, rig.requests.get());
            assertEquals(1, rig.jdbc.queryForObject("SELECT delivered FROM arte_ai_outbox WHERE kind='DISPATCH'", Integer.class).intValue());
        }
    }

    @Test
    public void twoWorkerInstancesClaimTheSameDatabaseWithoutDuplicateModelCalls() throws Exception {
        try (var rig = new Rig()) {
            rig.body = chunk("partial", null, "null");
            rig.tail = chunk("done", "stop", USAGE) + "data: [DONE]\n\n";
            rig.pause = 200;
            var accepted = rig.submit(rig.conversation(), "submit");
            var secondStore = new com.arte.ai.persistence.mybatis.MybatisExecutionPersistence(rig.dataSource, rig.fixture.codec, rig.db);
            var secondPayloads = new com.arte.ai.persistence.mybatis.MybatisPayloadPersistence(rig.dataSource, rig.fixture.codec, rig.db);
            var secondDispatcher = new GenerationDispatcher(rig.authorization, rig.fixture.catalog, rig.fixture.catalog, rig.fixture.catalog.readAdapter(), rig.fixture.catalog.policyProvider(), rig.fixture.catalog.admissionGuard(), secondStore, secondStore, rig.outbox, secondPayloads, secondPayloads, secondStore, rig.gateway, rig.fixture.properties.deployment(), rig.settings, Clock.systemUTC(), null);
            var secondCoordinator = new DefaultInvocationCoordinator(rig.fixture.coordinator, secondDispatcher, secondStore, null);
            var secondWorker = new InvocationDispatchWorker(rig.outbox, secondStore, secondCoordinator, rig.settings, rig.timer);
            var counts = Mono.zip(rig.worker.pollOnce(), secondWorker.pollOnce()).block(WAIT);
            assertEquals(1, counts.getT1() + counts.getT2());
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertEquals(1, rig.requests.get());
            assertEquals(1, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_attempt", Long.class).longValue());
            assertEquals(1, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_settlement", Long.class).longValue());
        }
    }

    @Test
    public void automaticWorkerLoopCompletesAndCanBeStopped() throws Exception {
        try (var rig = new Rig()) {
            var accepted = rig.submit(rig.conversation(), "submit");
            rig.worker.start();
            assertTrue(rig.worker.isRunning());
            Flux.interval(Duration.ofMillis(50)).onBackpressureLatest()
                    .concatMap(ignored -> Mono.fromCallable(() -> rig.jdbc.queryForObject(
                            "SELECT delivered FROM arte_ai_outbox WHERE kind='DISPATCH'", Integer.class)).subscribeOn(rig.db))
                    .filter(delivered -> delivered == 1).next().block(WAIT);
            rig.worker.stop();
            assertFalse(rig.worker.isRunning());
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertEquals(1, rig.requests.get());
        }
    }

    @Test
    public void committedWakeupCompletesAtomicDispatchAndSettlementBeforeRecoveryScan() throws Exception {
        var settings = new AiExecutionProperties(true, false, 2, Duration.ofMinutes(1), Duration.ofMinutes(2),
                Duration.ofMinutes(2), Duration.ofDays(1));
        try (var rig = new Rig(false, settings)) {
            var notifier = rig.dispatchNotifier;
            var worker = new InvocationDispatchWorker(rig.outbox, rig.fixture.executions,
                    rig.coordinator(rig.fixture.executions), settings, rig.timer, notifier);
            var committed = new java.util.concurrent.CountDownLatch(1);
            var wake = notifier.commits().subscribe(ignored -> committed.countDown());
            try {
                worker.start();
                // 提交提示驱动真实网关、预算和结算闭环；空库后的即时性另由 Worker 调度测试验证。
                var barrier = new java.util.concurrent.CountDownLatch(1);
                rig.timer.schedule(barrier::countDown);
                assertTrue(barrier.await(5, java.util.concurrent.TimeUnit.SECONDS));
                var accepted = rig.submit(rig.conversation(), "automatic-wakeup");
                assertTrue(committed.await(5, java.util.concurrent.TimeUnit.SECONDS));
                Flux.interval(Duration.ofMillis(20)).concatMap(ignored -> Mono.fromCallable(() -> rig.jdbc.queryForObject(
                                "SELECT delivered FROM arte_ai_outbox WHERE kind='DISPATCH'", Integer.class)).subscribeOn(rig.db))
                        .filter(delivered -> delivered == 1).next().block(WAIT);
                assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
                assertEquals(1, rig.requests.get());
                assertEquals(1, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_settlement", Integer.class).intValue());
                notifier.wakeWorker();
                assertEquals(Integer.valueOf(0), worker.pollOnce().block(WAIT));
            } finally {
                worker.stop();
                wake.dispose();
            }
        }
    }

    @Test
    public void insufficientBudgetFailsBeforeModelDispatch() throws Exception {
        try (var rig = new Rig(true)) {
            var accepted = rig.submit(rig.conversation(), "submit");
            rig.worker.pollOnce().block(WAIT);
            var failed = rig.invocation(accepted);
            assertEquals(Invocation.State.FAILED, failed.state());
            assertEquals("INSUFFICIENT_BUDGET", failed.error().code());
            assertEquals(Attempt.Dispatch.NOT_STARTED, rig.attempt(failed).dispatch());
            assertEquals(0, rig.requests.get());
            assertEquals(0, rig.account().held().amount().signum());
            assertEquals(0, rig.account().charged().amount().signum());
        }
    }

    @Test
    public void atomicPreparationSendsHttpOnceAndSettlesTheReservation() throws Exception {
        try (var rig = new Rig()) {
            var accepted = rig.submit(rig.conversation(), "atomic-http");
            var worker = new InvocationDispatchWorker(rig.outbox, rig.fixture.executions,
                    rig.coordinator(rig.fixture.executions), rig.settings, rig.timer);
            assertEquals(Integer.valueOf(1), worker.pollOnce().block(WAIT));
            assertEquals(1, rig.requests.get());
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertEquals(BudgetReservation.State.SETTLED, rig.fixture.executions.reservation(AdmissionFixture.owner("alice-id"),
                    rig.attempt(rig.invocation(accepted)).budgetReservationId()).block(WAIT).state());
            worker.pollOnce().block(WAIT);
            assertEquals(1, rig.requests.get());
        }
    }

    @Test
    public void atomicPreparationWithInsufficientBudgetNeverSendsHttp() throws Exception {
        try (var rig = new Rig(true)) {
            var accepted = rig.submit(rig.conversation(), "atomic-budget");
            var worker = new InvocationDispatchWorker(rig.outbox, rig.fixture.executions,
                    rig.coordinator(rig.fixture.executions), rig.settings, rig.timer);
            worker.pollOnce().block(WAIT);
            assertEquals(0, rig.requests.get());
            assertEquals(Invocation.State.FAILED, rig.invocation(accepted).state());
            assertEquals(Attempt.Dispatch.NOT_STARTED, rig.attempt(rig.invocation(accepted)).dispatch());
            assertEquals(0, rig.account().held().amount().signum());
        }
    }

    @Test
    public void acceptedExecutionThatExpiresInQueueEndsWithoutCreatingAnAttempt() throws Exception {
        try (var rig = new Rig()) {
            var conversation = rig.conversation();
            var context = rig.fixture.context("alice", "short-timeout");
            var original = rig.fixture.chatRequest(conversation.conversationId(), 0, "hello", context);
            var shortOptions = new ExecutionOptions(java.time.Instant.now().plusSeconds(1), 1, 4096, 0, 0, Duration.ofSeconds(1));
            var request = new com.arte.ai.pojo.entry.EntryRequests.Chat(original.conversationId(), original.expectedVersion(),
                    null, null, original.context(), original.capability(), original.binding(), original.generationOptions(), shortOptions);
            var accepted = rig.chat.submit(request, context).block(WAIT);
            Thread.sleep(1100);
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.TIMED_OUT, rig.invocation(accepted).state());
            assertNull(rig.invocation(accepted).activeAttemptId());
            assertEquals(0, rig.requests.get());
            assertEquals(0, rig.account().held().amount().signum());
            assertEquals(1, rig.jdbc.queryForObject("SELECT delivered FROM arte_ai_outbox WHERE kind='DISPATCH'", Integer.class).intValue());
        }
    }

    @Test
    public void regenerationStreamsAsAnIndependentCallAndBillsBothReplies() throws Exception {
        try (var rig = new Rig()) {
            var conversation = rig.conversation();
            var original = rig.submit(conversation, "original");
            rig.worker.pollOnce().block(WAIT);
            var originalSnapshot = rig.invocation(original);
            var context = rig.fixture.context("alice", "regenerate");
            var regenerate = new com.arte.ai.pojo.entry.EntryRequests.Regenerate(original.executionId(), 1,
                    rig.fixture.chatRequest(conversation.conversationId(), 1, "unused", context).options());
            var accepted = rig.chat.regenerate(regenerate, context).block(WAIT);
            rig.body = chunk("new complete reply", "stop", USAGE) + "data: [DONE]\n\n";
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertEquals(originalSnapshot, rig.invocation(original));
            assertEquals(2, rig.requests.get());
            var json = GenerationJson.mapper(65536);
            assertEquals(json.readTree(rig.requestBodies.get(0)).path("messages"), json.readTree(rig.requestBodies.get(1)).path("messages"));
            assertEquals(0, rig.account().held().amount().signum());
            assertEquals(0, rig.account().charged().amount().compareTo(new BigDecimal("0.000014")));
            var owner = AdmissionFixture.owner("alice-id");
            var turn = rig.fixture.executions.findTurn(owner, conversation.conversationId(), originalSnapshot.conversation().turnId()).block(WAIT);
            assertEquals(List.of(original.executionId(), accepted.executionId()), turn.invocationIds());
            assertEquals(accepted.executionId(), turn.selectedInvocationId());
            var current = rig.fixture.conversations.find(conversation.conversationId(), rig.fixture.context("alice", "read")).block(WAIT);
            var nextContext = rig.fixture.context("alice", "next");
            var next = rig.chat.submit(rig.fixture.chatRequest(current.conversationId(), current.version(), "next question", nextContext), nextContext).block(WAIT);
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(next).state());
            var messages = json.readTree(rig.requestBodies.get(2)).path("messages");
            assertEquals(3, messages.size());
            assertEquals("new complete reply", messages.get(1).path("content").asString());
            assertEquals(2, rig.fixture.executions.findTurn(owner, current.conversationId(), rig.invocation(next).conversation().turnId()).block(WAIT).sequence());
        }
    }

    @Test
    public void rejected429RetriesWithIndependentAttemptsAndReleasedBudget() throws Exception {
        try (var rig = new Rig()) {
            rig.firstHttpStatus = 429;
            var accepted = rig.submitWithAttempts(rig.conversation(), "safe-retry", 3, AdmissionFixture.TIMEOUT);
            var deadline = rig.invocation(accepted).request().options().deadline();
            rig.worker.pollOnce().block(WAIT);
            var queued = rig.invocation(accepted);
            assertEquals(Invocation.State.QUEUED, queued.state());
            var previous = rig.attempt(rig.invocation(accepted));
            assertEquals("PROVIDER_HTTP_429", previous.error().code());
            assertEquals(BudgetReservation.State.RELEASED, rig.fixture.executions.reservation(AdmissionFixture.owner("alice-id"),
                    previous.budgetReservationId()).block(WAIT).state());
            assertEquals(0, rig.fixture.executions.account(AdmissionFixture.owner("alice-id"), "alice-budget").block(WAIT).held().amount().signum());
            assertEquals(1, rig.requests.get());
            pollAfterBackoff(rig);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertEquals(2, rig.requests.get());
            var current = rig.attempt(rig.invocation(accepted));
            assertEquals(2, current.attemptNumber());
            assertNotEquals(previous.attemptId(), current.attemptId());
            assertNotEquals(previous.budgetReservationId(), current.budgetReservationId());
            assertNotEquals(previous.remoteRequestId(), current.remoteRequestId());
            assertEquals(deadline, rig.invocation(accepted).request().options().deadline());
            assertEquals(2, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_attempt", Integer.class).intValue());
            assertEquals(0, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_dispatch_permit", Integer.class).intValue());
        }
    }

    @Test
    public void retryExhaustionEndsOnceAndDoesNotHoldBudget() throws Exception {
        try (var rig = new Rig()) {
            rig.firstHttpStatus = rig.subsequentHttpStatus = 429;
            var accepted = rig.submitWithAttempts(rig.conversation(), "exhaust", 3, AdmissionFixture.TIMEOUT);
            rig.worker.pollOnce().block(WAIT);
            pollAfterBackoff(rig);
            pollAfterBackoff(rig);
            assertEquals(Invocation.State.FAILED, rig.invocation(accepted).state());
            assertEquals(3, rig.requests.get());
            assertEquals(3, rig.attempt(rig.invocation(accepted)).attemptNumber());
            assertEquals(0, rig.fixture.executions.account(AdmissionFixture.owner("alice-id"), "alice-budget").block(WAIT).held().amount().signum());
            rig.worker.pollOnce().block(WAIT);
            assertEquals(3, rig.requests.get());
        }
    }

    @Test
    public void uncertainServerFailureNeverRetriesEvenWithAttemptsAvailable() throws Exception {
        try (var rig = new Rig()) {
            rig.firstHttpStatus = 503;
            var accepted = rig.submitWithAttempts(rig.conversation(), "unsafe", 3, AdmissionFixture.TIMEOUT);
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.UNKNOWN, rig.invocation(accepted).state());
            assertEquals(BudgetReservation.State.PENDING_RECONCILIATION, rig.fixture.executions.reservation(AdmissionFixture.owner("alice-id"),
                    rig.attempt(rig.invocation(accepted)).budgetReservationId()).block(WAIT).state());
            pollAfterBackoff(rig);
            assertEquals(1, rig.requests.get());
        }
    }

    @Test
    public void permanentRejectionNeverRetriesAndReleasesReservation() throws Exception {
        try (var rig = new Rig()) {
            rig.firstHttpStatus = 401;
            var accepted = rig.submitWithAttempts(rig.conversation(), "permanent", 3, AdmissionFixture.TIMEOUT);
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.FAILED, rig.invocation(accepted).state());
            assertEquals(BudgetReservation.State.RELEASED, rig.fixture.executions.reservation(AdmissionFixture.owner("alice-id"),
                    rig.attempt(rig.invocation(accepted)).budgetReservationId()).block(WAIT).state());
            pollAfterBackoff(rig);
            assertEquals(1, rig.requests.get());
        }
    }

    @Test
    public void cancellationDuringRetryBackoffPreventsAnotherRequest() throws Exception {
        try (var rig = new Rig()) {
            rig.firstHttpStatus = 429;
            var accepted = rig.submitWithAttempts(rig.conversation(), "cancel-backoff", 3, AdmissionFixture.TIMEOUT);
            rig.worker.pollOnce().block(WAIT);
            rig.control.request(new ExecutionControlRequest("cancel-backoff", accepted.executionId(), "cancel", ControlReceipt.Command.CANCEL),
                    rig.fixture.context("alice", "cancel-reader")).block(WAIT);
            assertEquals(Invocation.State.CANCELLED, rig.invocation(accepted).state());
            pollAfterBackoff(rig);
            assertEquals(1, rig.requests.get());
            assertEquals(0, rig.fixture.executions.account(AdmissionFixture.owner("alice-id"), "alice-budget").block(WAIT).held().amount().signum());
        }
    }

    @Test
    public void rateLimitedInvocationStaysQueuedWithoutAttemptOrReservation() throws Exception {
        var limits = new AiExecutionProperties.DispatchLimits(true, 16, 8, 2, 8, 120, 60, 1, 60, Duration.ofSeconds(1));
        try (var rig = new Rig(false, retrySettings(limits))) {
            var first = rig.submit(rig.conversation(), "rate-first");
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(first).state());
            var secondConversation = rig.fixture.conversations.create("test", null, List.of(), rig.fixture.context("alice", "create-rate-second")).block(WAIT);
            var queued = rig.submit(secondConversation, "rate-second");
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.QUEUED, rig.invocation(queued).state());
            assertNull(rig.invocation(queued).activeAttemptId());
            assertEquals(1, rig.requests.get());
            assertEquals(1, rig.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_reservation", Integer.class).intValue());
            Thread.sleep(1100);
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(queued).state());
            assertEquals(2, rig.requests.get());
        }
    }

    @Test
    public void expiredUndispatchedAttemptRetriesWithoutResendingUnknownExecution() throws Exception {
        try (var rig = new Rig()) {
            var accepted = rig.submitWithAttempts(rig.conversation(), "crash-before-send", 3, AdmissionFixture.TIMEOUT);
            var invocation = rig.invocation(accepted);
            var attempt = rig.fixture.executions.createAttempt(new ExecutionCommands.CreateAttempt(new ExecutionCommands.Version(
                    AdmissionFixture.owner("alice-id"), accepted.executionId(), invocation.version()), "crashed", "dead-worker", Duration.ofSeconds(1))).block(WAIT).value();
            Thread.sleep(1100);
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.QUEUED, rig.invocation(accepted).state());
            assertEquals(0, rig.requests.get());
            pollAfterBackoff(rig);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertEquals(2, rig.attempt(rig.invocation(accepted)).attemptNumber());
            assertEquals(1, rig.requests.get());
            assertEquals(Attempt.Dispatch.NOT_STARTED, attempt.dispatch());
        }
    }

    @Test
    public void queuedRetryRecoversBudgetReleaseFailureOnAnotherWorker() throws Exception {
        try (var rig = new Rig()) {
            rig.firstHttpStatus = 429;
            var accepted = rig.submitWithAttempts(rig.conversation(), "retry-release-crash", 3, AdmissionFixture.TIMEOUT);
            rig.failSettlement.set(true);
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.QUEUED, rig.invocation(accepted).state());
            var oldAttempt = rig.attempt(rig.invocation(accepted));
            assertEquals(BudgetReservation.State.RESERVED, rig.fixture.executions.reservation(AdmissionFixture.owner("alice-id"),
                    oldAttempt.budgetReservationId()).block(WAIT).state());
            rig.jdbc.update("UPDATE arte_ai_outbox SET lease_until=0 WHERE kind='DISPATCH'");
            Thread.sleep(230);
            var replacement = new InvocationDispatchWorker(rig.outbox, rig.fixture.executions, rig.coordinator, rig.settings, rig.timer);
            replacement.pollOnce().block(WAIT);
            assertEquals(Invocation.State.SUCCEEDED, rig.invocation(accepted).state());
            assertEquals(2, rig.requests.get());
            assertEquals(BudgetReservation.State.RELEASED, rig.fixture.executions.reservation(AdmissionFixture.owner("alice-id"),
                    oldAttempt.budgetReservationId()).block(WAIT).state());
        }
    }

    @Test
    public void outboxReclaimCannotSkipDurableRetryBackoff() throws Exception {
        var settings = new AiExecutionProperties(true, false, 4, Duration.ofMillis(100), Duration.ofSeconds(3),
                Duration.ofSeconds(3), Duration.ofDays(1), null,
                new AiExecutionProperties.Retry(3, Duration.ofSeconds(5), Duration.ofSeconds(5)));
        try (var rig = new Rig(false, settings)) {
            rig.firstHttpStatus = 429;
            var accepted = rig.submitWithAttempts(rig.conversation(), "persisted-backoff", 3, AdmissionFixture.TIMEOUT);
            rig.worker.pollOnce().block(WAIT);
            rig.jdbc.update("UPDATE arte_ai_outbox SET lease_until=0 WHERE kind='DISPATCH'");
            var reduced = retrySettings(null);
            var replacement = new InvocationDispatchWorker(rig.outbox, rig.fixture.executions,
                    new DefaultInvocationCoordinator(rig.fixture.coordinator, new GenerationDispatcher(rig.authorization, rig.fixture.catalog, rig.fixture.catalog, rig.fixture.catalog.readAdapter(), rig.fixture.catalog.policyProvider(), rig.fixture.catalog.admissionGuard(), rig.fixture.executions, rig.fixture.executions, rig.outbox, rig.fixture.payloads, rig.fixture.payloads, rig.fixture.executions, rig.gateway, rig.fixture.properties.deployment(), reduced, Clock.systemUTC(), null), rig.fixture.executions, null), reduced, rig.timer);
            replacement.pollOnce().block(WAIT);
            assertEquals(Invocation.State.QUEUED, rig.invocation(accepted).state());
            assertEquals(1, rig.requests.get());
            assertEquals(1, rig.attempt(rig.invocation(accepted)).attemptNumber());
        }
    }

    @Test
    public void queuedRetryDeadlineExpiresWithoutAnotherProviderRequest() throws Exception {
        try (var rig = new Rig()) {
            rig.firstHttpStatus = 429;
            var accepted = rig.submitWithAttempts(rig.conversation(), "retry-deadline", 3, Duration.ofSeconds(2));
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.QUEUED, rig.invocation(accepted).state());
            Thread.sleep(2200);
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.TIMED_OUT, rig.invocation(accepted).state());
            assertEquals(1, rig.requests.get());
            assertEquals(0, rig.fixture.executions.account(AdmissionFixture.owner("alice-id"), "alice-budget").block(WAIT).held().amount().signum());
        }
    }

    @Test
    public void partialOutputFailureNeverRetriesWithAttemptsAvailable() throws Exception {
        try (var rig = new Rig()) {
            rig.body = chunk("partial text", null, "null") + "data: not-json\n\n";
            var accepted = rig.submitWithAttempts(rig.conversation(), "partial-no-retry", 3, AdmissionFixture.TIMEOUT);
            rig.worker.pollOnce().block(WAIT);
            assertEquals(Invocation.State.UNKNOWN, rig.invocation(accepted).state());
            pollAfterBackoff(rig);
            assertEquals(1, rig.requests.get());
            assertEquals(1, rig.attempt(rig.invocation(accepted)).attemptNumber());
        }
    }

}
