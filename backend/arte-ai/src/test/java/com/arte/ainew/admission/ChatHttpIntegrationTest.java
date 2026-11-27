package com.arte.ainew.admission;

import com.arte.ainew.api.context.ContextService;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.control.ChatConfigurationQueryService;
import com.arte.ainew.application.entry.DefaultChatService;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.pojo.context.ContextRequest;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.control.ControlConfiguration;
import com.arte.ainew.pojo.control.ResolvedBinding;
import com.arte.ainew.pojo.execution.GatewayCall;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.generation.GenerationSignal;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.ainew.testing.TestAiConfiguration;
import com.arte.ainew.testing.TestAuthorizationResolver;
import com.arte.ainew.testing.TestAuthorizations;
import com.arte.ainew.web.ConversationExceptionHandler;
import com.arte.ainew.web.ConversationHttpContext;
import com.arte.ainew.web.NewAiHttpContext;
import com.arte.ainew.web.controller.NewAiChatController;
import com.arte.ainew.web.controller.NewAiConfigurationController;
import com.arte.ainew.web.controller.NewAiConversationController;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HTTP 创建会话到耐久受理，使用隔离 H2、真实授权／Service／存储，不调用模型或当前数据库。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/7 16:28 ✾
 */
public class ChatHttpIntegrationTest {
    private static final String SUBMIT = "/ai-new/chat/turnsForChat";
    private static final Map<String, String> SCOPE = Map.of("tenantId", "tenant", "workspaceId", "workspace");
    private final JsonMapper json = JsonMapper.builder().build();
    private JdbcDataSource dataSource;
    private JdbcTemplate jdbc;
    private Scheduler scheduler;
    private AdmissionFixture fixture;
    private final AtomicInteger publicContextAssemblies = new AtomicInteger();
    private WebTestClient client;
    private Authentication authentication;
    private boolean clearAfterRequestCapture;
    private LocalValidatorFactoryBean validator;

    @BeforeEach
    public void setup() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("arte-ai-new-ddl-mysql.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        scheduler = Schedulers.newBoundedElastic(4, 128, "chat-http-test");
        fixture = new AdmissionFixture(dataSource, scheduler);
        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        configureHttp();
        login("alice");
        fixture.initializeBudget("alice");
    }

    private void configureHttp() {
        var httpContext = new NewAiHttpContext(fixture.factory, fixture.properties.deployment());
        var authorization = TestAuthorizations.create(new TestAuthorizationResolver(fixture.properties), fixture.properties, Clock.systemUTC());
        // A supported test gateway; discovery / admission must never call the provider.
        ModelGateway gateway = new ModelGateway() {
            @Override
            public boolean supportsTextChat(ResolvedBinding binding, ConnectionDefinition connection) {
                return true;
            }

            @Override
            public Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call) {
                throw new AssertionError("Discovery and admission must not dispatch the model");
            }
        };
        var discovery = new ChatConfigurationQueryService(fixture.properties.deployment(), authorization, fixture.catalog.entitlementAdapter(), fixture.catalog.readAdapter(), fixture.catalog.readAdapter(), () -> gateway, fixture.catalog.policyProvider());
        var executionBeans = new StaticListableBeanFactory();
        executionBeans.addBean("executionSettings", new com.arte.ainew.config.NewAiExecutionProperties(true, false, 4, null, null, null, null));
        client = bindHttp(
                        new NewAiConfigurationController(discovery, httpContext, fixture.properties.deployment()),
                        new NewAiConversationController(fixture.conversations, new ConversationHttpContext(httpContext, fixture.properties.deployment())),
                        new NewAiChatController(fixture.chat, fixture.catalog, httpContext, fixture.properties.deployment(), executionBeans.getBeanProvider(com.arte.ainew.config.NewAiExecutionProperties.class), fixture.conversations));
    }

    @AfterEach
    public void cleanup() {
        authentication = null;
        validator.close();
        jdbc.execute("DROP ALL OBJECTS");
        scheduler.dispose();
    }

    private void login(String name) {
        authentication = UsernamePasswordAuthenticationToken.authenticated(name, "unused", List.of());
    }

    private WebTestClient bindHttp(Object... controllers) {
        return WebTestClient.bindToController(controllers)
                .controllerAdvice(new ConversationExceptionHandler()).validator(validator)
                .webFilter((exchange, chain) -> {
                    Authentication captured = authentication;
                    if (clearAfterRequestCapture) authentication = null;
                    return chain.filter(exchange.mutate().principal(Mono.justOrEmpty(captured)).build());
                }).configureClient().responseTimeout(Duration.ofSeconds(10)).build();
    }

    private WebTestClient.RequestBodySpec post(String path) {
        return client.post().uri(path).contentType(MediaType.APPLICATION_JSON).header("Accept-Language", "en");
    }

    private EntityExchangeResult<byte[]> send(WebTestClient.RequestHeadersSpec<?> request, int status) {
        var result = request.exchange().expectBody().returnResult();
        assertEquals(status, result.getStatus().value());
        return result;
    }

    private JsonNode body(EntityExchangeResult<byte[]> result) {
        return json.readTree(result.getResponseBody());
    }

    private String create() throws Exception {
        return body(send(post("/ai-new/conversation/createConversation").header("Idempotency-Key", "create-" + UUID.randomUUID())
                .bodyValue(json.writeValueAsString(Map.of("scope", SCOPE, "title", "HTTP chat"))), 200))
                .path("data").path("conversationId").asString();
    }

    private Map<String, Object> request(String id, long version, String text) {
        var request = new LinkedHashMap<String, Object>();
        request.put("scope", SCOPE);
        request.put("conversationId", id);
        request.put("expectedVersion", version);
        request.put("text", text);
        request.put("capability", AdmissionFixture.CAP);
        request.put("binding", AdmissionFixture.BINDING);
        request.put("budgetRef", "alice-budget");
        request.put("maxInputTokens", 768);
        request.put("generationOptions", Map.of("maxOutputTokens", 128, "stopSequences", List.of()));
        request.put("timeoutSeconds", 60);
        return request;
    }

    private JsonNode submit(Map<String, Object> request, String key, int status) throws Exception {
        return body(send(post(SUBMIT).header("Idempotency-Key", key).bodyValue(json.writeValueAsString(request)), status));
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private com.arte.ainew.persistence.mybatis.JdbcChatCommandStore configurePublicCommands() {
        return configurePublicCommands(null);
    }

    private com.arte.ainew.persistence.mybatis.JdbcChatCommandStore configurePublicCommands(
            com.arte.ainew.infrastructure.http.HttpEgressPolicy egress) {
        return configurePublicCommands(egress, false);
    }

    private com.arte.ainew.persistence.mybatis.JdbcChatCommandStore configurePublicCommands(
            com.arte.ainew.infrastructure.http.HttpEgressPolicy egress, boolean thinking) {
        new ResourceDatabasePopulator(new ClassPathResource("arte-ai-chat-command-migration.sql")).execute(dataSource);
        var store = new com.arte.ainew.persistence.mybatis.JdbcChatCommandStore(dataSource, fixture.codec, scheduler);
        store.verifySchema();
        fixture.executions.withChatCommandGate(store);
        var beans = new StaticListableBeanFactory();
        beans.addBean("gateway", new ModelGateway() {
            @Override
            public boolean supportsTextChat(ResolvedBinding binding, ConnectionDefinition connection) {
                return true;
            }

            @Override
            public com.arte.ainew.pojo.thinking.ThinkingContracts.Capability thinking(ResolvedBinding binding, ConnectionDefinition connection) {
                return thinking ? new com.arte.ainew.pojo.thinking.ThinkingContracts.Capability(true,
                        List.of(new com.arte.ainew.pojo.thinking.ThinkingContracts.Option("off", "Off"),
                                new com.arte.ainew.pojo.thinking.ThinkingContracts.Option("high", "High")),
                        "off", com.arte.ainew.pojo.thinking.ThinkingContracts.Visibility.TEXT, true, false, 128) : null;
            }

            @Override
            public Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call) {
                throw new AssertionError("Preflight must not call the model");
            }
        });
        var guard = ((com.arte.ainew.infrastructure.control.ConfigurationAiAdmissionAuthorizationGuard) fixture.catalog.admissionGuard())
                .egress(egress, scheduler);
        var source = fixture.contexts;
        ContextService observed = new ContextService() {
            @Override
            public Mono<ContextSnapshot> assemble(ContextRequest request, ResolvedBinding binding, ExecutionContext current) {
                publicContextAssemblies.incrementAndGet();
                return source.assemble(request, binding, current);
            }

            @Override
            public Mono<ContextSnapshot> assembleForAssistant(ContextRequest request, ResolvedBinding binding,
                                                              ExecutionContext current, DefinitionRef profile) {
                return source.assembleForAssistant(request, binding, current, profile);
            }

            @Override
            public Mono<ContextSnapshot> find(String id, ExecutionContext current) {
                return source.find(id, current);
            }
        };
        var chat = new DefaultChatService(fixture.authorization, fixture.conversations, fixture.catalog, observed,
                fixture.coordinator, Clock.systemUTC(), fixture.executions, fixture.executions, fixture.properties.deployment());
        var publicCommands = new com.arte.ainew.application.entry.ChatCommandService(store, null, fixture.conversations, chat,
                fixture.coordinator, beans.getBeanProvider(com.arte.ainew.application.tool.chat.ToolChatService.class),
                beans.getBeanProvider(com.arte.ainew.application.tool.chat.ToolSetService.class),
                beans.getBeanProvider(com.arte.ainew.spi.assistant.AssistantContextAccess.class), fixture.authorization,
                guard, fixture.catalog.entitlementAdapter(), fixture.catalog.readAdapter(), fixture.catalog.policyProvider(), beans.getBeanProvider(ModelGateway.class), egress, scheduler,
                fixture.executions, Clock.systemUTC(), fixture.properties.limits(), true);
        var http = new NewAiHttpContext(fixture.factory, fixture.properties.deployment());
        client = bindHttp(new com.arte.ainew.web.controller.NewAiChatCommandController(publicCommands,
                                http, beans.getBeanProvider(com.arte.ainew.spi.auth.ToolManagementAccess.class), fixture.properties.deployment()),
                        new NewAiConversationController(fixture.conversations, new ConversationHttpContext(http, fixture.properties.deployment()),
                                java.util.Optional.of(publicCommands)),
                        new NewAiChatController(fixture.chat, fixture.catalog, http, fixture.properties.deployment()));
        return store;
    }

    private Map<String, Object> publicIntent(String id, String text) {
        var intent = new LinkedHashMap<String, Object>();
        intent.put("conversationId", id);
        intent.put("conversationVersion", 0);
        intent.put("defaultsVersion", 0);
        intent.put("text", text);
        intent.put("capability", AdmissionFixture.CAP);
        intent.put("binding", AdmissionFixture.BINDING);
        intent.put("modelBudgetRef", "alice-budget");
        intent.put("maxInputTokens", 768);
        intent.put("generation", Map.of("maxOutputTokens", 128, "stopSequences", List.of()));
        intent.put("timeoutSeconds", 60);
        return intent;
    }

    private JsonNode command(String action, Map<String, ?> payload, String key, int status) throws Exception {
        var request = post("/ai-new/chat/commands/" + action).bodyValue(json.writeValueAsString(payload));
        if (key != null) request.header("Idempotency-Key", key);
        return body(send(request, status)).path("data");
    }

    @Test
    public void publicPreviewAndOriginalReceiptAreReadAcrossRequests() throws Exception {
        configurePublicCommands();
        String id = create();
        var detail = body(send(post("/ai-new/conversation/getConversation")
                .bodyValue(json.writeValueAsString(Map.of("scope", SCOPE, "conversationId", id))), 200));
        assertTrue(detail.path("data").path("publicChatCommands").asBoolean());
        var intent = publicIntent(id, "公共发送");
        var query = Map.of("scope", SCOPE, "conversationId", id, "operationKey", "send-once");
        var preview = command("preflight", Map.of("scope", SCOPE, "intent", intent), null, 200);
        assertEquals("INVOCATION", preview.path("kind").asString());
        assertEquals(0, count("arte_ai_invocation"));
        assertEquals(0, count("arte_ai_turn"));
        String ticket = preview.path("confirmation").asString();
        var payload = Map.of("scope", SCOPE, "intent", intent, "confirmation", ticket);
        var accepted = command("send", payload, "send-once", 200);
        assertEquals("ACCEPTED", accepted.path("state").asString(), accepted.toString());
        assertEquals(accepted, command("status", query, null, 200));
        assertEquals(accepted, command("continue", query, "send-once", 200));
        assertEquals(accepted, command("send", payload, "send-once", 200));
        assertEquals(accepted, command("reconcile", query, "send-once", 200));
        assertEquals(accepted, command("withdraw", query, "send-once", 200));
        assertEquals(2, publicContextAssemblies.get(), "assemble once for preview and once for the new send");
        assertEquals(1, count("arte_ai_invocation"));
        assertEquals(1, count("arte_ai_turn"));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_outbox WHERE kind='DISPATCH'", Long.class).longValue());
        var changed = Map.of("scope", SCOPE, "intent", publicIntent(id, "异内容"), "confirmation", ticket);
        command("send", changed, "send-once", 409);
        login("bob");
        command("status", query, null, 404);
    }

    @Test
    public void preflightBindsThinkingToTheOriginalRequestAndRejectsUnsupportedValues() throws Exception {
        configurePublicCommands(null, true);
        String id = create();
        var intent = publicIntent(id, "thinking parameters");
        intent.put("generation", Map.of("maxOutputTokens", 128, "stopSequences", List.of(), "thinkingEffort", "high"));
        String ticket = command("preflight", Map.of("scope", SCOPE, "intent", intent), null, 200)
                .path("confirmation").asString();
        var changed = new LinkedHashMap<>(intent);
        changed.put("generation", Map.of("maxOutputTokens", 128, "stopSequences", List.of(), "thinkingEffort", "low"));
        command("preflight", Map.of("scope", SCOPE, "intent", changed), null, 400);
        var tooLong = new LinkedHashMap<>(intent);
        tooLong.put("generation", Map.of("maxOutputTokens", 129, "stopSequences", List.of(), "thinkingEffort", "high"));
        command("preflight", Map.of("scope", SCOPE, "intent", tooLong), null, 400);
        command("send", Map.of("scope", SCOPE, "intent", changed, "confirmation", ticket), "changed", 409);
        var accepted = command("send", Map.of("scope", SCOPE, "intent", intent, "confirmation", ticket), "thinking-send", 200);
        String invocationId = accepted.path("executionId").asString();
        var invocation = fixture.executions.find(AdmissionFixture.owner("alice-id"), invocationId).block(AdmissionFixture.TIMEOUT);
        assertNotNull(invocation);
        assertEquals("high", ((GenerationRequest) invocation.request().input()).options().thinkingEffort());
    }

    @Test
    public void durablePendingBlocksLegacyAndClosesAfterRestart() throws Exception {
        var store = configurePublicCommands();
        String id = create();
        var intent = publicIntent(id, "尚未提交底层");
        String confirmation = command("preflight", Map.of("scope", SCOPE, "intent", intent), null, 200)
                .path("confirmation").asString();
        var current = fixture.context("alice", "pending");
        var c = fixture.conversations.find(id, current).block(AdmissionFixture.TIMEOUT);
        var ticket = store.ticket(c, confirmation).block(AdmissionFixture.TIMEOUT);
        var pending = store.register(c, "pending", "test-digest", confirmation, ticket, com.arte.ainew.pojo.entry.ChatCommands.Confirmation.ONCE, current, () -> {
                })
                .block(AdmissionFixture.TIMEOUT);
        assertEquals(com.arte.ainew.pojo.entry.ChatCommands.State.PENDING, pending.status().state());
        var query = Map.of("scope", SCOPE, "conversationId", id);
        assertEquals("pending", command("status", query, null, 200).path("operationKey").asString());
        submit(request(id, 0, "旧入口"), "legacy-pending", 409);
        jdbc.update("UPDATE arte_ai_chat_command SET expires_ms=0");
        var restarted = new com.arte.ainew.persistence.mybatis.JdbcChatCommandStore(dataSource, fixture.codec, scheduler);
        // Set the stored command deadline as well, since the sweeper rechecks the authoritative plan under lock.
        var command = pending.command();
        var overdue = new com.arte.ainew.pojo.entry.ChatCommands.Registered(command.conversationId(), command.kind(), command.plan(), command.requestDigest(),
                command.executionId(), command.turnId(), command.downstreamKey(), command.releaseRef(), java.time.Instant.EPOCH);
        jdbc.update("UPDATE arte_ai_chat_command SET payload=?", fixture.codec.encode(overdue));
        assertEquals(Integer.valueOf(1), restarted.expire(64).block(AdmissionFixture.TIMEOUT));
        assertEquals("NOT_ACCEPTED", command("status", Map.of("scope", SCOPE, "conversationId", id, "operationKey", "pending"), null, 200)
                .path("state").asString());
        assertEquals(0, count("arte_ai_turn"));
        submit(request(id, 0, "占用解除"), "legacy-after-expiry", 202);
        assertEquals(1, count("arte_ai_turn"));
    }

    @Test
    public void rememberedScopeIsSharedAndRevocationInvalidatesReuseTicket() throws Exception {
        configurePublicCommands();
        String id = create();
        var intent = publicIntent(id, "记住本会话的确认范围");
        var query = Map.of("scope", SCOPE, "conversationId", id);
        var first = command("preflight", Map.of("scope", SCOPE, "intent", intent), null, 200);
        assertTrue(first.path("canRemember").asBoolean());
        assertFalse(first.path("canReuse").asBoolean());
        var accepted = command("send", Map.of("scope", SCOPE, "intent", intent, "confirmation", first.path("confirmation").asString(),
                "mode", "REMEMBER"), "remember", 200);
        assertEquals("ACCEPTED", accepted.path("state").asString());
        var confirmed = command("confirmation/get", query, null, 200);
        assertEquals(1, confirmed.path("version").asInt());
        String executionId = accepted.path("executionId").asString();
        var cancelled = fixture.executions.requestControl(AdmissionFixture.owner("alice-id"),
                new com.arte.ainew.pojo.execution.ExecutionControlRequest("cancel-scope-test", executionId, "cancel-scope-test",
                        com.arte.ainew.pojo.execution.ControlReceipt.Command.CANCEL)).block(AdmissionFixture.TIMEOUT);
        assertTrue(cancelled.successful());
        var next = publicIntent(id, "同范围追问");
        var c = fixture.conversations.find(id, fixture.context("alice", "query-scope-test")).block(AdmissionFixture.TIMEOUT);
        next.put("conversationVersion", c.version());
        var preview = command("preflight", Map.of("scope", SCOPE, "intent", next), null, 200);
        assertTrue(preview.path("canReuse").asBoolean(), preview.toString());
        var revoke = Map.of("scope", SCOPE, "conversationId", id, "version", confirmed.path("version").asLong());
        assertTrue(command("confirmation/revoke", revoke, null, 200).asBoolean());
        assertTrue(command("confirmation/get", query, null, 200).isNull());
        command("send", Map.of("scope", SCOPE, "intent", next, "confirmation", preview.path("confirmation").asString(),
                "mode", "REUSE"), "revoked-reuse", 409);
        assertEquals(1, count("arte_ai_turn"));
    }

    @Test
    public void concurrentPublicSubmissionsCreateOneTurnAndOriginalKeyWinsOnRetry() throws Exception {
        configurePublicCommands();
        String id = create();
        var intent = publicIntent(id, "两个入口同时发送");
        var draft = Map.of("scope", SCOPE, "intent", intent);
        String firstTicket = command("preflight", draft, null, 200).path("confirmation").asString();
        String secondTicket = command("preflight", draft, null, 200).path("confirmation").asString();
        var first = Map.of("scope", SCOPE, "intent", intent, "confirmation", firstTicket);
        var second = Map.of("scope", SCOPE, "intent", intent, "confirmation", secondTicket);

        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = pool.submit(() -> competingSend(first, "public-a", start));
            var b = pool.submit(() -> competingSend(second, "public-b", start));
            start.countDown();
            assertEquals(Set.of(200, 409), Set.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)));
        }
        var recent = command("recent", Map.of("scope", SCOPE, "conversationId", id), null, 200);
        assertEquals(1, recent.size());
        assertEquals("ACCEPTED", recent.get(0).path("state").asString());
        String key = recent.get(0).path("operationKey").asString();
        assertEquals(recent.get(0), command("send", "public-a".equals(key) ? first : second, key, 200));
        assertEquals(1, count("arte_ai_turn"));
        assertEquals(1, count("arte_ai_invocation"));
    }

    private int competingSend(Map<String, ?> payload, String key, CountDownLatch start) throws Exception {
        assertTrue(start.await(5, TimeUnit.SECONDS));
        return post("/ai-new/chat/commands/send").header("Idempotency-Key", key)
                .bodyValue(payload).exchange().expectBody().returnResult().getStatus().value();
    }

    @Test
    public void publicReceiptRollsBackWithOutboxAndContinueUsesOriginalIdentity() throws Exception {
        var store = configurePublicCommands();
        String id = create();
        var intent = publicIntent(id, "原键恢复");
        String ticket = command("preflight", Map.of("scope", SCOPE, "intent", intent), null, 200)
                .path("confirmation").asString();
        var payload = Map.of("scope", SCOPE, "intent", intent, "confirmation", ticket);
        var query = Map.of("scope", SCOPE, "conversationId", id, "operationKey", "outbox-retry");
        jdbc.execute("ALTER TABLE arte_ai_outbox ADD CONSTRAINT reject_public_dispatch CHECK (kind<>'DISPATCH')");
        command("send", payload, "outbox-retry", 500);
        var pending = command("status", query, null, 200);
        assertEquals("PENDING", pending.path("state").asString());
        assertTrue(pending.path("executionId").isNull());
        var conversation = fixture.conversations.find(id, fixture.context("alice", "recover-read")).block(AdmissionFixture.TIMEOUT);
        var registered = store.read(conversation, "outbox-retry").block(AdmissionFixture.TIMEOUT).command();
        assertEquals(0, count("arte_ai_invocation"));
        assertEquals(0, count("arte_ai_turn"));
        jdbc.execute("ALTER TABLE arte_ai_outbox DROP CONSTRAINT reject_public_dispatch");
        var accepted = command("continue", query, "outbox-retry", 200);
        assertEquals("ACCEPTED", accepted.path("state").asString());
        assertEquals(pending.path("deadline"), accepted.path("deadline"));
        assertEquals(registered.executionId(), accepted.path("executionId").asString());
        assertEquals(registered.turnId(), accepted.path("turnId").asString());
        assertNull(store.read(conversation, "outbox-retry").block(AdmissionFixture.TIMEOUT).command().plan());
        assertEquals(accepted, command("send", payload, "outbox-retry", 200));
        assertEquals(1, count("arte_ai_turn"));
        assertEquals(1, count("arte_ai_invocation"));
    }

    @Test
    public void defaultsHaveIndependentVersionsAndAStalePreviewCannotBeRegistered() throws Exception {
        configurePublicCommands();
        String id = create();
        var intent = publicIntent(id, "版本校验");
        var draft = Map.of("scope", SCOPE, "intent", intent);
        String original = command("preflight", draft, null, 200).path("confirmation").asString();
        var query = Map.of("scope", SCOPE, "conversationId", id);
        assertEquals(0, command("defaults/get", query, null, 200).path("version").asInt());
        var edit = Map.of("scope", SCOPE, "conversationId", id,
                "defaults", Map.of("expectedVersion", 0, "settings", Map.of("tools", List.of())));
        var applied = command("defaults/apply", edit, "apply-defaults", 200);
        assertEquals(1, applied.path("version").asInt());
        assertEquals(applied, command("defaults/apply", edit, "apply-defaults", 200));
        command("defaults/apply", edit, "stale-defaults", 409);
        command("send", Map.of("scope", SCOPE, "intent", intent, "confirmation", original), "stale-send", 409);
        assertEquals(0, count("arte_ai_chat_command"));
        intent.put("defaultsVersion", 1);
        String current = command("preflight", draft, null, 200).path("confirmation").asString();
        assertEquals("ACCEPTED", command("send", Map.of("scope", SCOPE, "intent", intent, "confirmation", current),
                "current-send", 200).path("state").asString());
    }

    @Test
    public void rateIncreaseInvalidatesPreviousConfirmationBeforeAdmission() throws Exception {
        configurePublicCommands();
        String id = create();
        var intent = publicIntent(id, "按显示费用确认");
        var draft = Map.of("scope", SCOPE, "intent", intent);
        var initial = command("preflight", draft, null, 200);
        var previous = fixture.properties;
        var changed = new TestAiConfiguration(previous.enabled(), previous.dataSourceBean(), previous.releaseRef(), previous.persistence(),
                previous.limits(), previous.grants(), previous.capabilities(), previous.bindings(), previous.connections(),
                List.of(new ControlConfiguration.Rate(AdmissionFixture.RATE, AdmissionFixture.money("3"), AdmissionFixture.money("4"))),
                previous.budgets());
        fixture = new AdmissionFixture(dataSource, scheduler, fixture.codec, changed);
        configurePublicCommands();
        command("send", Map.of("scope", SCOPE, "intent", intent, "confirmation", initial.path("confirmation").asString()),
                "old-quote", 409);
        assertEquals(0, count("arte_ai_chat_command"));
        assertEquals(0, count("arte_ai_invocation"));
        assertEquals(0, count("arte_ai_reservation"));
        var current = command("preflight", draft, null, 200);
        assertNotEquals(initial.path("fees"), current.path("fees"));
    }

    @Test
    public void egressPolicyRevisionChangeRequiresNewConfirmationEvenForSameDestination() throws Exception {
        var revision = new java.util.concurrent.atomic.AtomicLong(1);
        configurePublicCommands(new com.arte.ainew.infrastructure.http.HttpEgressPolicy(
                () -> List.of(java.net.URI.create("https://example.invalid")), revision::get));
        String id = create();
        var intent = publicIntent(id, "出口版本须重新确认");
        var draft = Map.of("scope", SCOPE, "intent", intent);
        var preview = command("preflight", draft, null, 200);
        revision.incrementAndGet();
        command("send", Map.of("scope", SCOPE, "intent", intent, "confirmation", preview.path("confirmation").asString()),
                "old-egress", 409);
        assertEquals(0, count("arte_ai_chat_command"));
        assertEquals(0, count("arte_ai_invocation"));
        var refreshed = command("preflight", draft, null, 200);
        var accepted = command("send", Map.of("scope", SCOPE, "intent", intent, "confirmation", refreshed.path("confirmation").asString()),
                "new-egress", 200);
        assertEquals("ACCEPTED", accepted.path("state").asString());
    }

    @Test
    public void deadlineCoversSubmissionAfterAuthorizationAndReturns504() throws Exception {
        var id = create();
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var entered = new java.util.concurrent.atomic.AtomicBoolean();
        var slow = new com.arte.ainew.api.entry.ChatService() {
            public reactor.core.publisher.Mono<com.arte.ainew.common.execution.AcceptedExecution> submit(
                    com.arte.ainew.pojo.entry.EntryRequests.Chat request, com.arte.ainew.common.execution.ExecutionContext context) {
                entered.set(true);
                return reactor.core.publisher.Mono.<com.arte.ainew.common.execution.AcceptedExecution>never()
                        .doOnCancel(() -> cancelled.set(true));
            }

            public reactor.core.publisher.Mono<com.arte.ainew.common.execution.AcceptedExecution> regenerate(
                    com.arte.ainew.pojo.entry.EntryRequests.Regenerate request, com.arte.ainew.common.execution.ExecutionContext context) {
                return reactor.core.publisher.Mono.never();
            }
        };
        client = bindHttp(new NewAiChatController(slow, fixture.catalog, new NewAiHttpContext(fixture.factory, fixture.properties.deployment()), fixture.properties.deployment()));
        var request = request(id, 0, "deadline");
        request.put("timeoutSeconds", 1);
        var response = submit(request, "deadline", 504);
        assertEquals(ResultCodeEnum.AI_DEADLINE_EXCEEDED.getCode(), response.path("code").asString());
        assertTrue(entered.get());
        assertTrue(cancelled.get());
        assertEquals(0, count("arte_ai_invocation"));
        assertEquals(0, count("arte_ai_turn"));
        var handler = new ConversationExceptionHandler();
        var exchange = org.springframework.mock.web.server.MockServerWebExchange.from(org.springframework.mock.http.server.reactive.MockServerHttpRequest.post(SUBMIT));
        assertEquals(504, handler.handle(new java.util.concurrent.TimeoutException(),
                exchange, Locale.ENGLISH).getStatusCode().value());
    }

    @Test
    public void acceptedResponseCorrespondsToCommittedInvocationTurnAndOutboxWithoutDispatch() throws Exception {
        var id = create();
        var response = submit(request(id, 0, "你好 世界\n  保留空白  "), "submit", 202);
        assertTrue(response.path("success").asBoolean());
        assertEquals(ResultCodeEnum.SUCCESS.getDesc(Locale.ENGLISH), response.path("desc").asString());
        var data = response.path("data");
        assertEquals(id, data.path("conversationId").asString());
        assertEquals("INVOCATION", data.path("kind").asString());
        assertEquals("你好 世界\n  保留空白  ", data.path("titleMetadata").path("title").asString());
        assertEquals(1, data.path("titleMetadata").path("metadataVersion").asLong());
        assertTrue(data.path("titleMetadata").path("autoTitleResolved").asBoolean());
        assertFalse(data.path("titleMetadata").has("previewText"));
        assertFalse(data.has("owner"));
        assertFalse(data.has("context"));
        assertFalse(data.has("state"));
        var stored = fixture.executions.find(AdmissionFixture.owner("alice-id"), data.path("invocationId").asString()).block();
        assertNotNull(stored);
        assertEquals(Invocation.State.ACCEPTED, stored.state());
        assertEquals(stored.acceptedAt().toString(), data.path("acceptedAt").asString());
        assertEquals(id, stored.conversation().conversationId());
        var input = (GenerationRequest) stored.request().input();
        assertEquals(ChatMessage.Role.USER, input.messages().getFirst().role());
        assertEquals("你好 世界\n  保留空白  ", ((ChatMessage.Text) input.messages().getFirst().content().getFirst()).text());
        assertEquals(Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.READ), stored.request().context().authorization().scopes());
        assertEquals("release-v1", stored.request().context().releaseRef());
        assertEquals(Duration.ofSeconds(60), stored.request().options().requestedTimeout());
        assertEquals(3, stored.request().options().maxAttempts());
        assertEquals(4096, stored.request().options().maxOutputBytes());
        var turn = fixture.conversations.turn(id, stored.conversation().turnId(), fixture.context("alice", "read-turn")).block();
        assertEquals(List.of(data.path("invocationId").asString()), turn.invocationIds());
        assertEquals(1, fixture.conversations.find(id, fixture.context("alice", "find")).block().version());
        assertEquals(1, count("arte_ai_invocation"));
        assertEquals(1, count("arte_ai_turn"));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_outbox WHERE kind = 'DISPATCH'", Long.class).longValue());
        assertEquals(2, count("arte_ai_outbox"));
        assertEquals(0, count("arte_ai_attempt"));
        assertEquals(0, fixture.executions.account(AdmissionFixture.owner("alice-id"), "alice-budget").block().held().amount().signum());
    }

    @Test
    public void replayReturnsOriginalReceiptAfterVersionAdvanceAndRejectsChangedSemantics() throws Exception {
        var request = request(create(), 0, "hello");
        var first = submit(request, "same", 202);
        var repeated = submit(request, "same", 202);
        assertEquals(first.path("data"), repeated.path("data"));
        for (String field : List.of("text", "timeoutSeconds", "maxInputTokens", "generationOptions")) {
            var changed = new LinkedHashMap<>(request);
            changed.put(field, switch (field) {
                case "text" -> "changed";
                case "timeoutSeconds" -> 61;
                case "maxInputTokens" -> 700;
                default -> Map.of("maxOutputTokens", 129, "stopSequences", List.of());
            });
            assertEquals(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT.getCode(), submit(changed, "same", 409).path("code").asString());
        }
        assertEquals(1, count("arte_ai_invocation"));
        assertEquals(1, count("arte_ai_context_snapshot"));
    }

    @Test
    public void concurrentDuplicateHttpSubmissionsCreateOnlyOneInvocation() throws Exception {
        var request = request(create(), 0, "once");
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var futures = java.util.stream.IntStream.range(0, 2).mapToObj(index -> executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return submit(request, "concurrent", 202).path("data");
            })).toList();
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(futures.get(0).get(10, TimeUnit.SECONDS), futures.get(1).get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, count("arte_ai_invocation"));
        assertEquals(1, count("arte_ai_turn"));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_outbox WHERE kind = 'DISPATCH'", Long.class).longValue());
        assertEquals(2, count("arte_ai_outbox"));
    }

    @Test
    public void newRequestsRejectStaleVersionsAndBusyConversations() throws Exception {
        var id = create();
        submit(request(id, 0, "first"), "first", 202);
        assertEquals(ResultCodeEnum.AI_VERSION_CONFLICT.getCode(), submit(request(id, 0, "second"), "stale", 409).path("code").asString());
        assertEquals(ResultCodeEnum.AI_CONVERSATION_BUSY.getCode(), submit(request(id, 1, "second"), "busy", 409).path("code").asString());
        assertEquals(1, count("arte_ai_invocation"));
    }

    @Test
    public void anonymousAndUnauthorizedSpaceAreRejectedWithoutAccepting() throws Exception {
        var request = request(create(), 0, "hello");
        authentication = null;
        submit(request, "anonymous", 401);
        login("alice");
        request.put("scope", Map.of("tenantId", "other", "workspaceId", "workspace"));
        submit(request, "other-space", 403);
        assertEquals(0, count("arte_ai_invocation"));
    }

    @Test
    public void missingInvokeOrConversationGrantIsForbidden() throws Exception {
        var request = request(create(), 0, "hello");
        var original = fixture.properties;
        for (var denied : List.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.CONVERSATION)) {
            var grants = original.grants().stream().map(grant -> {
                var scopes = new HashSet<>(grant.scopes());
                scopes.remove(denied);
                return new ControlConfiguration.Grant(grant.subjectName(), grant.subjectId(), grant.principalKind(), grant.tenantId(),
                        grant.workspaceId(), grant.grantRef(), grant.enabled(), scopes, grant.bindingIds(), grant.budgetRefs());
            }).toList();
            var restricted = new TestAiConfiguration(original.enabled(), original.dataSourceBean(), original.releaseRef(),
                    original.persistence(), original.limits(), grants, original.capabilities(), original.bindings(),
                    original.connections(), original.rates(), original.budgets());
            fixture = new AdmissionFixture(dataSource, scheduler, fixture.codec, restricted);
            configureHttp();
            submit(request, "missing-" + denied, 403);
        }
        assertEquals(0, count("arte_ai_invocation"));
    }

    @Test
    public void foreignConversationsAndBudgetsAreNotUsable() throws Exception {
        var id = create();
        login("bob");
        var foreign = request(id, 0, "hello");
        foreign.put("budgetRef", "bob-budget");
        var missing = request("missing", 0, "hello");
        missing.put("budgetRef", "bob-budget");
        assertEquals(submit(missing, "missing", 404), submit(foreign, "foreign", 404));
        var bobId = create();
        assertEquals(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE.getCode(), submit(request(bobId, 0, "hello"), "foreign-budget", 400).path("code").asString());
        var uninitialized = request(bobId, 0, "hello");
        uninitialized.put("budgetRef", "bob-budget");
        assertEquals(ResultCodeEnum.AI_BUDGET_NOT_INITIALIZED.getCode(), submit(uninitialized, "uninitialized", 400).path("code").asString());
        assertEquals(0, count("arte_ai_invocation"));
    }

    @Test
    public void discoveryIsNotAnAuthorizationSnapshotForLaterChatSubmission() throws Exception {
        var id = create();
        var discovered = body(send(post("/ai-new/configuration/discoverChatOptions")
                .bodyValue(json.writeValueAsString(Map.of("scope", SCOPE))), 200));
        var option = discovered.path("data").path("modelOptions").get(0);
        assertEquals(json.valueToTree(AdmissionFixture.BINDING), option.path("binding"));
        assertEquals(json.valueToTree(List.of("alice-budget")), option.path("budgetRefs"));
        var request = request(id, 0, "hello");
        request.put("binding", option.path("binding"));
        request.put("capability", option.path("capability"));
        var original = fixture.properties;
        var codec = fixture.codec;
        for (int change = 0; change < 4; change++) {
            final int scenario = change;
            var grants = original.grants().stream().map(grant -> {
                var scopes = new HashSet<>(grant.scopes());
                if (scenario == 0) scopes.remove(AdmissionAuthorization.INVOKE);
                return new ControlConfiguration.Grant(grant.subjectName(), grant.subjectId(), grant.principalKind(), grant.tenantId(),
                        grant.workspaceId(), grant.grantRef(), grant.enabled(), scopes, grant.bindingIds(),
                        scenario == 1 ? Set.of() : grant.budgetRefs());
            }).toList();
            var originalCapability = original.capabilities().getFirst();
            var capability = scenario == 2 ? new CapabilityDescriptor(originalCapability.definition(), originalCapability.kind(),
                    originalCapability.inputSchema(), originalCapability.outputSchema(), originalCapability.features(),
                    originalCapability.sideEffect(), CapabilityDescriptor.Availability.DISABLED) : originalCapability;
            var originalBinding = original.bindings().getFirst();
            var binding = new ResolvedBinding(originalBinding.definition(), capability, originalBinding.connection(),
                    originalBinding.remoteOperation(), originalBinding.contextWindowTokens(), originalBinding.rate());
            var rate = new com.arte.core.pojo.reference.DefinitionRef("rate", "changed", "v2");
            var rates = scenario == 3 ? List.of(original.rates().getFirst(),
                    new ControlConfiguration.Rate(rate, AdmissionFixture.money("1"), AdmissionFixture.money("2"))) : original.rates();
            var budgets = original.budgets().stream().map(budget -> scenario == 3
                    ? new ControlConfiguration.Budget(budget.budgetRef(), budget.owner(), budget.limit(), rate) : budget).toList();
            var changed = new TestAiConfiguration(original.enabled(), original.dataSourceBean(), original.releaseRef(), original.persistence(),
                    original.limits(), grants, List.of(capability), List.of(binding), original.connections(), rates, budgets);
            fixture = new AdmissionFixture(dataSource, scheduler, codec, changed);
            configureHttp();
            var failure = submit(request, "stale-discovery-" + scenario, scenario == 0 ? 403 : 400);
            if (scenario != 0) {
                var expected = switch (scenario) {
                    case 1 -> ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE;
                    case 2 -> ResultCodeEnum.AI_CAPABILITY_DISABLED;
                    default -> ResultCodeEnum.AI_RATE_MISMATCH;
                };
                assertEquals(expected.getCode(), failure.path("code").asString());
            }
            assertEquals(0, count("arte_ai_invocation"));
            assertEquals(0, count("arte_ai_turn"));
            assertEquals(0, count("arte_ai_context_snapshot"));
            assertEquals(0, count("arte_ai_outbox"));
            assertEquals(0, fixture.executions.account(AdmissionFixture.owner("alice-id"), "alice-budget").block().held().amount().signum());
        }
    }

    @Test
    public void missingHeadersNullFieldsAndInvalidValuesAreBadRequests() throws Exception {
        var request = request(create(), 0, "hello");
        send(post(SUBMIT).bodyValue(json.writeValueAsString(request)), 400);
        submit(request, " ", 400);
        submit(request, "k".repeat(257), 400);
        for (var field : request.keySet()) {
            var invalid = new LinkedHashMap<>(request);
            invalid.put(field, null);
            submit(invalid, "null-" + field, 400);
        }
        for (var field : List.of("text", "conversationId", "budgetRef")) {
            var invalid = new LinkedHashMap<>(request);
            invalid.put(field, " ");
            submit(invalid, "blank-" + field, 400);
        }
        for (var field : List.of("expectedVersion", "timeoutSeconds", "maxInputTokens")) {
            var invalid = new LinkedHashMap<>(request);
            invalid.put(field, -1);
            submit(invalid, "negative-" + field, 400);
        }
        request.put("expectedVersion", Long.MAX_VALUE);
        submit(request, "overflow-version", 400);
        assertEquals(0, count("arte_ai_invocation"));
    }

    @Test
    public void oversizedInputAndOutputReturnSpecificCodesWithoutAcceptance() throws Exception {
        var previous = fixture.properties;
        var binding = previous.bindings().getFirst();
        var properties = new TestAiConfiguration(previous.enabled(), previous.dataSourceBean(), previous.releaseRef(), previous.persistence(),
                new NewAiProperties.Limits(65536, 4096, previous.limits().maxOutputBytes(),
                        previous.limits().maximumTimeout(), previous.limits().snapshotRetention()),
                previous.grants(), previous.capabilities(), List.of(new com.arte.ainew.pojo.control.ResolvedBinding(binding.definition(),
                binding.capability(), binding.connection(), binding.remoteOperation(), 65536L, binding.rate())),
                previous.connections(), previous.rates(), previous.budgets());
        fixture = new AdmissionFixture(dataSource, scheduler, fixture.codec, properties);
        configureHttp();
        var id = create();
        var request = request(id, 0, "李白和哪些著名诗人有过交集");
        request.put("maxInputTokens", 65536);
        request.put("generationOptions", Map.of("maxOutputTokens", 65536, "stopSequences", List.of()));
        var capacity = submit(request, "oversized-context", 400);
        assertEquals(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED.getCode(), capacity.path("code").asString());
        assertEquals(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED.getDesc(Locale.ENGLISH), capacity.path("desc").asString());
        request.put("maxInputTokens", 32768);
        request.put("generationOptions", Map.of("maxOutputTokens", 4097, "stopSequences", List.of()));
        assertEquals(ResultCodeEnum.AI_EXECUTION_LIMIT_EXCEEDED.getCode(), submit(request, "oversized-output", 400).path("code").asString());
        assertEquals(0, count("arte_ai_invocation"));
        assertEquals(0, count("arte_ai_turn"));
        assertEquals(0, count("arte_ai_context_snapshot"));
        assertEquals(0, count("arte_ai_outbox"));
        // 推荐额度仍可正常受理；不运行 Worker，因此不会发起供应商请求或预算预留。
        request.put("generationOptions", Map.of("maxOutputTokens", 512, "stopSequences", List.of()));
        assertTrue(submit(request, "valid-limits", 202).path("success").asBoolean());
    }

    @Test
    public void serverCapacityTimeoutAndOutputLimitsAreEnforced() throws Exception {
        var request = request(create(), 0, "hello");
        var excessive = new LinkedHashMap<>(request);
        excessive.put("timeoutSeconds", 121);
        submit(excessive, "timeout", 400);
        excessive = new LinkedHashMap<>(request);
        excessive.put("maxInputTokens", 1024);
        assertEquals(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED.getCode(), submit(excessive, "capacity", 400).path("code").asString());
        excessive = new LinkedHashMap<>(request);
        excessive.put("maxInputTokens", 700);
        excessive.put("generationOptions", Map.of("maxOutputTokens", 257, "stopSequences", List.of()));
        assertEquals(ResultCodeEnum.AI_EXECUTION_LIMIT_EXCEEDED.getCode(), submit(excessive, "output", 400).path("code").asString());
        excessive = new LinkedHashMap<>(request);
        excessive.put("text", "a".repeat(705));
        assertEquals(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED.getCode(), submit(excessive, "input", 400).path("code").asString());
        excessive = new LinkedHashMap<>(request);
        excessive.put("text", "中".repeat(683));
        assertEquals(ResultCodeEnum.AI_INPUT_LIMIT_EXCEEDED.getCode(), submit(excessive, "bytes", 400).path("code").asString());
        excessive = new LinkedHashMap<>(request);
        excessive.put("generationOptions", Map.of("maxOutputTokens", 128, "temperature", 3, "stopSequences", List.of()));
        submit(excessive, "temperature", 400);
        excessive = new LinkedHashMap<>(request);
        excessive.put("binding", Map.of("type", "binding", "id", "text", "version", "latest"));
        submit(excessive, "latest", 400);
        excessive = new LinkedHashMap<>(request);
        excessive.put("binding", Map.of("type", "binding", "id", "missing", "version", "v1"));
        assertEquals(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE.getCode(), submit(excessive, "binding", 400).path("code").asString());
        assertEquals(0, count("arte_ai_invocation"));
        assertEquals(0, count("arte_ai_context_snapshot"));
    }

    @Test
    public void loginIsCapturedBeforeAsyncExecutionAndEndpointDeclaresSecurityAndFeatureFlag() throws Exception {
        var request = request(create(), 0, "captured");
        clearAfterRequestCapture = true;
        var id = submit(request, "capture", 202).path("data").path("invocationId").asString();
        assertNotNull(fixture.executions.find(new ExecutionOwner("tenant", "workspace", "alice-id"), id).block());
        var method = NewAiChatController.class.getMethod("turnsForChat", org.springframework.security.core.Authentication.class, com.arte.ainew.web.request.ChatRequests.Submit.class, String.class, Locale.class);
        var authorization = AnnotatedElementUtils.findMergedAnnotation(method, PreAuthorize.class);
        if (authorization == null) {
            authorization = AnnotatedElementUtils.findMergedAnnotation(NewAiChatController.class, PreAuthorize.class);
        }
        assertNotNull(authorization);
        assertEquals("isAuthenticated()", authorization.value());
        var conditional = NewAiChatController.class.getAnnotation(ConditionalOnProperty.class);
        assertEquals("arte.ai-new", conditional.prefix());
        assertEquals("true", conditional.havingValue());
    }
}
