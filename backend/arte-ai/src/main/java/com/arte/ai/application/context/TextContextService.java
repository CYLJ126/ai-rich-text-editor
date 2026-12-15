package com.arte.ai.application.context;

import com.arte.ai.api.context.ContextService;
import com.arte.ai.api.control.BindingManager;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.control.ExecutionPolicies;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.AiExecutionPolicy;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.adapter.ResourceContextAdapter.MaterialFit;
import com.arte.ai.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.ai.spi.assistant.AssistantContextAccess;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.persistence.ContextSnapshotReader;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 用户文本及服务端有界会话历史组装
 * <p>
 * 固定已授权资料并记录实际模型输入。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 16:22 ✾
 */
@Slf4j
public final class TextContextService implements ContextService {

    private final AdmissionAuthorization admissionAuthorization;
    private final BindingManager bindingManager;
    private final ContextSnapshotReader contextSnapshotStore;
    private final AiExecutionPolicy ceiling;
    private final Clock clock;
    private final AiExecutionPolicyProvider policies;
    private final ChatHistoryLoader chatHistoryLoader;
    private AssistantContextAccess assistants;
    private com.arte.ai.api.entry.ChatResultEvidenceService chatResults;

    public TextContextService chatResults(com.arte.ai.api.entry.ChatResultEvidenceService chatResults) {
        this.chatResults = chatResults;
        return this;
    }

    /**
     * 生产装配使用显式政策端口，来源选择由装配层负责。
     */
    public TextContextService(AdmissionAuthorization admissionAuthorization, BindingManager bindingManager, ContextSnapshotReader contextSnapshotStore,
                              AiProperties.Limits limits, Clock clock, ChatHistoryLoader chatHistoryLoader, AiExecutionPolicyProvider policies) {
        this.admissionAuthorization = admissionAuthorization;
        this.bindingManager = bindingManager;
        this.contextSnapshotStore = contextSnapshotStore;
        this.ceiling = ExecutionPolicies.from(java.util.Objects.requireNonNull(limits));
        this.clock = clock;
        this.policies = java.util.Objects.requireNonNull(policies);
        this.chatHistoryLoader = chatHistoryLoader;
    }

    public TextContextService assistants(AssistantContextAccess assistants) {
        this.assistants = assistants;
        return this;
    }

    @Override
    public Mono<ContextSnapshot> assemble(ContextRequest contextRequest, ResolvedBinding resolvedBinding, ExecutionContext executionContext) {
        return assemble(contextRequest, resolvedBinding, executionContext, null, null);
    }

    @Override
    public Mono<ContextSnapshot> assembleForAssistant(ContextRequest request, ResolvedBinding binding,
                                                      ExecutionContext context, DefinitionRef profile) {
        if (assistants == null) {
            return ContextService.super.assembleForAssistant(request, binding, context, profile);
        }
        return assemble(request, binding, context, profile, null);
    }

    public Mono<ContextSnapshot> assembleTrial(ContextRequest request, ResolvedBinding binding,
                                               ExecutionContext context, AssistantContextAccess.Prompt prompt) {
        if (request.history() != null || prompt.source().trialId() == null) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT));
        }
        return assemble(request, binding, context, null, prompt);
    }

    private Mono<ContextSnapshot> assemble(ContextRequest request, ResolvedBinding binding, ExecutionContext context,
                                           DefinitionRef profile, AssistantContextAccess.Prompt trial) {
        return policies.current(context).flatMap(policy -> assemble(request, binding, context,
                policy.intersect(ceiling), profile, trial));
    }

    private Mono<ContextSnapshot> assemble(ContextRequest contextRequest, ResolvedBinding resolvedBinding,
                                           ExecutionContext executionContext, AiExecutionPolicy policy, DefinitionRef profile,
                                           AssistantContextAccess.Prompt trial) {
        return admissionAuthorization.require(executionContext, AdmissionAuthorization.INVOKE)
                .flatMap(currentContext -> bindingManager.resolve(resolvedBinding.definition(),
                        resolvedBinding.capability().definition(), currentContext))
                .flatMap(actualBinding -> {
                    // 重新解析的绑定必须与调用方传入的绑定一致，避免使用已变化或不匹配的模型配置。
                    if (!actualBinding.equals(resolvedBinding) || !contextRequest.memoryIds().isEmpty()) {
                        throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED);
                    }
                    if (contextRequest.messages().size() != 1) {
                        throw new AdmissionException(ResultCodeEnum.AI_ONLY_SINGLE_USER_TEXT_SUPPORTED);
                    }
                    TextInputs.validateContext(contextRequest.messages(), ExecutionPolicies.legacy(policy));
                    // Token 容量约束必须采用固定模型绑定的上下文窗口；当前不执行工具，工具预留必须为零。
                    // 这里校验的是模型输入／输出容量，不是预算账户的金额或供应商实际计费用量。
                    if (contextRequest.budget().contextWindowTokens() != resolvedBinding.contextWindowTokens()
                            || contextRequest.budget().reservedToolTokens() != 0) {
                        throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_MISMATCH);
                    }
                    // 未指定 history 时不读取历史；指定时按主体归属和会话版本加载有界的完整成功回复。
                    // 同一幂等请求重放时复用原快照中的历史，避免后续轮次改变原请求的输入语义。
                    return contextRequest.history() == null ? Mono.just(new ChatHistoryLoader.Loaded(List.of(), null))
                            : chatHistoryLoader.load(contextRequest.history(), resolvedBinding.capability().definition().id(), executionContext, contextRequest.historyMode());
                }).flatMap(loaded -> {
                    if (loaded.assistant() != null) {
                        if (profile == null || !profile.equals(loaded.assistant().profile())) {
                            return Mono.error(new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT));
                        }
                        return Mono.just(loaded);
                    }
                    if (profile == null && trial == null) {
                        return Mono.just(loaded);
                    }
                    Mono<AssistantContextAccess.Prompt> prompt = trial == null ? assistants.resolve(executionContext, profile) : Mono.just(trial);
                    return prompt.map(value -> {
                        List<ChatMessage> messages = new ArrayList<ChatMessage>();
                        messages.add(new ChatMessage(UUID.randomUUID().toString(), ChatMessage.Role.SYSTEM,
                                List.of(new ChatMessage.Text(value.instruction())), List.of(), null));
                        messages.addAll(loaded.messages());
                        return new ChatHistoryLoader.Loaded(messages, loaded.selection(), value.source(), loaded.sources(), loaded.lineage());
                    });
                }).flatMap(loaded -> resolveRewrite(contextRequest, executionContext, loaded)
                        .flatMap(rewrite -> resolveResources(contextRequest, executionContext)
                                .map(fragments -> snapshot(contextRequest, resolvedBinding, policy, rewrite, fragments)))).doOnNext(snapshot -> log.debug("AI context assembled, invocationId={}, traceId={}, snapshotId={}, messageCount={}, inputTokens={}, historyTurns={}",
                        executionContext.executionId(), executionContext.traceId(), snapshot.snapshotId(), snapshot.messages().size(), snapshot.inputTokens(),
                        snapshot.history() == null ? 0 : snapshot.history().turnIds().size()));
    }

    private record PreparedInput(ChatHistoryLoader.Loaded history, String rewriteText) {
    }

    private Mono<PreparedInput> resolveRewrite(ContextRequest request, ExecutionContext context, ChatHistoryLoader.Loaded history) {
        var original = request.rewriteSource();
        if (original == null) return Mono.just(new PreparedInput(history, null));
        if (chatResults == null || request.history() == null || !request.history().conversationId().equals(original.query().conversationId())
                || history.lineage() == null) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED));
        }
        return chatResults.find(original.query(), context).flatMap(evidence -> {
            if (!original.expectedResult().equals(evidence.result()))
                return Mono.error(new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT));
            var prior = history.lineage();
            var source = evidence.lineage();
            var tools = Stream.concat(prior.tools().stream(), source == null ? Stream.empty() : source.tools().stream())
                    .distinct().limit(257).toList();
            var lineage = new com.arte.ai.pojo.context.ChatLineage(prior.candidates(), prior.excluded(),
                    prior.unknown() || source == null || source.unknown() || tools.size() > 256,
                    tools.stream().limit(256).toList(), prior.truncated() || !evidence.truncations().isEmpty()
                    || source != null && source.truncated(), original,
                    prior.toolRestricted() || evidence.adoption() == com.arte.ai.api.entry.ChatResultEvidenceService.Adoption.TOOL_RESTRICTED
                            || source != null && source.toolRestricted(),
                    Stream.concat(prior.images().stream(), source == null ? Stream.empty() : source.images().stream()).distinct().toList());
            var sources = Stream.concat(history.sources().stream(), evidence.sources().stream()).distinct().toList();
            return admissionAuthorization.resourceContexts().authorize(sources, Purpose.HISTORY, context)
                    .thenReturn(new PreparedInput(new ChatHistoryLoader.Loaded(history.messages(), history.selection(), history.assistant(),
                            sources, lineage), evidence.text()));
        });
    }

    private Mono<List<ContextSnapshot.Fragment>> resolveResources(ContextRequest request, ExecutionContext context) {
        // 先编入必需目标和完整资料，再按用户选择顺序分配可选资料预算。
        List<ResourceVersionRef> references = Stream.concat(Stream.ofNullable(request.target()),
                Stream.concat(request.resources().stream().filter(this::requiresComplete),
                        request.resources().stream().filter(ref -> !requiresComplete(ref)))).distinct().toList();
        if (references.size() > ResourceContexts.MAX_REFERENCES) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED));
        }
        return admissionAuthorization.resourceContexts().resolveBatch(references, request.budget(), context)
                .map(fragments -> fragments.stream().map(resolved -> {
                    var ref = resolved.source().resource();
                    ContextSnapshot.Origin origin = ref.equals(request.target())
                            ? ContextSnapshot.Origin.TARGET : ContextSnapshot.Origin.USER_SELECTED;
                    String id = CanonicalJson.digest(CanonicalJson.fields("resource", ref, "role", origin));
                    return new ContextSnapshot.Fragment(origin, new SourceRef(id, ref, resolved.source().excerptDigest()),
                            resolved.text(), resolved.originalCharacters());
                }).toList());
    }

    private ContextSnapshot snapshot(ContextRequest request, ResolvedBinding binding, AiExecutionPolicy policy,
                                     PreparedInput prepared, List<ContextSnapshot.Fragment> selected) {
        var loaded = prepared.history();
        List<ChatMessage> messages = new ArrayList<>(loaded.messages());
        ChatMessage original = request.messages().getFirst();
        if (prepared.rewriteText() != null) {
            var content = new ArrayList<>(original.content());
            content.add(TextInputs.rewritePart(prepared.rewriteText()));
            original = new ChatMessage(original.messageId(), original.role(), content, List.of(), null);
        }
        messages.add(original);
        AiProperties.Limits limits = ExecutionPolicies.legacy(policy);
        TextInputs.validateContext(messages, limits, loaded.assistant() != null);
        long remainingBytes = Math.min(limits.maxInputBytes() - TextInputs.utf8Bytes(messages),
                request.budget().maxInputTokens() - TextInputs.estimatedTokens(messages));
        long remainingCharacters = ContractChecks.MAX_TEXT_CHARS - messages.stream().mapToLong(ChatMessage::characterCount).sum();
        if (remainingBytes < 0 || remainingCharacters < 0) {
            throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
        }

        List<ChatMessage.ContentPart> parts = new ArrayList<>(original.content());
        List<ContextSnapshot.Fragment> included = new ArrayList<>();
        List<ContextSnapshot.Truncation> truncations = new ArrayList<>();
        for (ContextSnapshot.Fragment selection : selected) {
            ResourceVersionRef reference = selection.source().resource();
            boolean required = selection.origin() == ContextSnapshot.Origin.TARGET || requiresComplete(reference);
            boolean optionalComplete = admissionAuthorization.resourceContexts().materialFit(reference) == MaterialFit.OPTIONAL_COMPLETE;
            ContextSnapshot.Fragment fragment = parts.size() == ContractChecks.MAX_PARTS ? null
                    : fit(selection, required || optionalComplete, remainingBytes, remainingCharacters);
            if (fragment == null && required) {
                throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
            }
            if (fragment != null) {
                ChatMessage.Text part = TextInputs.resourcePart(fragment);
                parts.add(part);
                remainingBytes -= utf8(part.text());
                remainingCharacters -= part.text().length();
                included.add(fragment);
            }
            long omitted = selection.originalCharacters() - (fragment == null ? 0 : fragment.text().length());
            if (omitted > 0 && !optionalComplete) {
                truncations.add(new ContextSnapshot.Truncation(selection.source().citationId(), ContextSnapshot.TruncationReason.CAPACITY, omitted));
            }
        }
        if (!included.isEmpty()) {
            messages.set(messages.size() - 1, new ChatMessage(original.messageId(), original.role(), parts, List.of(), null));
        }
        if (Stream.concat(included.stream().map(ContextSnapshot.Fragment::source), loaded.sources().stream())
                .map(SourceRef::resource).distinct().count() > ResourceContexts.MAX_REFERENCES
                || Stream.concat(included.stream().map(ContextSnapshot.Fragment::source), loaded.sources().stream())
                .distinct().count() > ContractChecks.MAX_ITEMS) {
            throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
        }
        Instant now = clock.instant();
        return new ContextSnapshot(UUID.randomUUID().toString(), loaded.selection(), binding.definition(), messages, included,
                request.budget(), TextInputs.estimatedTokens(messages), true, TextInputs.TOKENIZER, truncations,
                TextInputs.snapshotDigest(messages, included, truncations, loaded.sources(), loaded.lineage()),
                now, now.plus(limits.snapshotRetention()), loaded.assistant(), loaded.sources(), loaded.lineage());
    }

    private boolean requiresComplete(ResourceVersionRef reference) {
        return reference.rangeRef() == null || admissionAuthorization.resourceContexts().materialFit(reference) == MaterialFit.REQUIRED_COMPLETE;
    }

    private static ContextSnapshot.Fragment fit(ContextSnapshot.Fragment fragment, boolean required, long bytes, long characters) {
        if (fits(fragment, bytes, characters)) {
            return fragment;
        }
        if (required) {
            return null;
        }
        String text = fragment.text();
        ContextSnapshot.Fragment accepted = null;
        int first = 0;
        while (Character.isWhitespace(text.codePointAt(first))) {
            first = text.offsetByCodePoints(first, 1);
        }
        int firstContent = text.offsetByCodePoints(first, 1);
        int low = firstContent;
        int high = text.length() - 1;
        while (low <= high) {
            int midpoint = (low + high) / 2;
            int end = Character.isHighSurrogate(text.charAt(midpoint - 1)) ? midpoint - 1 : midpoint;
            if (end < firstContent) {
                low = midpoint + 1;
                continue;
            }
            String excerpt = text.substring(0, end);
            SourceRef source = new SourceRef(fragment.source().citationId(), fragment.source().resource(), CanonicalJson.sha256(excerpt));
            ContextSnapshot.Fragment candidate = new ContextSnapshot.Fragment(fragment.origin(), source, excerpt, text.length());
            if (fits(candidate, bytes, characters)) {
                accepted = candidate;
                low = midpoint + 1;
            } else {
                high = midpoint - 1;
            }
        }
        return accepted;
    }

    private static boolean fits(ContextSnapshot.Fragment fragment, long bytes, long characters) {
        if (fragment.text().length() > Math.min(bytes, characters)) {
            return false;
        }
        String part = TextInputs.resourceText(fragment);
        return part.length() <= characters && utf8(part) <= bytes;
    }

    private static int utf8(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    @Override
    public Mono<ContextSnapshot> find(String snapshotId, ExecutionContext context) {
        return admissionAuthorization.require(context, AdmissionAuthorization.READ)
                .flatMap(currentContext -> contextSnapshotStore.findSnapshot(ExecutionOwners.from(currentContext), snapshotId)
                        .flatMap(snapshot -> admissionAuthorization.resourceContexts().authorize(snapshot.sources(), Purpose.REPLAY, currentContext)
                                .thenReturn(snapshot)))
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_CONTEXT_NOT_FOUND)));
    }
}
