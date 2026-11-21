package com.arte.app.platform.ai.tool;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.tool.discovery.StaticToolRegistry;
import com.arte.ainew.application.tool.schema.ToolSchemaValidator;
import com.arte.ainew.common.execution.ExecutionError;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ExecutionTarget;
import com.arte.ainew.pojo.execution.GatewayCall;
import com.arte.ainew.pojo.tool.*;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolCatalogDigests;
import com.arte.ainew.spi.adapter.BusinessToolAdapter;
import com.arte.ainew.spi.adapter.StaticToolDefinitionSource;
import com.arte.app.platform.article.R2dbcArticleRevisionCommands;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.value.StructuredValue;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 使用受权文章服务准备编辑，只回传确认摘要和影响节点。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:59 ✾
 */
public final class LocalArticleEditTool {

    public static final DefinitionRef TOOL = ref("tool", "article.v1.prepare_edit");
    private static final DefinitionRef ADAPTER = ref("tool-adapter", "arte-article-prepare-edit");
    private static final StructuredValue.ObjectValue EMPTY = new StructuredValue.ObjectValue(Map.of());
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32).maxStringLength(32_000).build()).build())
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    private final R2dbcArticleRevisionCommands revisions;
    private final Clock clock;
    private final ToolProviderDefinition provider = new ToolProviderDefinition(ref("tool-provider", "arte.article"),
            ToolProviderDefinition.Kind.LOCAL, ref("tool-provider-adapter", "arte-article-local-source"), null);
    private final ToolSchemaDefinition input = schema("article-edit-input", """
            {"type":"object","properties":{"planJson":{"type":"string","maxLength":32000}},"required":["planJson"],"additionalProperties":false}
            """);
    private final ToolSchemaDefinition output = schema("article-edit-preview", """
            {"type":"object","properties":{"confirmationDigest":{"type":"string","maxLength":64},"candidateDigest":{"type":"string","maxLength":64},
            "affectedNodes":{"type":"array","items":{"type":"string","maxLength":64},"maxItems":16}},
            "required":["confirmationDigest","candidateDigest","affectedNodes"],"additionalProperties":false}
            """);
    private final ToolSchemaDefinition configuration = schema("article-edit-config", """
            {"type":"object","properties":{},"additionalProperties":false}
            """);
    private final ToolDefinitionRevision revision;

    public LocalArticleEditTool(R2dbcArticleRevisionCommands revisions, Clock clock) {
        this.revisions = revisions;
        this.clock = clock;
        ToolDefinition unsigned = new ToolDefinition(TOOL, provider.definition().id(), "准备文章编辑",
                "按固定版本和节点检查文章树修改。planJson 为文章编辑计划。只返回预览摘要，无写入、模型调用或网络访问。",
                Set.of("文章"), ref("capability", "arte-article-prepare-edit"), input.definition(), output.definition(), configuration.definition(), EMPTY,
                new ToolCapabilities(Set.of(), false), new ToolRiskProfile(CapabilityDescriptor.SideEffect.READ_ONLY, false,
                ToolRiskProfile.Idempotency.NONE, Set.of(AdmissionAuthorization.INVOKE), Set.of()),
                new ToolExecutionPolicy(Duration.ofSeconds(30), 1, Duration.ZERO, 131072, 4096, ToolExecutionPolicy.ApprovalMode.NONE), "0".repeat(64));
        ToolDefinition signed = new ToolDefinition(unsigned.definition(), unsigned.providerId(), unsigned.title(), unsigned.description(), unsigned.tags(),
                unsigned.capability(), unsigned.inputSchema(), unsigned.outputSchema(), unsigned.configurationSchema(), EMPTY,
                unsigned.capabilities(), unsigned.risk(), unsigned.defaultPolicy(), ToolCatalogDigests.tool(unsigned));
        revision = new ToolDefinitionRevision(signed, provider.definition(), new ExecutionTarget.Local(ADAPTER));
    }

    public StaticToolRegistry.Registration registration() {
        var definitions = new StaticToolDefinitionSource.Definitions(List.of(input, output, configuration), List.of(revision));
        BusinessToolAdapter adapter = new BusinessToolAdapter() {
            public CapabilityDescriptor capability() {
                return revision.tool().discoveredCapability();
            }

            public Mono<ToolResult> invoke(GatewayCall<ToolInvocation> call) {
                return Mono.fromCallable(() -> {
                    call.runtime().checkActive(clock);
                    ToolInvocation invocation = call.request().input();
                    if (!TOOL.equals(invocation.tool()) || !revision.target().equals(call.binding().target())) {
                        throw new AccessDeniedException("Invalid article tool binding");
                    }
                    if (!(invocation.arguments().fields().get("planJson") instanceof StructuredValue.StringValue plan)
                            || invocation.arguments().fields().size() != 1 || plan.value().length() > 32_000) {
                        throw new IllegalArgumentException("Invalid article plan");
                    }
                    return JSON.readValue(plan.value(), ArticleEditPlan.class);
                }).subscribeOn(Schedulers.boundedElastic())
                        .flatMap(plan -> revisions.previewToolEditPlan(call.request().context(), plan))
                        .flatMap(preview -> Mono.fromCallable(() -> {
                            StructuredValue.ObjectValue result = new StructuredValue.ObjectValue(Map.of(
                                    "confirmationDigest", new StructuredValue.StringValue(preview.confirmationDigest()),
                                    "candidateDigest", new StructuredValue.StringValue(preview.candidateDigest()),
                                    "affectedNodes", new StructuredValue.ArrayValue(preview.affectedNodes().stream()
                                            .<StructuredValue>map(StructuredValue.StringValue::new).toList())));
                            call.runtime().checkActive(clock);
                            return new ToolResult(call.request().input().callId(), ToolResult.Outcome.SUCCEEDED, result, List.of(), List.of(),
                                    ExecutionError.SideEffect.NONE, null);
                        }));
            }
        };
        return new StaticToolRegistry.Registration(provider, () -> Mono.just(definitions), Map.of(ADAPTER, adapter));
    }

    public void requireFree(ToolAdmissionInput input, ToolBindingResolution binding) {
        if (!input.bindingId().equals(binding.definition().id()) || !revision.equals(binding.tool())
                || !EMPTY.equals(binding.effectiveConfiguration()) || !binding.secrets().isEmpty() || !binding.networkOrigins().isEmpty()) {
            throw new AccessDeniedException("Invalid article free tool binding");
        }
    }

    private static DefinitionRef ref(String type, String id) {
        return new DefinitionRef(type, id, "v1");
    }

    private static ToolSchemaDefinition schema(String id, String value) {
        String json = "{\"$schema\":\"" + ToolSchemaValidator.DIALECT + "\"," + value.strip().substring(1);
        var document = (StructuredValue.ObjectValue) CanonicalJson.structured(json);
        return new ToolSchemaDefinition(ref("schema", id), document, ToolCatalogDigests.schema(document));
    }
}
