package com.arte.app.platform.ai;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.tool.admission.ToolAdmissionService;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationResult;
import com.arte.ai.pojo.tool.ToolAdmissionInput;
import com.arte.ai.pojo.tool.ToolResult;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionResultStore;
import com.arte.app.platform.ai.tool.LocalTextTools;
import com.arte.app.platform.article.ArticleMcpGrants;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.value.StructuredValue;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.modelcontextprotocol.modern.McpException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.context.McpModernRequestContext;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static com.arte.app.platform.article.ArticleMcpOAuthTools.AUTHORITY_UNAVAILABLE;
import static com.arte.app.platform.article.ArticleMcpOAuthTools.GRANT_ATTRIBUTE;
import static com.arte.app.platform.article.ArticleMcpOAuthTools.GRANT_INVALID;
import static com.arte.app.platform.article.ArticleMcpOAuthTools.REQUEST_ID_ATTRIBUTE;

/**
 * 通过现有耐久执行链运行固定版本的免费文本统计工具，交付计数前复核同一笔授权。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
public final class TextMcpTool {
    public static final String NAME = "text.countCodePoints";
    private static final Logger LOG = LoggerFactory.getLogger(TextMcpTool.class);
    private static final Set<String> EXECUTION_SCOPES = Set.of(AdmissionAuthorization.READ, AdmissionAuthorization.INVOKE);
    private static final Duration EXECUTION_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration WAIT_FOR_RESULT = Duration.ofSeconds(8);
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(12);
    private final Semaphore listeners = new Semaphore(8);
    private final ToolAdmissionService admission;
    private final ExecutionLookupStore executions;
    private final ExecutionResultStore results;
    private final R2dbcToolUseAuthorization platform;
    private final McpToolAuthorization authority;
    private final Clock clock;

    public TextMcpTool(ToolAdmissionService admission, ExecutionLookupStore executions, ExecutionResultStore results,
            R2dbcToolUseAuthorization platform, McpToolAuthorization authority, Clock clock) {
        this.admission = admission;
        this.executions = executions;
        this.results = results;
        this.platform = platform;
        this.authority = authority;
        this.clock = clock;
    }

    @McpTool(name = NAME, description = "用固定 v1 工具统计文本的 Unicode 码点数。返回 pending 后沿用相同 operationId 和参数查询。",
            generateOutputSchema = true, annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true))
    public Mono<Count> count(McpModernRequestContext request, Scope scope, String bindingId, String operationId, String text) {
        return Mono.defer(() -> {
            if (!(request.transportContext().get(GRANT_ATTRIBUTE) instanceof ArticleMcpGrants.Grant grant)
                    || !grant.scope().equals(scope) || bindingId == null || !bindingId.matches("[A-Za-z0-9._:-]{1,256}")
                    || operationId == null || !operationId.matches("[A-Za-z0-9._:-]{1,128}") || text == null || text.length() > 65536) {
                return Mono.error(rejected());
            }
            if (!listeners.tryAcquire()) {
                return Mono.error(new ArticleMcpGrants.AuthorityUnavailable());
            }
            return Mono.defer(() -> invoke(grant, bindingId, operationId, text)).timeout(RESPONSE_TIMEOUT)
                    .doFinally(signal -> listeners.release()).doOnSuccess(count -> audit(request, grant, count.status()))
                    .doOnError(error -> audit(request, grant, "rejected"));
        }).onErrorMap(TextMcpTool::publicFailure);
    }

    private Mono<Count> invoke(ArticleMcpGrants.Grant grant, String bindingId, String operationId, String text) {
        String executionId = UUID.randomUUID().toString();
        String reference = McpToolAuthorization.reference(grant.facts().id());
        Instant deadline = clock.instant().plus(EXECUTION_TIMEOUT);
        if (grant.facts().expiresAt().isBefore(deadline)) {
            deadline = grant.facts().expiresAt();
        }
        ExecutionAuthorization authorization = new ExecutionAuthorization(ExecutionPrincipal.from(grant.actor().principal(), grant.accountName()),
                grant.scope().tenantId(), grant.scope().workspaceId(), EXECUTION_SCOPES, reference);
        ExecutionContext context = new ExecutionContext(executionId, executionId, authorization, deadline, null, null,
                null, CanonicalJson.key(reference, operationId));
        ToolAdmissionInput input = new ToolAdmissionInput(bindingId, new StructuredValue.ObjectValue(
                Map.of("text", new StructuredValue.StringValue(text))), EXECUTION_TIMEOUT, 1, 4096L);
        return authority.require(context).then(Mono.defer(() -> admission.submit(input, context)))
                .flatMap(receipt -> awaitResult(context, receipt.executionId()))
                .delayUntil(count -> platform.authorize(context, LocalTextTools.TOOL, Set.of(AdmissionAuthorization.INVOKE))
                        .switchIfEmpty(Mono.error(TextMcpTool::rejected)).then(Mono.defer(() -> authority.require(context))));
    }

    private Mono<Count> awaitResult(ExecutionContext context, String invocationId) {
        return Flux.interval(Duration.ZERO, Duration.ofMillis(250)).onBackpressureDrop()
                .concatMap(tick -> executions.find(ExecutionOwners.from(context), invocationId)
                        .switchIfEmpty(Mono.error(TextMcpTool::rejected)).filter(invocation -> {
                            if (!context.authorization().grantRef().equals(invocation.request().context().authorization().grantRef())) {
                                throw rejected();
                            }
                            return invocation.state().terminal();
                        }), 1).next().timeout(WAIT_FOR_RESULT, Mono.empty())
                .flatMap(invocation -> {
                    if (invocation.state() != Invocation.State.SUCCEEDED || invocation.result() == null || invocation.result().partial()) {
                        return authority.require(context).then(Mono.error(rejected()));
                    }
                    return results.find(ExecutionOwners.from(context), invocationId, invocation.result())
                            .switchIfEmpty(Mono.error(TextMcpTool::rejected)).map(TextMcpTool::countValue);
                }).defaultIfEmpty(new Count("pending", null));
    }

    private static Count countValue(InvocationResult result) {
        if (!(result instanceof InvocationResult.Tool tool) || tool.value().outcome() != ToolResult.Outcome.SUCCEEDED
                || !(tool.value().output() instanceof StructuredValue.ObjectValue object)
                || !(object.fields().get("codePoints") instanceof StructuredValue.NumberValue count)) {
            throw rejected();
        }
        int value = count.value().intValueExact();
        if (value < 0 || value > 65536 || object.fields().size() != 1) {
            throw rejected();
        }
        return new Count("succeeded", value);
    }

    private static RuntimeException publicFailure(Throwable failure) {
        if (failure instanceof ArticleMcpGrants.InvalidGrant) {
            return new McpException(GRANT_INVALID, "Text tool unavailable");
        }
        if (failure instanceof ArticleMcpGrants.AuthorityUnavailable || failure instanceof TimeoutException) {
            return new McpException(AUTHORITY_UNAVAILABLE, "Text tool unavailable");
        }
        return rejected();
    }

    private static IllegalArgumentException rejected() {
        return new IllegalArgumentException("Text tool unavailable");
    }

    private static void audit(McpModernRequestContext request, ArticleMcpGrants.Grant grant, String outcome) {
        LOG.info("OAuth MCP tool={} outcome={} request={} grant={} client={} subject={} tenant={} workspace={}", NAME, outcome,
                request.transportContext().get(REQUEST_ID_ATTRIBUTE), grant.facts().id(), grant.facts().client(),
                grant.facts().subject(), grant.scope().tenantId(), grant.scope().workspaceId());
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Count(String status, @JsonProperty(required = false) Integer codePoints) {}
}
