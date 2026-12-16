package com.arte.ai.application.entry;

import com.arte.ai.api.context.ContextService;
import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.entry.AiActionDefinition;
import com.arte.ai.api.entry.AiActionDefinition.InputField;
import com.arte.ai.api.entry.AiActionDefinition.Target;
import com.arte.ai.api.entry.AiActionService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.support.AdmissionDigests;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.entry.EntryRequests;
import com.arte.ai.pojo.execution.InvocationRequest;
import com.arte.ai.pojo.execution.InvocationSubmission;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.value.StructuredValue;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

import static com.arte.ai.pojo.automation.Automation.WRITING_INSTRUCTION_CHARS;
import static com.arte.ai.pojo.automation.Automation.WRITING_OUTPUT_TOKENS;

/**
 * 第一批不可变文本动作发布与可靠受理。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public final class DefaultAiActionService implements AiActionService {

    private static final List<AiActionDefinition> STANDARD_DEFINITIONS = List.of(
            definition("polish", "润色 TARGET，保留事实与原意，返回可用于替换目标的文本。", Target.RANGE_REQUIRED, false),
            definition("rewrite", "按用户要求改写 TARGET，返回可用于替换目标的文本。", Target.RANGE_REQUIRED, true),
            definition("proofread", "纠正 TARGET 的错字、语法和标点，仅返回校对后的目标文本。", Target.RANGE_REQUIRED, false),
            definition("translate", "根据用户指定语言翻译 TARGET，仅返回译文。", Target.RANGE_REQUIRED, true),
            definition("continue", "从 TARGET 末尾接续，返回新增内容。", Target.RANGE_REQUIRED, false),
            definition("expand", "扩写 TARGET，保留事实并仅返回替换文本。", Target.RANGE_REQUIRED, false),
            definition("condense", "缩写 TARGET，保留要点并仅返回替换文本。", Target.RANGE_REQUIRED, false),
            definition("title", "为 TARGET 提议一个标题，只返回标题文字。", Target.DOCUMENT_OR_RANGE, false),
            definition("outline", "根据 TARGET 生成层次清晰的提纲。", Target.DOCUMENT_OR_RANGE, false),
            definition("draft-article", "根据 TARGET、固定参考资料及用户已确认的提纲准备待审正文。", Target.DOCUMENT_OR_RANGE, true),
            definition("explain", "解释 TARGET 的主要内容和关键术语，标明不确定之处。", Target.DOCUMENT_OR_RANGE, false),
            definition("explain", "2", """
                    找到 role 为 TARGET 的资料，以该条目的 text 文字为解读对象。role 和 citationId 是资料标记。
                    直接说明正文内容，选中人名或术语时介绍该人物或解释该术语。补充必要背景，标明不确定之处。
                    """, Target.DOCUMENT_OR_RANGE, false),
            definition("compare", "比较 TARGET 与选入参考资料，区分共同点、差异和无法确认之处。", Target.DOCUMENT_OR_RANGE, false),
            definition("review", "审阅 TARGET，区分原文事实、推断、风险和待核实事项。", Target.DOCUMENT_OR_RANGE, false),
            definition("formula-suggestion", "解释或整理 TARGET 中的公式，列明变量和适用条件。以可读文本给出 LaTeX 建议。", Target.DOCUMENT_OR_RANGE, false),
            definition("diagram-suggestion", "根据 TARGET 建议图表的标题、数据、节点或关系。以文本说明结构和缺失数据。", Target.DOCUMENT_OR_RANGE, false),
            definition("section-summary", "概括 TARGET 章节的要点，只返回该章节的摘要。", Target.RANGE_REQUIRED, false),
            definition("summarize", "概括 TARGET 中的主要事实与结论，返回摘要文本。", Target.DOCUMENT_OR_RANGE, false));
    private static final Set<String> EXTENDED_WRITING_ACTIONS = Set.of("outline", "draft-article", "review");
    private static final List<AiActionDefinition> DEFINITIONS = Stream.concat(STANDARD_DEFINITIONS.stream(),
            STANDARD_DEFINITIONS.stream().filter(action -> EXTENDED_WRITING_ACTIONS.contains(action.reference().id()))
                    .map(action -> {
                        var instruction = new InputField(action.input().get("instruction").required(), WRITING_INSTRUCTION_CHARS);
                        return new AiActionDefinition(new DefinitionRef("action", action.reference().id(), "2"),
                                action.purpose(), Map.of("instruction", instruction), action.target(), action.output(),
                                action.maxReferences(), WRITING_OUTPUT_TOKENS);
                    })).toList();

    private final AdmissionAuthorization authorization;
    private final BindingManager bindings;
    private final ContextService contexts;
    private final InvocationCoordinator coordinator;

    public DefaultAiActionService(AdmissionAuthorization authorization, BindingManager bindings,
                                  ContextService contexts, InvocationCoordinator coordinator) {
        this.authorization = authorization;
        this.bindings = bindings;
        this.contexts = contexts;
        this.coordinator = coordinator;
    }

    private static AiActionDefinition definition(String id, String purpose, Target target, boolean instructionRequired) {
        return definition(id, "1", purpose, target, instructionRequired);
    }

    private static AiActionDefinition definition(String id, String version, String purpose, Target target, boolean instructionRequired) {
        return new AiActionDefinition(new DefinitionRef("action", id, version), purpose,
                Map.of("instruction", new InputField(instructionRequired, 4096)), target, AiActionDefinition.Output.TEXT, 8, 2048);
    }

    @Override
    public List<AiActionDefinition> published() {
        return DEFINITIONS;
    }

    @Override
    public Mono<AcceptedExecution> execute(EntryRequests.Action request, ExecutionContext context) {
        return prepare(request, context, coordinator::submit);
    }

    @Override
    public Mono<String> requestDigest(EntryRequests.Action request, ExecutionContext context) {
        return prepare(request, context, submission -> Mono.just(AdmissionDigests.submission(submission)));
    }

    private <T> Mono<T> prepare(EntryRequests.Action request, ExecutionContext context,
                                Function<InvocationSubmission<GenerationRequest>, Mono<T>> use) {
        return authorization.prepare(context, Set.of(AdmissionAuthorization.INVOKE), false, current -> {
            AiActionDefinition definition = DEFINITIONS.stream().filter(action -> action.reference().equals(request.action()))
                    .findFirst().orElseThrow(() -> new AdmissionException(ResultCodeEnum.AI_ACTION_NOT_FOUND));
            String instruction = instruction(request, definition);
            return bindings.resolve(request.binding(), request.capability(), current).flatMap(binding -> {
                int outputTokens = request.maxOutputTokens();
                long inputTokens = request.maxInputTokens();
                if (inputTokens > binding.contextWindowTokens() - outputTokens) {
                    return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED));
                }
                ContextBudget budget = new ContextBudget(binding.contextWindowTokens(), inputTokens, outputTokens, 0);
                ChatMessage user = new ChatMessage(UUID.randomUUID().toString(), ChatMessage.Role.USER,
                        List.of(new ChatMessage.Text(definition.purpose() + instruction)), List.of(), null);
                ContextRequest input = new ContextRequest(List.of(user), null, List.of(), request.references(), request.target(), budget);
                return contexts.assemble(input, binding, current).flatMap(snapshot -> {
                    if (request.requireCompleteSources() && !snapshot.truncations().isEmpty()) {
                        return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED));
                    }
                    GenerationRequest generation = new GenerationRequest(snapshot.messages(), new GenerationOptions(outputTokens, null, null, List.of()),
                            List.of(), new GenerationRequest.TextOutput(), snapshot.sources(), definition.reference());
                    InvocationRequest<GenerationRequest> invocation = new InvocationRequest<>(request.capability(), binding.definition(),
                            generation.kind(), generation, request.options(), current);
                    return use.apply(new InvocationSubmission<>(invocation, snapshot, null, null, null));
                });
            });
        });
    }

    private static String instruction(EntryRequests.Action request, AiActionDefinition definition) {
        Map<String, StructuredValue> fields = request.input().fields();
        InputField rule = definition.input().get("instruction");
        if (!definition.input().keySet().containsAll(fields.keySet())
                || definition.target() == Target.RANGE_REQUIRED && request.target().rangeRef() == null
                || request.references().size() > definition.maxReferences()
                || request.maxOutputTokens() > definition.maxOutputTokens()
                || request.options().maxToolSteps() != 0) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_ACTION_INPUT);
        }
        StructuredValue supplied = fields.get("instruction");
        if (supplied == null && !rule.required()) {
            return "";
        }
        if (!(supplied instanceof StructuredValue.StringValue value) || value.value().isBlank()
                || value.value().length() > rule.maxCharacters()) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_ACTION_INPUT);
        }
        return "\n用户要求\n" + value.value();
    }
}
