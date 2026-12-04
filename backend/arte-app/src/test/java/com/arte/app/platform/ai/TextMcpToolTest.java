package com.arte.app.platform.ai;

import com.arte.ai.application.tool.admission.ToolAdmissionService;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationRequest;
import com.arte.ai.pojo.execution.InvocationResult;
import com.arte.ai.pojo.execution.ResultRef;
import com.arte.ai.pojo.tool.ToolResult;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionResultStore;
import com.arte.app.platform.article.ArticleMcpGrants;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.value.StructuredValue;
import io.modelcontextprotocol.common.McpTransportContext;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.context.McpModernRequestContext;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import static com.arte.app.platform.article.ArticleMcpOAuthTools.GRANT_ATTRIBUTE;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证 MCP 只读工具在结果已经读取后仍遵守最终撤权决定。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
class TextMcpToolTest {
    private static final Instant NOW = Instant.parse("2026-12-04T08:00:00Z");
    private static final String GRANT_ID = "b3f7fedd-179f-46ed-96d9-06c77958c2c8";
    private final Scope scope = new Scope("tenant", "space");
    private final ToolAdmissionService admission = mock(ToolAdmissionService.class);
    private final ExecutionLookupStore executions = mock(ExecutionLookupStore.class);
    private final ExecutionResultStore results = mock(ExecutionResultStore.class);
    private final R2dbcToolUseAuthorization platform = mock(R2dbcToolUseAuthorization.class);
    private final McpToolAuthorization authority = mock(McpToolAuthorization.class);
    private final TextMcpTool tool = new TextMcpTool(admission, executions, results, platform, authority, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void rejectsAnotherWorkspaceBeforeAdmission() {
        StepVerifier.create(tool.count(request(), new Scope("tenant", "other"), "binding", "operation", "a"))
                .expectErrorMessage("Text tool unavailable").verify(Duration.ofSeconds(2));
        verifyNoInteractions(authority, admission, executions, results, platform);
    }

    @Test
    void discardsLoadedResultWhenFinalGrantCheckRejectsIt() throws InterruptedException {
        Sinks.One<Void> finalCheck = Sinks.one();
        CountDownLatch checking = new CountDownLatch(1);
        Invocation invocation = mock(Invocation.class);
        InvocationRequest<?> request = mock(InvocationRequest.class);
        ResultRef resultRef = new ResultRef("result", "tool-result", 1, "0".repeat(64), false);
        ToolResult value = new ToolResult("call", ToolResult.Outcome.SUCCEEDED, new StructuredValue.ObjectValue(
                Map.of("codePoints", new StructuredValue.NumberValue(BigDecimal.ONE))), List.of(), List.of(), ExecutionError.SideEffect.NONE, null);
        when(authority.require(any())).thenReturn(Mono.empty(), finalCheck.asMono().doOnSubscribe(ignored -> checking.countDown()));
        when(platform.authorize(any(), any(), any())).thenReturn(Mono.just(Set.of()));
        when(admission.submit(any(), any())).thenAnswer(call -> {
            ExecutionContext context = call.getArgument(1);
            when(request.context()).thenReturn(context);
            return Mono.just(new AcceptedExecution("invocation", AcceptedExecution.Kind.INVOCATION, NOW));
        });
        when(invocation.request()).thenAnswer(call -> request);
        when(invocation.state()).thenReturn(Invocation.State.SUCCEEDED);
        when(invocation.result()).thenReturn(resultRef);
        when(executions.find(any(), eq("invocation"))).thenReturn(Mono.just(invocation));
        when(results.find(any(), eq("invocation"), eq(resultRef))).thenReturn(Mono.just(new InvocationResult.Tool(value)));
        StepVerifier subscribed = StepVerifier.create(tool.count(request(), scope, "binding", "operation", "a"))
                .expectErrorMessage("Text tool unavailable").verifyLater();
        assertTrue(checking.await(2, TimeUnit.SECONDS));
        verify(results).find(any(), eq("invocation"), eq(resultRef));
        finalCheck.emitError(new ArticleMcpGrants.InvalidGrant(), Sinks.EmitFailureHandler.FAIL_FAST);
        subscribed.verify(Duration.ofSeconds(3));
    }

    private McpModernRequestContext request() {
        ArticleMcpGrants.TokenFacts facts = new ArticleMcpGrants.TokenFacts(GRANT_ID, "subject", "arte-inspector-tools",
                "https://issuer.invalid/arte/mcp/tools", "mcp:tools:invoke", NOW.plusSeconds(120));
        Principal principal = new Principal("subject", PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE);
        ArticleMcpGrants.Grant grant = new ArticleMcpGrants.Grant(facts, scope, new TrustedActor(principal, NOW), "account");
        McpModernRequestContext request = mock(McpModernRequestContext.class);
        when(request.transportContext()).thenReturn(McpTransportContext.create(Map.of(GRANT_ATTRIBUTE, grant)));
        return request;
    }
}
