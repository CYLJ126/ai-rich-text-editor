package com.arte.ai.tool.chat;

import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.context.ExecutionContextFactory;
import com.arte.ai.pojo.generation.ModelResult;
import com.arte.ai.pojo.tool.ToolChatRun;
import com.arte.ai.testing.TestAiConfiguration;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.ConversationExceptionHandler;
import com.arte.ai.web.controller.AiToolChatController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * WebFlux 白名单、当前认证／授权、归档及游标契约；不启动服务监听端口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 18:20 ✾
 */
public class ToolChatHttpTest {

    ToolChatHistoryStoreTest.Chat c;
    WebTestClient http;
    Authentication authentication;
    LocalValidatorFactoryBean validator;
    final AtomicBoolean denied = new AtomicBoolean();
    final JsonMapper json = JsonMapper.builder().build();
    static final String QUERY = "{\"scope\":{\"tenantId\":\"tenant\",\"workspaceId\":\"workspace\"},\"runId\":\"run\"}";

    @BeforeEach
    public void setup() {
        c = new ToolChatHistoryStoreTest.Chat();
        c.accept();
        var properties = new TestAiConfiguration(true, "release", null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        var factory = new ExecutionContextFactory((name, tenant, space, scopes) -> {
            if (denied.get() || !name.equals("user") || !tenant.equals("tenant") || !space.equals("workspace"))
                return Mono.error(new AccessDeniedException("Denied"));
            var original = c.context.authorization();
            return Mono.just(new ExecutionAuthorization(original.principal(), tenant, space, scopes, original.grantRef()));
        }, Clock.systemUTC());
        var controller = new AiToolChatController(c.queries, new AiHttpContext(factory, properties.deployment()), properties.deployment());
        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        authentication = UsernamePasswordAuthenticationToken.authenticated("user", "unused", List.of());
        http = WebTestClient.bindToController(controller).controllerAdvice(new ConversationExceptionHandler())
                .validator(validator)
                .webFilter((exchange, chain) -> chain.filter(exchange.mutate().principal(Mono.justOrEmpty(authentication)).build()))
                .build();
    }

    @AfterEach
    public void cleanup() {
        authentication = null;
        if (validator != null) validator.close();
        if (c != null) c.close();
    }

    String send(String endpoint, String body, int status) {
        var result = http.post().uri("/ai/tool-chat/" + endpoint).contentType(MediaType.APPLICATION_JSON)
                .header("Accept-Language", "en-US").bodyValue(body).exchange().expectBody(String.class).returnResult();
        assertEquals(status, result.getStatus().value(), result.getResponseBody());
        return result.getResponseBody();
    }

    @Test
    public void statusAndEventsExposeOnlySafeProjectionAndFinalAnswerUsesRealChildId() throws Exception {
        String status = send("getRunStatus", QUERY, 200);
        assertEquals("ACCEPTED", json.readTree(status).path("data").path("state").asString());
        for (String field : List.of("authorization", "owner", "binding", "inputSnapshot", "idempotencyKey", "budgetRef", "stateDigest"))
            assertFalse(status.contains("\"" + field + "\""));
        send("getRunResult", QUERY, 409);
        var events = QUERY.substring(0, QUERY.length() - 1) + ",\"afterSequence\":0,\"limit\":10}";
        assertEquals(1, json.readTree(send("replayRunEvents", events, 200)).path("data").size());
        var child = c.finalModel(ModelResult.FinishReason.STOP);
        assertTrue(c.r.advance(c.finish(ToolChatRun.State.SUCCEEDED, child.result())).successful());
        var answer = json.readTree(send("getRunResult", QUERY, 200)).path("data");
        assertEquals("run", answer.path("runId").asString());
        assertEquals(child.request().context().executionId(), answer.path("finalInvocationId").asString());
        assertEquals(child.result().resultId(), answer.path("storedResultId").asString());
    }

    @Test
    public void missingAuthenticationRevokedScopeAndArchivedConversationRejectReads() throws Exception {
        authentication = null;
        send("getRunStatus", QUERY, 401);
        authentication = UsernamePasswordAuthenticationToken.authenticated("user", "unused", List.of());
        denied.set(true);
        send("getRunStatus", QUERY, 403);
        denied.set(false);
        send("getRunStatus", QUERY.replace("workspace\"", "other\""), 403);
        send("getRunStatus", QUERY.replace("\"run\"", "\"missing\""), 404);
        c.archived.set(true);
        send("getRunStatus", QUERY, 404);
    }

    @Test
    public void budgetQueryKeepsLegacyUnknownDistinctFromZeroAndHonorsArchive() throws Exception {
        assertEquals(0, json.readTree(send("getRunBudget", QUERY, 200)).path("data").size());
        c.archived.set(true);
        send("getRunBudget", QUERY, 404);
    }

    @Test
    public void invalidCursorAndUnknownFieldsFailWithoutCreatingMoreExecutions() throws Exception {
        send("getRunStatus", QUERY.substring(0, QUERY.length() - 1) + ",\"owner\":\"client\"}", 400);
        for (String values : List.of("\"afterSequence\":-1,\"limit\":10", "\"afterSequence\":0,\"limit\":101", "\"afterSequence\":2,\"limit\":10"))
            send("replayRunEvents", QUERY.substring(0, QUERY.length() - 1) + "," + values + "}", 400);
        assertEquals(1, c.r.count("arte_ai_tool_chat_run"));
        assertEquals(0, c.r.count("arte_ai_invocation"));
    }
}
