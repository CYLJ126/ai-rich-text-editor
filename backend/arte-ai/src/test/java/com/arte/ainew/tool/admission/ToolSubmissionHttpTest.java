package com.arte.ainew.tool.admission;

import com.arte.ainew.common.execution.ExecutionAuthorization;
import com.arte.ainew.common.execution.ExecutionPrincipal;
import com.arte.ainew.context.ExecutionContextFactory;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.tool.ToolExecutionPolicy;
import com.arte.ainew.pojo.tool.ToolRiskProfile;
import com.arte.ainew.testing.TestAiConfiguration;
import com.arte.ainew.web.NewAiHttpContext;
import com.arte.ainew.web.ToolManagementExceptionHandler;
import com.arte.ainew.web.controller.NewAiToolSubmissionController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 公开请求白名单及实际受理，不依赖聊天配置或预算；固定测试身份不代表生产 RBAC 验收。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/19 09:47 ✾
 */
public class ToolSubmissionHttpTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SCOPE = "\"scope\":{\"tenantId\":\"tenant\",\"workspaceId\":\"workspace\"}";

    private static final class Rig implements AutoCloseable {
        final ToolAdmissionFixture f = new ToolAdmissionFixture(
                new ToolExecutionPolicy(Duration.ofSeconds(5), 1, Duration.ZERO, 1024, 4096, ToolExecutionPolicy.ApprovalMode.NONE),
                new ToolRiskProfile(CapabilityDescriptor.SideEffect.READ_ONLY, false, ToolRiskProfile.Idempotency.NONE, Set.of("ai:invoke"), Set.of()));
        final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        final LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        final WebTestClient http;
        Duration authorizationDelay = Duration.ZERO;

        Rig() throws Exception {
            beans.registerSingleton("service", f.service);
            var properties = new TestAiConfiguration(false, "appDataSource", "release", null, null,
                    List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
            var factory = new ExecutionContextFactory((name, tenant, workspace, scopes) -> Mono.just(new ExecutionAuthorization(
                    new ExecutionPrincipal("subject", name, ExecutionPrincipal.Kind.USER), tenant, workspace, scopes, "test-grant")).delayElement(authorizationDelay), f.clock);
            validator.afterPropertiesSet();
            var controller = new NewAiToolSubmissionController(
                    beans.getBeanProvider(com.arte.ainew.application.tool.admission.ToolAdmissionService.class),
                    new NewAiHttpContext(factory, properties.deployment()), properties.deployment());
            var auth = UsernamePasswordAuthenticationToken.authenticated("alice", null, List.of());
            http = WebTestClient.bindToController(controller).controllerAdvice(new ToolManagementExceptionHandler()).validator(validator)
                    .webFilter((exchange, chain) -> chain.filter(exchange.mutate().principal(Mono.just(auth)).build()))
                    .configureClient().responseTimeout(Duration.ofSeconds(15)).build();
        }

        String body() {
            return "{" + SCOPE + ",\"input\":{\"bindingId\":\"" + f.binding.bindingId() + "\",\"arguments\":{},\"timeoutSeconds\":5}}";
        }

        EntityExchangeResult<String> postTo(String path, String body, String key) {
            var request = http.post().uri("/ai-new/tool/" + path).contentType(MediaType.APPLICATION_JSON);
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            return request.bodyValue(body).exchange().expectBody(String.class).returnResult();
        }

        public void close() throws Exception {
            validator.close();
            f.close();
        }
    }

    @Test
    public void previewThenSubmitAndReplayShareOneDurableInvocation() throws Exception {
        try (var r = new Rig()) {
            var preview = r.postTo("previewInvocation", r.body(), null);
            assertEquals(200, preview.getStatus().value(), preview.getResponseBody());
            var data = JSON.readTree(preview.getResponseBody()).get("data");
            assertEquals("FREE", data.get("billingMode").asString());
            assertFalse(data.has("target"));
            assertFalse(data.has("authorization"));
            assertEquals(0, r.f.count("arte_ai_tool_binding_resolution"));
            var body = r.body().substring(0, r.body().length() - 1) + ",\"expectedPlanDigest\":\"" + data.get("planDigest").asString() + "\"}";
            var first = r.postTo("invokeTool", body, "same");
            var replay = r.postTo("invokeTool", body, "same");
            assertEquals(202, first.getStatus().value(), first.getResponseBody());
            assertEquals(202, replay.getStatus().value());
            assertEquals(JSON.readTree(first.getResponseBody()).get("data"), JSON.readTree(replay.getResponseBody()).get("data"));
            assertEquals(1, r.f.count("arte_ai_invocation"));
            assertEquals(0, r.f.count("arte_ai_reservation"));
        }
    }

    @Test
    public void rejectsUnknownFieldsDuplicateArgumentsAndMissingConfirmationOrKey() throws Exception {
        try (var r = new Rig()) {
            for (var body : List.of(r.body().replace("\"input\":", "\"owner\":\"other\",\"input\":"),
                    r.body().replace("\"arguments\":{}", "\"arguments\":{\"text\":\"a\",\"text\":\"b\"}"),
                    r.body().replace("\"arguments\":{}", "\"arguments\":null"),
                    r.body().replace("\"timeoutSeconds\":5", "\"timeoutSeconds\":0")))
                assertEquals(400, r.postTo("previewInvocation", body, null).getStatus().value());
            assertEquals(400, r.postTo("invokeTool", r.body(), "key").getStatus().value());
            assertEquals(400, r.postTo("invokeTool", r.body(), null).getStatus().value());
            assertEquals(0, r.f.count("arte_ai_invocation"));
        }
    }

    @Test
    public void requestedDeadlineIncludesCurrentIdentityResolution() throws Exception {
        try (var r = new Rig()) {
            var previewBody = r.body().replace("\"timeoutSeconds\":5", "\"timeoutSeconds\":1");
            var preview = r.postTo("previewInvocation", previewBody, null);
            assertEquals(200, preview.getStatus().value());
            var digest = JSON.readTree(preview.getResponseBody()).get("data").get("planDigest").asString();
            var submit = previewBody.substring(0, previewBody.length() - 1) + ",\"expectedPlanDigest\":\"" + digest + "\"}";
            r.authorizationDelay = Duration.ofMillis(1200);
            var result = r.postTo("invokeTool", submit, "deadline");
            assertEquals(504, result.getStatus().value(), result.getResponseBody());
            assertEquals(0, r.f.count("arte_ai_invocation"));
        }
    }

    @Test
    public void missingTrustedHostServiceFailsClosed() throws Exception {
        try (var r = new Rig()) {
            r.beans.destroySingleton("service");
            assertEquals(503, r.postTo("previewInvocation", r.body(), null).getStatus().value());
            assertEquals(0, r.f.count("arte_ai_invocation"));
        }
    }
}
