package com.arte.ai.tool.execution;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.execution.*;
import com.arte.ai.application.tool.admission.ToolAdmissionService;
import com.arte.ai.application.tool.management.ToolManagementService;
import com.arte.ai.application.tool.release.StaticToolPublicationValidator;
import com.arte.ai.application.tool.schema.ToolSchemaValidator;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.context.ExecutionContextFactory;
import com.arte.app.platform.ai.R2dbcToolCatalogStore;
import com.arte.app.platform.ai.R2dbcToolDiscoveryManagementStore;
import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.execution.ControlReceipt;
import com.arte.ai.pojo.execution.ExecutionControlRequest;
import com.arte.ai.pojo.tool.ToolExecutionPolicy;
import com.arte.ai.pojo.tool.ToolRiskProfile;
import com.arte.ai.spi.auth.ExecutionAuthorizationResolver;
import com.arte.ai.spi.auth.ToolInvocationAccess;
import com.arte.ai.spi.auth.ToolManagementAccess;
import com.arte.ai.testing.TestAiConfiguration;
import com.arte.ai.testing.TestControlCatalog;
import com.arte.ai.web.ConversationExceptionHandler;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.ToolManagementExceptionHandler;
import com.arte.ai.web.controller.AiInvocationController;
import com.arte.ai.web.controller.AiToolController;
import com.arte.ai.web.controller.AiToolInvocationController;
import com.arte.ai.web.controller.AiToolSubmissionController;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.TrustedActor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/**
 * 真实公开预览／受理至 Worker／结果的隔离闭环，不加载生产业务授权或模型。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/19 09:47 ✾
 */
public class ToolSubmissionExecutionTest {
    private static final Duration WAIT = Duration.ofSeconds(15);

    static final class Rig implements AutoCloseable {
        final ToolExecutionFixture f = new ToolExecutionFixture(
                new ToolExecutionPolicy(Duration.ofSeconds(30), 1, Duration.ZERO, 1024, 4096,
                        ToolExecutionPolicy.ApprovalMode.NONE),
                new ToolRiskProfile(CapabilityDescriptor.SideEffect.READ_ONLY,
                        false, ToolRiskProfile.Idempotency.NONE, Set.of("ai:invoke"), Set.of()));
        final AtomicBoolean read = new AtomicBoolean(true), cancel = new AtomicBoolean(true), commit = new AtomicBoolean(true);
        final TestAiConfiguration properties = new TestAiConfiguration(false, "appDataSource", "release", null, null,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        final ExecutionAuthorizationResolver resolver = (name, tenant, workspace, scopes) -> Mono.just(new ExecutionAuthorization(
                new ExecutionPrincipal("subject", name, ExecutionPrincipal.Kind.USER), tenant, workspace, scopes, "grant"));
        final ToolInvocationAccess access = (invocation, context, operation) -> Mono.defer(() -> {
            if (!(operation == ToolInvocationAccess.Operation.READ ? read : cancel).get())
                return Mono.error(new AccessDeniedException("Revoked"));
            return Mono.just(new ToolInvocationAccess.Permit() {
                public ExecutionAuthorization authorization() {
                    return context.authorization();
                }

                public void requireInCurrentTransaction() {
                    assertTrue(TransactionSynchronizationManager.hasResource(f.source));
                    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                    if (!commit.get() || !cancel.get()) throw new AccessDeniedException("Revoked before commit");
                }
            });
        });
        final AdmissionAuthorization auth = com.arte.ai.testing.TestAuthorizations.create(resolver, properties, f.clock, null, f.io, access);
        final TestControlCatalog catalog = new TestControlCatalog(properties, auth, f.clock);
        final AdmissionInvocationCoordinator admission = new AdmissionInvocationCoordinator(auth, catalog, catalog, f.executions, f.payloads, f.executions, properties.deployment(), f.clock, catalog.policyProvider(), catalog.admissionGuard(), catalog.readAdapter(), catalog.readAdapter());
        final DefaultInvocationCoordinator coordinator = new DefaultInvocationCoordinator(admission, null, f.executions, f.dispatcher);
        final DefaultExecutionControl control = new DefaultExecutionControl(auth, f.executions, coordinator);
        final InvocationBudgetStatusResolver budget = new InvocationBudgetStatusResolver(f.executions, f.executions);
        final LocalExecutionEventNotifier notifier = new LocalExecutionEventNotifier();
        final DefaultExecutionEventService events = new DefaultExecutionEventService(auth, f.executions, f.executions, f.payloads,
                notifier, f.clock, budget);

        Rig() throws Exception {
        }

        ExecutionContext context() {
            return new ExecutionContext("query", "trace-query", new ExecutionAuthorization(
                    new ExecutionPrincipal("subject", "alice", ExecutionPrincipal.Kind.USER), "tenant", "workspace", Set.of("ai:read"), "grant"),
                    f.clock.instant().plusSeconds(30), null, null, "release", "cancel-key");
        }

        ControlReceipt cancel(String key) {
            return control.request(new ExecutionControlRequest("command-" + key, "one", key,
                    ControlReceipt.Command.CANCEL), context()).block(WAIT);
        }

        MockMvc mvc() {
            var http = new AiHttpContext(new ExecutionContextFactory(resolver, f.clock), properties.deployment());
            return standaloneSetup(new AiInvocationController(control, events, http, properties.deployment(), budget, new com.arte.ai.application.conversation.ConversationExecutionPolicy(f.executions)),
                    new AiToolInvocationController(control, http, properties.deployment()), submission(http), management())
                    .setControllerAdvice(new ConversationExceptionHandler(), new ToolManagementExceptionHandler())
                    .setAsyncRequestTimeout(15000)
                .defaultRequest(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/")
                        .with(request -> {
                            if (request.getUserPrincipal() == null)
                                request.setUserPrincipal(SecurityContextHolder.getContext().getAuthentication());
                            return request;
                        })).build();
        }


        private AiToolSubmissionController submission(AiHttpContext http) {
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("service", f.service);
            return new AiToolSubmissionController(beans.getBeanProvider(ToolAdmissionService.class), http, properties.deployment());
        }

        private AiToolController management() {
            var validator = new StaticToolPublicationValidator(f.discovery, f.registry,
                    new ToolSchemaValidator(), f.metadata, f.clock, Duration.ofSeconds(2));
            var database = AiR2dbcTestDatabase.connect(f.source);
            var catalog = new R2dbcToolCatalogStore(database.client(), database.transactions(), f.codec, f.clock);
            var discovery = new R2dbcToolDiscoveryManagementStore(database.client(), database.transactions(), catalog, f.codec, f.clock);
            var service = new ToolManagementService(catalog, f.releases, f.bindings,
                    f.releaseService, f.bindingService, validator, f.discovery, discovery);
            ToolManagementAccess access = authentication -> (scope, operation) -> Mono.just(
                    new ToolManagementAccess.Permit() {
                        public TrustedActor actor() {
                            return f.actor;
                        }

                        public ExecutionOwner owner() {
                            return f.owner;
                        }

                        public ToolManagementAccess.Operation operation() {
                            return operation;
                        }

                        public Set<String> executionScopes() {
                            return Set.of("ai:invoke", "ai:read");
                        }

                        public void requireInCurrentTransaction(Set<String> scopes) {
                            throw new AssertionError("Read-only fixture management");
                        }
                    });
            return new AiToolController(service, access);
        }

        public void close() throws Exception {
            SecurityContextHolder.clearContext();
            f.close();
        }
    }

    @Test
    public void publicPreviewSubmitWorkerResultAndReplayStayOnOneInvocation() throws Exception {
        try (var r = new Rig()) {
            SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated("alice", null, List.of()));
            var mvc = r.mvc();
            var json = JsonMapper.builder().build();
            var input = Map.of("scope", Map.of("tenantId", "tenant", "workspaceId", "workspace"),
                    "input", Map.of("bindingId", r.f.binding.bindingId(), "arguments", Map.of(), "timeoutSeconds", 30));
            var preview = request(mvc, "/ai/tool/previewInvocation", json.writeValueAsString(input), null);
            assertEquals(200, preview.getResponse().getStatus(), preview.getResponse().getContentAsString());
            assertEquals(0, r.f.invocations.get());
            var digest = json.readTree(preview.getResponse().getContentAsString()).get("data").get("planDigest").asString();
            var command = new java.util.HashMap<String, Object>(input);
            command.put("expectedPlanDigest", digest);
            var body = json.writeValueAsString(command);
            var first = request(mvc, "/ai/tool/invokeTool", body, "original-key");
            assertEquals(202, first.getResponse().getStatus(), first.getResponse().getContentAsString());
            var id = json.readTree(first.getResponse().getContentAsString()).get("data").get("executionId").asString();
            r.f.worker(r.f.dispatcher).pollOnce().block(WAIT);
            var query = json.writeValueAsString(Map.of("scope", input.get("scope"), "invocationId", id));
            var status = request(mvc, "/ai/invocation/getInvocationStatus", query, null);
            assertEquals("SUCCEEDED", json.readTree(status.getResponse().getContentAsString()).get("data").get("state").asString());
            var result = request(mvc, "/ai/invocation/getInvocationResult", query, null);
            assertEquals("{\"text\":\"result\"}", json.readTree(result.getResponse().getContentAsString()).get("data").get("outputJson").asString());
            var replay = request(mvc, "/ai/tool/invokeTool", body, "original-key");
            assertEquals(id, json.readTree(replay.getResponse().getContentAsString()).get("data").get("executionId").asString());
            assertEquals(1, r.f.invocations.get());
            assertEquals(1, r.f.count("arte_ai_invocation"));
            assertEquals(0, r.f.count("arte_ai_reservation"));
        }
    }

    static MvcResult request(MockMvc mvc, String path, String body, String key) throws Exception {
        var builder = post(path).contentType(MediaType.APPLICATION_JSON).content(body);
        if (key != null) builder.header("Idempotency-Key", key);
        var result = mvc.perform(builder).andReturn();
        if (result.getRequest().isAsyncStarted()) {
            result.getAsyncResult(15000);
            return mvc.perform(asyncDispatch(result)).andReturn();
        }
        return result;
    }
}
