package com.arte.ai.application.context;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.conversation.ConversationExecutionPolicy;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.pojo.context.AssistantSource;
import com.arte.ai.pojo.context.ChatLineage;
import com.arte.ai.pojo.context.ContextRequest;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.conversation.ConversationPage;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationResult;
import com.arte.ai.pojo.execution.ResultRef;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.ModelResult;
import com.arte.ai.pojo.tool.ToolChatRun;
import com.arte.ai.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.ai.spi.persistence.*;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.PageParam;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.ArtifactRef;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 加载当前会话的历史上下文，用于后续模型输入。
 * <p>
 * 仅从当前主体会话及已提交的完整结果加载最近十轮；失败／部分输出不进入模型上下文。
 * 幂等重放使用原快照中的历史，防止后续轮次或结果变化改变原请求语义。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/7 20:57 ✾
 */
@Slf4j
public final class ChatHistoryLoader {

    /**
     * 已加载的历史上下文，由 TextContextService 再追加本轮用户输入。
     *
     * @param messages  历史消息，按轮次顺序排列为 USER／ASSISTANT 对，不包含本轮用户输入。
     * @param selection 实际选入历史的会话版本及 Turn ID 列表；没有选入历史时为 null。
     */
    public record Loaded(List<ChatMessage> messages, ContextRequest.HistorySelection selection,
                         AssistantSource assistant, List<SourceRef> sources, ChatLineage lineage) {
        public Loaded(List<ChatMessage> messages, ContextRequest.HistorySelection selection, AssistantSource assistant, List<SourceRef> sources) {
            this(messages, selection, assistant, sources, null);
        }
        public Loaded(List<ChatMessage> messages, ContextRequest.HistorySelection selection) {
            this(messages, selection, null, List.of());
        }
    }

    /**
     * 一轮可用于后续模型输入的完整历史，关联原用户输入与规范化后的助手回答。
     *
     * @param turn   已校验关联关系的原历史轮次，提供用户消息和轮次标识。
     * @param answer 从完整成功结果中按原顺序合并得到的纯文本 ASSISTANT 消息。
     */
    private record Completed(Turn turn, ChatMessage answer, List<SourceRef> sources, ChatLineage.Candidate candidate,
                             boolean unknown, List<ChatLineage.ToolOutcome> tools, boolean truncated,
                             boolean toolRestricted, List<com.arte.core.pojo.reference.ArtifactRef> images) {
        private Completed(Turn turn, ChatMessage answer, List<SourceRef> sources, ChatLineage.Candidate candidate,
                          boolean unknown, List<ChatLineage.ToolOutcome> tools, boolean truncated, boolean toolRestricted) {
            this(turn, answer, sources, candidate, unknown, tools, truncated, toolRestricted, List.of());
        }

        private Completed images(List<com.arte.core.pojo.reference.ArtifactRef> refs) {
            return new Completed(turn, answer, sources, candidate, unknown, tools, truncated, toolRestricted, refs);
        }

        private Completed(Turn turn, ChatMessage answer, List<SourceRef> sources) {
            this(turn, answer, sources, null, true, List.of(), false, false);
        }

        private boolean managedOrUnknown() {
            return unknown || !sources.isEmpty() || !images.isEmpty();
        }
    }

    /**
     * 单次历史选择最多检查最近十轮，限制读取范围及上下文规模。
     * 先截取最近轮次，再筛选完整成功结果；跳过失败轮次后，不继续向更早历史补足十轮。
     */
    public static final int MAX_TURNS = 10;

    private final ConversationService conversationService;
    private final AdmissionAuthorization admissionAuthorization;
    private final ExecutionStore executionStore;
    private ExecutionLookupStore lookups;
    private GenerationAdmissionStore admissions;
    private final ContextSnapshotReader contextSnapshotStore;
    private final ExecutionResultStore executionResultStore;

    private final ToolChatRunStore runs;
    private com.arte.ai.spi.persistence.ConversationStateStore states;

    public ChatHistoryLoader conversationStates(com.arte.ai.spi.persistence.ConversationStateStore store) {
        this.states = store;
        return this;
    }

    public ChatHistoryLoader(ConversationService conversationService, AdmissionAuthorization admissionAuthorization,
                             ExecutionStore executionStore, ContextSnapshotReader contextSnapshotStore, ExecutionResultStore executionResultStore) {
        this(conversationService, admissionAuthorization, executionStore, contextSnapshotStore, executionResultStore, null);
    }

    public ChatHistoryLoader(ConversationService conversationService, AdmissionAuthorization admissionAuthorization,
                             ExecutionStore executionStore, ContextSnapshotReader contextSnapshotStore, ExecutionResultStore executionResultStore,
                             ToolChatRunStore runs) {
        this.runs = runs;
        this.conversationService = conversationService;
        this.admissionAuthorization = admissionAuthorization;
        this.executionStore = executionStore;
        this.lookups = executionStore;
        this.contextSnapshotStore = contextSnapshotStore;
        this.executionResultStore = executionResultStore;
    }

    public ChatHistoryLoader executionReads(ExecutionLookupStore lookups, GenerationAdmissionStore admissions) {
        this.lookups = java.util.Objects.requireNonNull(lookups);
        this.admissions = admissions;
        return this;
    }

    private Mono<Invocation> findAccepted(ExecutionOwner owner, String capabilityId, String idempotencyKey) {
        return admissions == null ? executionStore.findAccepted(owner, capabilityId, idempotencyKey)
                : admissions.findAccepted(owner, capabilityId, idempotencyKey);
    }

    /**
     * 加载本次提交所需的历史消息，不包含本轮用户输入。
     * selection 描述会话 ID、固定会话版本及最近轮次上限，本身不携带历史消息；当前不支持指定 Turn ID。
     * <p>
     * 校验会话权限及主体归属后，按主体、能力 ID 和幂等键查找原受理记录，根据是否查到 Invocation 选择加载路径：
     * <ol>
     *     <li>查到原调用：按幂等重试处理，要求选择的会话 ID、提交版本与原调用一致。
     *     通过原调用的 contextSnapshotId 读取已保存的 ContextSnapshot，恢复第一次受理时选入的历史。
     *     原快照包含历史消息和原本轮用户输入，因此去掉最后一条用户消息后返回；不重新选择最新历史，
     *     也不要求当前会话版本仍等于原提交版本。</li>
     *     <li>未查到原调用：按新提交处理，要求选择版本等于当前会话版本。
     *     版本为零时返回空历史；否则先选取最近 maxTurns 轮（最多十轮），再通过
     *     {@link #completed(Turn, Conversation)} 读取对应的权威执行状态及已提交结果。
     *     仅保留完整成功的纯文本回答，按轮次顺序组成 USER／ASSISTANT 消息对；跳过的轮次不向更早历史补足。
     *     活跃及不合格 UNKNOWN 拒绝加载；合格普通文本 UNKNOWN 整轮跳过，部分回复只保留展示。
     *     关联、存储或不支持的内容异常也会向调用方传播。</li>
     * </ol>
     * 有历史时仍需校验 ai:read 权限。返回后由 {@link TextContextService} 追加本次请求的用户输入；
     * 受理协调器再核对完整请求语义，决定返回原回执、报告幂等冲突或受理新调用。
     *
     * @param selection        历史选择条件，不能为空；turnIds 必须为空，maxTurns 为 1～MAX_TURNS，按固定会话版本选择最近轮次。
     * @param capabilityId     本次提交的能力 ID，与主体归属和幂等键共同确定原调用的查询范围。
     * @param executionContext 当前已认证执行的上下文，提供主体归属、权限、截止时间和本次操作的幂等键；重试应沿用原幂等键。
     * @return 历史消息及实际选入的 Turn ID／会话版本；无历史时返回 messages 为空、selection 为 null 的 Loaded，
     * 而非空 Mono；权限、版本、幂等冲突或历史数据异常通过 onError 返回。
     */
    public Mono<Loaded> load(ContextRequest.HistorySelection selection, String capabilityId, ExecutionContext executionContext) {
        return load(selection, capabilityId, executionContext, null);
    }

    public Mono<Loaded> load(ContextRequest.HistorySelection selection, String capabilityId, ExecutionContext executionContext,
                             ContextRequest.HistoryMode mode) {
        if (!selection.turnIds().isEmpty() || selection.maxTurns() > MAX_TURNS) {
            // 当前只支持按固定会话版本选择最近轮次，不支持指定 Turn ID 或超过十轮的选择。
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED));
        }
        ExecutionOwner owner = ExecutionOwners.from(executionContext);
        if (mode == ContextRequest.HistoryMode.NONE) {
            return conversationService.find(selection.conversationId(), executionContext).map(conversation -> {
                if (conversation.version() != selection.conversationVersion())
                    throw new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT);
                return empty(mode);
            });
        }
        return conversationService.find(selection.conversationId(), executionContext).flatMap(conversation ->
                // 先按主体归属、能力 ID 和幂等键查找原受理记录，再决定是否检查当前会话版本。
                // 原调用受理后会话版本可能已推进，重放必须优先恢复原输入历史。
                findAccepted(owner, capabilityId, executionContext.idempotencyKey()).flatMap(originalInvocation -> {
                    if (originalInvocation.conversation() == null
                            || !originalInvocation.conversation().conversationId().equals(selection.conversationId())
                            || originalInvocation.conversation().conversationVersion() != selection.conversationVersion()) {
                        // 同一幂等键对应的原调用必须属于相同会话及相同提交版本，否则是幂等语义冲突。
                        // 用户文本、生成参数等其余请求语义仍由受理协调器核对。
                        return Mono.error(new AdmissionException(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT));
                    }
                    // 使用原受理快照固定历史；缺失快照属于存储异常，不能改读最新历史来替代。
                    // 去掉快照最后一条原用户输入，仅返回历史；本轮输入由 TextContextService 重新追加。
                    return contextSnapshotStore.findSnapshot(owner, originalInvocation.contextSnapshotId())
                            .switchIfEmpty(Mono.error(new IllegalStateException("Accepted executionContext bytes are missing")))
                            .flatMap(contextSnapshot -> {
                                log.debug("AI history restored from accepted snapshot, invocationId={}, originalInvocationId={}, traceId={}, conversationId={}, snapshotId={}",
                                        executionContext.executionId(), originalInvocation.request().context().executionId(), executionContext.traceId(),
                                        selection.conversationId(), contextSnapshot.snapshotId());
                                TextInputs.requireActualSnapshot(originalInvocation, contextSnapshot);
                                Loaded loaded = new Loaded(contextSnapshot.messages().subList(0, contextSnapshot.messages().size() - 1),
                                        contextSnapshot.history(), contextSnapshot.assistant(), contextSnapshot.historySources(), contextSnapshot.lineage());
                                // 无历史时不需要额外的历史读取权限；有历史时，即使是幂等重放也重新校验 ai:read。
                                return admissionAuthorization.resourceContexts().authorize(contextSnapshot.sources(), Purpose.HISTORY, executionContext)
                                        .then(ChatLineageAccess.requireTools(loaded.lineage(), executionContext, lookups, admissionAuthorization))
                                        .then(loaded.messages().isEmpty() ? Mono.just(loaded)
                                                : admissionAuthorization.require(executionContext, AdmissionAuthorization.READ).thenReturn(loaded));
                            });
                }).switchIfEmpty(Mono.defer(() -> {
                    if (selection.conversationVersion() != conversation.version()) {
                        log.warn("AI history version conflict, invocationId={}, traceId={}, conversationId={}, expectedVersion={}, actualVersion={}",
                                executionContext.executionId(), executionContext.traceId(), conversation.conversationId(), selection.conversationVersion(), conversation.version());
                        // 仅新提交要求选择版本与当前会话版本一致，防止把新追加轮次混入旧版本请求。
                        return Mono.error(new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT));
                    }
                    // 新会话版本为零，尚未受理任何轮次，直接返回空历史且不创建历史选择记录。
                    if (conversation.version() == 0) {
                        return Mono.just(empty(mode));
                    }
                    return admissionAuthorization.require(executionContext, AdmissionAuthorization.READ).flatMap(currentContext -> {
                        PageParam firstPage = new PageParam();
                        firstPage.setCurrent(1L);
                        firstPage.setSize((long) selection.maxTurns());
                        Mono<List<Turn>> legacy = Mono.defer(() -> conversationService.turns(conversation.conversationId(), conversation.version(), firstPage, currentContext)
                                .flatMapMany(first -> {
                                    long last = Math.max(1, (first.total() + selection.maxTurns() - 1) / selection.maxTurns());
                                    List<Long> pages = last == 1 ? List.of(1L) : List.of(last - 1, last);
                                    return Flux.fromIterable(pages).concatMap(page -> {
                                        if (page == 1) {
                                            return Mono.just(first);
                                        }
                                        PageParam pagination = new PageParam();
                                        pagination.setCurrent(page);
                                        pagination.setSize((long) selection.maxTurns());
                                        return conversationService.turns(conversation.conversationId(), conversation.version(), pagination, currentContext);
                                    });
                                }).flatMapIterable(ConversationPage::records).collectList());
                        Mono<List<Turn>> currentTurns = states == null ? legacy : states.recentChatTurns(
                                        ExecutionOwners.from(currentContext), conversation.conversationId(), conversation.version(), selection.maxTurns())
                                .switchIfEmpty(legacy);
                        return currentTurns.flatMap(turns -> {
                                    List<Turn> recent = turns.stream().sorted(Comparator.comparingLong(Turn::sequence))
                                            .skip(Math.max(0, turns.size() - selection.maxTurns())).toList();
                                    // 按历史顺序逐轮读取权威执行状态和已提交结果；concatMap 保留顺序。
                                    // 已知失败及合格普通文本 UNKNOWN 整轮跳过，活跃／不合格未知状态及完整性错误终止加载。
                                    return Flux.fromIterable(recent).concatMap(turn -> completed(turn, conversation, currentContext, mode))
                                            .collectList();
                                }).flatMap(completed -> {
                                    var retained = mode == ContextRequest.HistoryMode.EXCLUDE_MANAGED
                                            ? completed.stream().filter(value -> !value.managedOrUnknown()).toList() : completed;
                                    var sources = retained.stream().flatMap(turn -> turn.sources().stream()).distinct().toList();
                                    var proof = mode == null && retained.stream().allMatch(value -> value.candidate() == null)
                                            ? null : lineage(retained, completed.size() - retained.size());
                                    ArrayList<ChatMessage> messages = new ArrayList<>();
                                    retained.forEach(turn -> {
                                        messages.add(turn.turn().userMessage());
                                        messages.add(turn.answer());
                                    });
                                    var actual = retained.isEmpty() ? null : new ContextRequest.HistorySelection(selection.conversationId(),
                                            selection.conversationVersion(), retained.stream().map(turn -> turn.turn().turnId()).toList(), selection.maxTurns());
                                    return admissionAuthorization.resourceContexts().authorize(sources, Purpose.HISTORY, currentContext)
                                            .then(ChatLineageAccess.requireTools(proof, currentContext, lookups, admissionAuthorization))
                                            .thenReturn(new Loaded(List.copyOf(messages), actual, null, sources, proof));
                                });
                    });
                })));
    }

    /**
     * 从一轮历史中选取可用于后续模型输入的完整纯文本回答。
     * 优先使用显式选中的类型化候选，未选择时使用最新候选；Invocation 与 Run 分别核验权威结果。
     *
     * @param turn         待检查的历史轮次，候选关联来自已受理的会话记录。
     * @param conversation 已校验当前读取权限的会话及 owner，用于核验候选的直接关联和普通文本资格。
     * @return 完整成功问答；已知失败或合格普通文本 UNKNOWN 整轮返回 empty。
     * 活跃、不合格 UNKNOWN、归属／关联错误及成功结果损坏明确拒绝，不作为可跳过的失败吞掉。
     */
    private Mono<Completed> completed(Turn turn, Conversation conversation, ExecutionContext current, ContextRequest.HistoryMode mode) {
        ExecutionOwner owner = conversation.owner();
        if (!turn.conversationId().equals(conversation.conversationId())) {
            return Mono.error(new IllegalStateException("History turn does not match conversation"));
        }
        AnswerCandidate candidate = turn.effectiveCandidate();
        if (candidate == null) {
            return Mono.empty();
        }
        if (candidate.kind() == AnswerCandidate.Kind.TOOL_CHAT_RUN) {
            return completedRun(turn, owner, candidate.executionId(), mode, current);
        }
        String id = candidate.executionId();
        return lookups.find(owner, id).switchIfEmpty(Mono.error(new IllegalStateException("History invocation is missing")))
                .flatMap(invocation -> {
                    // 候选 Invocation 必须同时关联目标会话和目标 Turn，不能仅凭列表中的 ID 信任其来源。
                    if (!invocation.request().context().executionId().equals(id)
                            || !ExecutionOwners.from(invocation.request().context()).equals(owner)
                            || invocation.conversation() == null || !invocation.conversation().conversationId().equals(turn.conversationId())
                            || !invocation.conversation().turnId().equals(turn.turnId())) {
                        return Mono.error(new IllegalStateException("History invocation does not match its turn"));
                    }
                    if (!invocation.state().terminal() || invocation.state() == Invocation.State.UNKNOWN
                            && !ConversationExecutionPolicy.ordinaryText(invocation, conversation, turn)) {
                        log.debug("AI history blocked by unresolved invocation, conversationId={}, turnId={}, historyInvocationId={}, state={}",
                                turn.conversationId(), turn.turnId(), id, invocation.state());
                        return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_BUSY));
                    }
                    // 仅保留成功且具有完整结果引用的调用；失败、取消等已知终态及部分结果不进入模型历史。
                    if (invocation.state() != Invocation.State.SUCCEEDED) {
                        log.debug("AI history turn skipped, conversationId={}, turnId={}, historyInvocationId={}, state={}, resultAvailable={}, partialResult={}",
                                turn.conversationId(), turn.turnId(), id, invocation.state(), invocation.result() != null,
                                invocation.result() != null && invocation.result().partial());
                        return Mono.empty();
                    }
                    if (invocation.result() == null || invocation.result().partial()) {
                        return Mono.error(new IllegalStateException("Successful history result is incomplete"));
                    }
                    List<SourceRef> sources = invocation.request().input() instanceof GenerationRequest input ? input.sources() : List.of();
                    GenerationRequest generation = (GenerationRequest) invocation.request().input();
                    List<ArtifactRef> imageDependencies = generation.vision() == null ? List.of()
                            : java.util.stream.Stream.concat(generation.vision().dependencies().stream(),
                                    generation.vision().images().stream().map(com.arte.ai.pojo.generation.VisionInput.Image::original))
                            .distinct().toList();
                    if (mode == ContextRequest.HistoryMode.EXCLUDE_MANAGED && (!sources.isEmpty() || !imageDependencies.isEmpty())) {
                        return Mono.just(new Completed(turn, null, sources));
                    }
                    var answer = executionResultStore.find(owner, id, invocation.result())
                            .switchIfEmpty(Mono.error(new IllegalStateException("Committed history result bytes are missing")))
                            .flatMap(result -> answer(turn, result));
                    return answer.flatMap(found -> contextSnapshotStore.findSnapshot(owner, invocation.contextSnapshotId())
                            .map(snapshot -> {
                                TextInputs.requireActualSnapshot(invocation, snapshot);
                                var proof = snapshot.lineage();
                                return withEvidence(found, candidate, invocation.result(), sources, proof == null || proof.unknown(),
                                        proof == null ? List.of() : proof.tools(),
                                        !snapshot.truncations().isEmpty() || proof != null && proof.truncated(),
                                        proof != null && proof.toolRestricted()).images(imageDependencies);
                            }).defaultIfEmpty(withEvidence(found, candidate, invocation.result(), sources, true, List.of(), false, false).images(imageDependencies))
                            .flatMap(item -> checkExclusion(item, mode, current))
                            .onErrorResume(AdmissionException.class, invalid -> mode == ContextRequest.HistoryMode.EXCLUDE_MANAGED
                                    ? Mono.just(new Completed(turn, null, List.of())) : Mono.error(invalid)));

                });
    }

    private Mono<Completed> answer(Turn turn, InvocationResult result) {
        // 再核对结果字节的能力类型与模型输出完整性，不能只依赖 Invocation 的成功状态。
        if (!(result instanceof InvocationResult.Generation(ModelResult value)) || !value.complete()) {
            return Mono.error(new IllegalStateException("Successful history result type or completeness mismatch"));
        }
        List<ChatMessage> outputs = value.outputs();
        // 当前历史链路只支持非空的纯文本助手输出；工具调用、工具关联及多模态内容均显式拒绝。
        if (value.structuredOutput() != null || outputs.isEmpty() || outputs.stream().anyMatch(message -> !message.toolCalls().isEmpty()
                || message.toolCallId() != null || message.content().stream().anyMatch(part -> !(part instanceof ChatMessage.Text)))) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED));
        }
        // 只合并该轮最终 assistant 文本；工具过程独立保留。
        List<ChatMessage.ContentPart> parts = outputs.stream().flatMap(message -> message.content().stream()).toList();
        return Mono.just(new Completed(turn, new ChatMessage("history-" + turn.turnId(),
                ChatMessage.Role.ASSISTANT, parts, List.of(), null), List.of()));
    }

    private Mono<Completed> completedRun(Turn turn, ExecutionOwner owner, String id, ContextRequest.HistoryMode mode, ExecutionContext current) {
        if (runs == null) {
            return Mono.error(new IllegalStateException("Run history reader is unavailable"));
        }
        return runs.find(owner, id).switchIfEmpty(Mono.error(new IllegalStateException("History Run is missing"))).flatMap(run ->
                runs.link(owner, id).switchIfEmpty(Mono.error(new IllegalStateException("History Run link is missing"))).flatMap(link -> {
                    if (!link.conversationId().equals(turn.conversationId()) || !link.turnId().equals(turn.turnId())) {
                        return Mono.error(new IllegalStateException("History Run does not match turn"));
                    }
                    if (!run.state().terminal()) {
                        return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_BUSY));
                    }
                    if (run.state() != ToolChatRun.State.SUCCEEDED) {
                        return Mono.empty();
                    }
                    if (link.finalInvocationId() == null || run.result() == null || run.result().partial()) {
                        return Mono.error(new IllegalStateException("Successful Run final answer is missing"));
                    }
                    return lookups.find(owner, link.finalInvocationId())
                            .switchIfEmpty(Mono.error(new IllegalStateException("Run final model is missing"))).flatMap(child -> {
                                if (!id.equals(child.request().context().parentExecutionId()) || child.conversation() != null
                                        || child.state() != Invocation.State.SUCCEEDED || !run.result().equals(child.result())) {
                                    return Mono.error(new IllegalStateException("Run final model identity mismatch"));
                                }
                                return executionResultStore.find(owner, link.finalInvocationId(), run.result())
                                        .switchIfEmpty(Mono.error(new IllegalStateException("Run final result is missing")))
                                        .flatMap(value -> {
                                            if (!(value instanceof InvocationResult.Generation(ModelResult value1))
                                                    || value1.finishReason() != ModelResult.FinishReason.STOP) {
                                                return Mono.error(new IllegalStateException("Run final answer is incomplete"));
                                            }
                                            return answer(turn, value).flatMap(found -> runEvidence(owner, id, found, run.result(), current))
                                                    .flatMap(item -> checkExclusion(item, mode, current))
                                                    .onErrorResume(org.springframework.security.access.AccessDeniedException.class, failure ->
                                                            mode == ContextRequest.HistoryMode.EXCLUDE_MANAGED
                                                                    ? Mono.just(new Completed(turn, null, List.of())) : Mono.error(failure));
                                        });
                            });
                }));
    }

    private Mono<Completed> runEvidence(ExecutionOwner owner, String runId, Completed found, ResultRef result, ExecutionContext current) {
        var candidate = AnswerCandidate.run(runId);
        return runs.snapshot(owner, runId).flatMap(snapshot -> {
            var source = snapshot.initialContext();
            return ChatLineageAccess.run(runId, source.lineage(), source.sources(), current, runs, lookups,
                            executionResultStore, admissionAuthorization)
                    .map(evidence -> withEvidence(found, candidate, result, evidence.sources(), evidence.lineage().unknown(),
                            evidence.lineage().tools(), evidence.lineage().truncated(), true));
        }).defaultIfEmpty(withEvidence(found, candidate, result, List.of(), true, List.of(), false, true));
    }

    private Mono<Completed> checkExclusion(Completed item, ContextRequest.HistoryMode mode, ExecutionContext current) {
        if (mode != ContextRequest.HistoryMode.EXCLUDE_MANAGED || item.managedOrUnknown() || item.tools().isEmpty())
            return Mono.just(item);
        return ChatLineageAccess.requireTools(new ChatLineage(List.of(), 0, false, item.tools()), current, lookups, admissionAuthorization)
                .thenReturn(item).onErrorResume(org.springframework.security.access.AccessDeniedException.class,
                        denied -> Mono.just(new Completed(item.turn(), null, List.of())));
    }

    private static Loaded empty(ContextRequest.HistoryMode mode) {
        return new Loaded(List.of(), null, null, List.of(),
                mode == null ? null : new ChatLineage(List.of(), 0, false, List.of()));
    }

    private static Completed withEvidence(Completed found, AnswerCandidate candidate, ResultRef result,
                                          List<SourceRef> sources, boolean unknown, List<ChatLineage.ToolOutcome> tools, boolean truncated, boolean toolRestricted) {
        return new Completed(found.turn(), found.answer(), sources, new ChatLineage.Candidate(found.turn().turnId(), candidate, result), unknown, tools, truncated, toolRestricted);
    }

    private static ChatLineage lineage(List<Completed> retained, int excluded) {
        var tools = retained.stream().flatMap(value -> value.tools().stream()).distinct().limit(257).toList();
        return new ChatLineage(retained.stream().map(Completed::candidate).filter(java.util.Objects::nonNull).toList(), excluded,
                retained.stream().anyMatch(Completed::unknown) || tools.size() > 256, tools.stream().limit(256).toList(), retained.stream().anyMatch(Completed::truncated), null, retained.stream().anyMatch(Completed::toolRestricted),
                retained.stream().flatMap(item -> item.images().stream()).distinct().toList());
    }

}
