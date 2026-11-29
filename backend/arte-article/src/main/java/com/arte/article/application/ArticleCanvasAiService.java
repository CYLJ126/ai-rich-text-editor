package com.arte.article.application;

import com.arte.ai.api.entry.PreparedActionService;
import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.pojo.execution.ControlReceipt;
import com.arte.ai.pojo.execution.ExecutionControlRequest;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleCanvasAi;
import com.arte.article.contract.ArticleCanvasAi.*;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.infrastructure.ArticleCanvasAiStore;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Candidate;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Material;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Work;
import com.arte.article.infrastructure.ArticleCanvasAiStore.WorkerInput;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.diagnostics.SafeExceptionDiagnostics;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.platform.PlatformIdGenerator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static com.arte.article.application.ArticleAiExecutionContext.Operation.*;
import static com.arte.article.contract.ArticleErrorCode.*;

/**
 * 画布 AI 的业务线程与候选。模型受理、取消和费用事实始终使用公共 AI 运行时。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 13:26 ✾
 */
@Slf4j
public final class ArticleCanvasAiService implements AutoCloseable {

    public static final String OPERATION_SCHEMA = ArticleCanvasAi.OPERATION_RESULT;
    public static final String ADOPTION_SCHEMA = ArticleCanvasAi.ADOPTION_RESULT;
    public static final String SUBMIT_COMMAND = "article:canvas-ai:submit";
    public static final String CANCEL_COMMAND = "article:canvas-ai:cancel";
    public static final String ADOPT_COMMAND = "article:canvas-ai:adopt";
    public static final String UNDO_COMMAND = "article:canvas-ai:undo";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ArticleAiContextAdapter texts;
    private final ArticleAiExecutionContext contexts;
    private final PreparedActionService actions;
    private final ExecutionControl control;
    private final AiProperties properties;
    private final Clock clock;
    private final PlatformIdGenerator ids;
    private final ReactiveHistory reactiveHistory;
    private final ScheduledExecutorService worker;
    private final AtomicBoolean running = new AtomicBoolean();
    private final boolean enabled;
    private final boolean canvasEnabled;

    public boolean enabled() {
        return enabled && historyAvailable() && canvasEnabled;
    }

    public boolean historyAvailable() {
        return reactiveHistory.available();
    }

    public record Task(String canvasType, String task, String entryId, boolean available, String reason,
                       int maxOutputTokens, int timeoutSeconds) {
    }

    public record CandidateView(Candidate candidate, boolean stale, DraftRef targetDraft) {
    }

    /**
     * 持锁推进的轮次结果、可选候选及线程活动槽位状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 08:34 ✾
     */
    public record TurnUpdate(Turn turn, boolean finished, Candidate candidate) {
        public TurnUpdate(Turn turn, boolean finished) {
            this(turn, finished, null);
        }
    }

    /**
     * 固定来源读取后可用于历史摘要或澄清的画布轮次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 09:19 ✾
     */
    public record PreparationTurn(Turn turn, Material material, String summary) {
    }

    /**
     * 按时间顺序提供已选历史轮次及历史截断说明。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 09:19 ✾
     */
    public record PreparationHistory(List<PreparationTurn> turns, List<String> notes) {
        public PreparationHistory {
            turns = List.copyOf(turns);
            notes = List.copyOf(notes);
        }
    }

    /**
     * 同一只读事务内取得的画布输入、历史和引用。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 09:19 ✾
     */
    public record PreparationInputs(String basis, List<ResourceVersionRef> basisReferences, PreparationHistory history,
                                    PreparationTurn clarification, List<ArticleAiContextAdapter.Excerpt> excerpts, long baseRevision) {
    }

    /**
     * 画布 AI 历史查询、准备资料及后台工作项的响应式持久化。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 07:42 ✾
     */
    public interface ReactiveHistory {
        boolean available();

        Mono<List<ArticleCanvasAiStore.Thread>> threads(TrustedActor actor, Query query, int limit);

        Mono<List<Turn>> turns(TrustedActor actor, Query query, int limit);

        Mono<JsonNode> materials(TrustedActor actor, Query query);

        Mono<JsonNode> selection(TrustedActor actor, Options input);

        Mono<CandidateView> candidate(TrustedActor actor, Query query);

        Mono<Void> requireRead(TrustedActor actor, TargetRef target);

        Mono<ArticleAiContextAdapter.Excerpt> reference(TrustedActor actor, TargetRef target, ResourceVersionRef ref);

        Mono<Material> persistMaterial(TrustedActor actor, Material material);

        Flux<Work> pendingWork();

        Mono<Boolean> claimWork(Work work);

        Mono<WorkerInput> workerInput(Work work);

        Mono<TrustedActor> workerActor(ExecutionContext context);

        Mono<Void> releaseWork(Work work);

        Mono<CommandReceipt<Operation>> cancel(TrustedActor actor, CommandMeta meta, Cancel input, String requestDigest);

        Mono<CommandReceipt<Operation>> submit(TrustedActor actor, CommandMeta meta, Submit input, String encoded, boolean enabled);

        Mono<Turn> turnForReceipt(TrustedActor actor, Query query);

        Mono<Operation> operation(TrustedActor actor, TargetRef target, String turnId);

        Mono<Material> advanceMaterial(TrustedActor actor, TargetRef target, String materialId);

        Mono<Operation> changeTurn(TrustedActor actor, TargetRef target, String turnId, Work lease, Function<Turn, TurnUpdate> change);

        Mono<CommandReceipt<?>> adoptionReceipt(TrustedActor actor, AdoptionQuery query);

        Mono<CommandReceipt<Adoption>> adopt(TrustedActor actor, CommandMeta meta, Adopt input, String requestDigest);

        Mono<CommandReceipt<Adoption>> undo(TrustedActor actor, CommandMeta meta, Undo input, String requestDigest);

        Mono<Material> prepareMaterial(TrustedActor actor, Prepare input, Function<PreparationInputs, Material> compose);
    }

    public record Page<T>(List<T> records, String nextCursor) {
    }

    public ArticleCanvasAiService(ReactiveHistory history, ArticleAiContextAdapter texts, ArticleAiExecutionContext contexts,
                                  PreparedActionService actions, ExecutionControl control, AiProperties properties, Clock clock,
                                  PlatformIdGenerator ids, boolean enabled, boolean canvasEnabled) {
        this.texts = texts;
        this.contexts = contexts;
        this.actions = actions;
        this.control = control;
        this.properties = properties;
        this.clock = clock;
        this.ids = ids;
        this.reactiveHistory = Objects.requireNonNull(history);
        this.enabled = enabled;
        this.canvasEnabled = canvasEnabled;
        worker = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "article-canvas-ai");
            thread.setDaemon(true);
            return thread;
        });
        worker.scheduleWithFixedDelay(this::tick, 2, 2, TimeUnit.SECONDS);
    }

    public Mono<List<Task>> tasks(TrustedActor actor, Authentication auth, TargetRef target) {
        if (!enabled()) {
            return readable(actor, target).thenReturn(List.of(
                    new Task("drawio", "GENERATE", entry("drawio", "GENERATE"), false, "画布 AI 新调用尚未开放，可核对已有轮次", 0, 0),
                    new Task("mindmap", "GENERATE", entry("mindmap", "GENERATE"), false, "画布 AI 新调用尚未开放，可核对已有轮次", 0, 0)));
        }
        return readable(actor, target).then(Mono.defer(() ->
                contexts.prepare(auth, target.target(), CANVAS_RECOVERY, Duration.ofSeconds(30), null, properties.releaseRef(), UUID.randomUUID().toString(), current -> {
                    same(actor, current);
                    return Flux.fromIterable(List.of("drawio", "mindmap")).concatMap(type -> Flux.fromIterable(List.of("GENERATE", "PATCH"))
                                    .concatMap(task -> actions.activeTask(entry(type, task), current).map(active -> new Task(type, task, entry(type, task), active.action().available() && active.action().enabledForUse(),
                                                    active.action().available() && active.action().enabledForUse() ? "" : "此动作尚未启用", Math.min(32768, properties.limits().maxOutputTokens()), Math.min(300, (int) properties.limits().maximumTimeout().toSeconds())))
                                            .onErrorResume(failure -> Mono.just(new Task(type, task, entry(type, task), false, "动作或模型执行配置未就绪", 0, 0)))))
                            .collectList();
                }))).onErrorResume(failure -> Mono.just(List.of(new Task("drawio", "GENERATE", entry("drawio", "GENERATE"), false, "当前账号缺少 AI 执行或读取资格", 0, 0),
                new Task("mindmap", "GENERATE", entry("mindmap", "GENERATE"), false, "当前账号缺少 AI 执行或读取资格", 0, 0))));
    }

    public Mono<Prepared> prepare(TrustedActor actor, Authentication auth, Prepare input) {
        if (!enabled()) {
            return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        }
        return contexts.prepare(auth, input.target().target(), CANVAS_ACTION, Duration.ofSeconds(input.timeoutSeconds()), input.budgetRef(), properties.releaseRef(),
                UUID.randomUUID().toString(), current -> {
                    same(actor, current);
                    return loadPreparation(actor, input, current)
                            .flatMap(material -> persistMaterial(actor, material)).flatMap(saved -> {
                                PreparedActionService.Intent intent = new PreparedActionService.Intent(entry(input.canvasType(), input.task()), saved.reference(), null, null,
                                        List.of(), Map.of(), input.instruction(), input.capability(), input.binding(), input.maxInputTokens(), input.maxOutputTokens());
                                return actions.prepare(intent, current).flatMap(preview -> {
                                    boolean complete = preview.materials().stream().anyMatch(item -> item.source().resource().equals(saved.reference())
                                            && item.includedCharacters() == saved.inputJson().length());
                                    if (!complete) {
                                        return Mono.error(new ArticleFailure(LIMIT_EXCEEDED));
                                    }
                                    Instant expiry = preview.expiresAt().isBefore(saved.deadline()) ? preview.expiresAt() : saved.deadline();
                                    Material prepared = new Material(saved.id(), saved.subjectId(), saved.subjectName(), saved.request(), saved.reference(),
                                            saved.basisSource(), saved.basisDigest(), saved.selectionDigest(), saved.inputJson(), saved.inputDigest(), saved.references(),
                                            saved.historyTurns(), saved.truncations(), saved.preparedExecutionId(), saved.releaseRef(), saved.deadline(), expiry, preview);
                                    return persistMaterial(actor, prepared).publishOn(Schedulers.boundedElastic()).map(this::view);
                                });
                            });
                });
    }

    private Mono<Material> loadPreparation(TrustedActor actor, Prepare input, ExecutionContext current) {
        return reactiveHistory.prepareMaterial(actor, input, facts -> composePreparation(actor, input, current, facts, ids.nextId()));
    }

    private Mono<Material> persistMaterial(TrustedActor actor, Material material) {
        return reactiveHistory.persistMaterial(actor, material);
    }

    public static void checkPreparationDraft(Prepare input, ArticleCanvas.Source source) {
        if (!input.canvasType().equals(source.canvasType())) throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
    }

    public static void checkPreparationThread(Prepare input, ArticleCanvasAiStore.Thread thread) {
        if (thread == null) {
            if (input.expectedThreadVersion() != 0 || input.parentTurnId() != null) throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
            return;
        }
        if (thread.version() != input.expectedThreadVersion() || !thread.canvasType().equals(input.canvasType())
                || !thread.canvasDraftId().equals(input.targetDraft().canvasDraftId())) throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
        if (thread.activeTurnId() != null) throw new ArticleFailure(CANVAS_AI_THREAD_BUSY);
    }

    public static void checkPreparationParent(Prepare input, Turn turn) {
        if (!turn.threadId().equals(input.threadId())) throw new ArticleFailure(NOT_FOUND);
    }

    public static boolean usesCandidateBasis(Prepare input) {
        return !"GENERATE".equals(input.task()) && "CANDIDATE".equals(input.basis().kind());
    }

    public static String preparationBasis(Prepare input, ArticleCanvas.Source draft, Candidate candidate) {
        if ("GENERATE".equals(input.task())) {
            if (!"EMPTY".equals(input.basis().kind()) || !"WHOLE".equals(input.selection().kind())) {
                throw new ArticleFailure(CANVAS_AI_INVALID_OUTPUT);
            }
            return "";
        }
        if (candidate != null) {
            if (!candidate.threadId().equals(input.threadId()) || !candidate.turnId().equals(input.parentTurnId())
                    || !candidate.sourceDigest().equals(input.basis().sourceDigest())) throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
            return candidate.source();
        }
        if (!"CURRENT_DRAFT".equals(input.basis().kind())) throw new ArticleFailure(CANVAS_AI_INVALID_OUTPUT);
        return draft.source();
    }

    public static void checkPreparationReference(ResourceVersionRef ref) {
        if (!"article".equals(ref.resourceType()) || ref.rangeRef() != null && ref.rangeRef().startsWith("canvas-material-")) {
            throw new IllegalArgumentException("unsupported canvas reference");
        }
    }

    public static String preparationHistoryStart(Prepare input) {
        if ("NONE".equals(input.history().mode())) {
            if (input.history().headTurnId() != null) throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
            return null;
        }
        if (input.threadId() == null || !Objects.equals(input.history().headTurnId(), input.parentTurnId())) {
            throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
        }
        return input.parentTurnId();
    }

    public static boolean includePreparationTurn(Turn turn) {
        return "SUCCEEDED".equals(turn.executionState()) && List.of("READY", "NEEDS_INPUT").contains(turn.candidateState());
    }

    public static Material composePreparation(TrustedActor actor, Prepare input, ExecutionContext current, PreparationInputs facts, String id) {
        String basis = facts.basis();
        JsonNode projection = "GENERATE".equals(input.task()) ? JSON.createObjectNode().put("kind", "EMPTY")
                : ArticleCanvasAiSource.projection(input.canvasType(), basis, input.selection());
        String basisDigest = ArticleCanvasAiSource.digest(basis);
        String selectionDigest = ArticleCanvasAiSource.digest(JSON.writeValueAsString(projection));
        ObjectNode payload = JSON.createObjectNode();
        payload.put("instruction", input.instruction());
        payload.put("task", input.task());
        payload.put("canvasType", input.canvasType());
        payload.put("basisDigest", basisDigest);
        payload.put("selectionDigest", selectionDigest);
        payload.set("structure", projection);

        var dependencies = new LinkedHashSet<>(facts.basisReferences());
        var retained = new ArrayList<>(facts.history().turns());
        var truncations = new ArrayList<>(facts.history().notes());
        ArrayNode history = payload.putArray("history");
        for (var prior : retained) {
            var item = history.addObject();
            item.put("turnId", prior.turn().id());
            item.put("instruction", prior.material().request().instruction());
            if (prior.turn().candidateId() != null) item.put("summary", prior.summary());
            else item.set("question", prior.turn().question());
        }
        if (facts.clarification() != null) {
            var previous = facts.clarification();
            var clarification = payload.putObject("clarification");
            clarification.put("originalInstruction", previous.material().request().instruction());
            clarification.set("question", previous.turn().question());
            clarification.put("answer", input.instruction());
            dependencies.addAll(previous.material().references());
        }
        ArrayNode references = payload.putArray("references");
        List<ResourceVersionRef> included = new ArrayList<>();
        for (var excerpt : facts.excerpts()) {
            var ref = excerpt.reference();
            if (excerpt.truncated()) {
                truncations.add("参考资料 " + ref.resourceId() + " 过长，本轮未发送");
                continue;
            }
            var item = references.addObject();
            item.put("title", excerpt.title());
            item.put("text", excerpt.text());
            item.set("reference", JSON.valueToTree(ref));
            included.add(ref);
        }
        long limit = Math.min(100000, input.maxInputTokens() * 2);
        while (JSON.writeValueAsString(payload).length() > limit && !references.isEmpty()) {
            references.remove(references.size() - 1);
            var removed = included.removeLast();
            truncations.add("超出输入预算，未发送参考资料 " + removed.resourceId());
        }
        while (JSON.writeValueAsString(payload).length() > limit && !history.isEmpty()) {
            history.remove(0);
            var removed = retained.removeFirst();
            truncations.add("超出输入预算，未发送历史轮次 " + removed.turn().id());
        }
        retained.forEach(turn -> dependencies.addAll(turn.material().references()));
        dependencies.addAll(included);
        if (dependencies.size() > 64) throw new ArticleFailure(LIMIT_EXCEEDED);
        payload.set("sourceDependencies", JSON.valueToTree(dependencies));
        String text = JSON.writeValueAsString(payload);
        if (text.length() > 100000) throw new ArticleFailure(LIMIT_EXCEEDED);
        String digest = ArticleCanvasAiSource.digest(text);
        var target = input.target();
        ResourceVersionRef reference = new ResourceVersionRef("article", target.articleId(), Long.toString(facts.baseRevision()),
                target.branch().draftId(), "canvas-material-" + id, digest, target.branch().draftId() == null ? null : target.branch().revisionNo());
        return new Material(id, subject(actor), current.authorization().principal().subjectName(), input, reference, basis, basisDigest,
                selectionDigest, text, digest, List.copyOf(dependencies), retained.stream().map(prior -> prior.turn().id()).toList(), List.copyOf(truncations),
                current.executionId(), current.releaseRef(), current.deadline(), current.deadline(), null);
    }

    private Prepared view(Material material) {
        PreparedActionService.Preview preview = material.preview();
        return new Prepared(preview.prepareId(), material.expiresAt(), preview.contentDigest(), material.basisDigest(), material.selectionDigest(),
                material.request().targetDraft().sourceDigest(), material.id(), JSON.readTree(material.inputJson()), material.historyTurns(), material.truncations(),
                preview.action().definitionRef(), schema(material.request().canvasType(), material.request().task()), preview.estimatedInputTokens(), preview.maximumFee());
    }

    public Mono<CommandReceipt<Operation>> submit(TrustedActor actor, Submit input, String key) {
        CommandMeta meta = meta(key);
        return Mono.fromCallable(() -> JSON.writeValueAsString(input)).subscribeOn(Schedulers.boundedElastic())
                .flatMap(encoded -> reactiveHistory.submit(actor, meta, input, encoded, enabled()));
    }

    public Mono<Operation> receipt(TrustedActor actor, Authentication auth, Query query) {
        var turn = reactiveHistory.turnForReceipt(actor, query);
        return turn.flatMap(value -> advance(actor, auth, query.target(), value, null));
    }

    public Mono<JsonNode> materials(TrustedActor actor, Query query) {
        return reactiveHistory.materials(actor, query);
    }

    public Mono<Page<ArticleCanvasAiStore.Thread>> threads(TrustedActor actor, Query query) {
        int size = limit(query.limit());
        var lookup = reactiveHistory.threads(actor, query, size + 1);
        return lookup.map(values -> {
            List<ArticleCanvasAiStore.Thread> page = values.stream().limit(size).toList();
            return new Page<>(page, values.size() > size ? ArticleCanvasAiStore.cursor(page.getLast().updatedAt(), page.getLast().id()) : null);
        });
    }

    public Mono<Page<Turn>> turns(TrustedActor actor, Query query) {
        int size = limit(query.limit());
        var lookup = reactiveHistory.turns(actor, query, size + 1);
        return lookup.map(values -> {
            List<Turn> page = values.stream().limit(size).toList();
            return new Page<>(page, values.size() > size ? ArticleCanvasAiStore.cursor(page.getLast().createdAt(), page.getLast().id()) : null);
        });
    }

    public Mono<JsonNode> selection(TrustedActor actor, Options input) {
        return reactiveHistory.selection(actor, input);
    }

    public Mono<ArticleAiContextAdapter.Excerpt> reference(TrustedActor actor, Authentication auth, Reference input) {
        return readable(actor, input.target()).then(Mono.defer(() -> contexts.prepare(auth, input.target().target(), CANVAS_RECOVERY, Duration.ofSeconds(30), null, properties.releaseRef(), UUID.randomUUID().toString(), current -> {
                    same(actor, current);
                    return texts.pin(new ResourceSelection("article", input.articleId(), Long.toString(input.revisionNo()), null, null, input.headingId(), null), current)
                            .flatMap(ref -> reactiveHistory.reference(actor, input.target(), ref));
                })));
    }

    public Mono<CommandReceipt<?>> adoptionReceipt(TrustedActor actor, AdoptionQuery query) {
        return reactiveHistory.adoptionReceipt(actor, query);
    }

    public Mono<CandidateView> candidate(TrustedActor actor, Query query) {
        return reactiveHistory.candidate(actor, query);
    }

    private Mono<Operation> advance(TrustedActor actor, Authentication auth, TargetRef target, Turn initial, Work lease) {
        var input = reactiveHistory.advanceMaterial(actor, target, initial.materialId());
        return input.flatMap(material -> {
            if (settled(initial)) {
                return contexts.prepare(auth, target.target(), CANVAS_READ, Duration.ofSeconds(30), material.request().budgetRef(), material.releaseRef(), aiKey(initial.operationKey()),
                        current -> {
                            same(actor, current);
                            return readOperation(actor, target, initial.id());
                        });
            }
            // 回执读取、首次受理与状态读取分别完成订阅边界，不能在只读快照内准备写入。
            return accepted(actor, auth, target, initial, material, lease)
                    .flatMap(accepted -> changeTurn(actor, target, initial.id(), lease, fresh -> {
                        if (fresh.invocationId() != null && !fresh.invocationId().equals(accepted.executionId())) {
                            throw new ArticleFailure(IDEMPOTENCY_CONFLICT);
                        }
                        return nextTurn(fresh, accepted.executionId(), "CANCEL_REQUESTED".equals(fresh.executionState()) ? "CANCEL_REQUESTED" : "QUEUED",
                                fresh.candidateState(), null, null, null, false, null);
                    })).map(Operation::turn)
                    .flatMap(associated -> {
                        Mono<?> cancellation = "CANCEL_REQUESTED".equals(associated.executionState())
                                ? contexts.prepare(auth, target.target(), CANVAS_CONTROL, Duration.ofSeconds(30), material.request().budgetRef(), material.releaseRef(), aiKey(initial.operationKey()),
                                current -> control.request(new ExecutionControlRequest(aiKey("cancel-id-" + associated.id()), associated.invocationId(), aiKey("cancel-" + associated.id()), ControlReceipt.Command.CANCEL), current))
                                : Mono.empty();
                        return cancellation.then(contexts.prepare(auth, target.target(), CANVAS_READ, Duration.ofSeconds(30), material.request().budgetRef(), material.releaseRef(),
                                aiKey(initial.operationKey()), current -> {
                                    same(actor, current);
                                    return control.status(associated.invocationId(), current).flatMap(invocation -> {
                                        if (invocation.state() == Invocation.State.SUCCEEDED) {
                                            return actions.result(associated.invocationId(), current).flatMap(result -> complete(actor, target, associated.id(), material, result, lease));
                                        }
                                        return changeTurn(actor, target, initial.id(), lease, fresh -> {
                                            String state = switch (invocation.state()) {
                                                case ACCEPTED, WAITING_APPROVAL -> "QUEUED";
                                                case TIMED_OUT, INTERRUPTED -> "FAILED";
                                                default -> invocation.state().name();
                                            };
                                            if (!invocation.state().terminal() && "CANCEL_REQUESTED".equals(fresh.executionState())) {
                                                state = "CANCEL_REQUESTED";
                                            }
                                            boolean terminal = invocation.state().terminal() && invocation.state() != Invocation.State.UNKNOWN;
                                            return nextTurn(fresh, associated.invocationId(), state, fresh.candidateState(), null, null,
                                                    invocation.error() == null ? null : invocation.error().code().toString(), terminal, null);
                                        });
                                    });
                                }));
                    }).switchIfEmpty(Mono.defer(() -> readOperation(actor, target, initial.id())));
        }).onErrorResume(failure -> changeTurn(actor, target, initial.id(), lease, fresh -> {
            String code = failure instanceof ArticleFailure known ? known.code().name()
                    : failure instanceof AccessDeniedException ? ACCESS_DENIED.name()
                    : failure instanceof AdmissionException rejected ? rejected.getResultCode().name() : "EXECUTION_PENDING";
            if (!settled(fresh) && (!"UNKNOWN".equals(fresh.executionState()) || !Objects.equals(code, fresh.failureCode()))) {
                log.warn("Canvas AI advance pending, turnId={}, invocationId={}, code={}, type={}", fresh.id(), fresh.invocationId(), code,
                        failure.getClass().getName(), SafeExceptionDiagnostics.forLogging(failure));
            }
            return nextTurn(fresh, fresh.invocationId(), "CANCEL_REQUESTED".equals(fresh.executionState()) ? "CANCEL_REQUESTED" : "UNKNOWN",
                    fresh.candidateState(), null, null, code, false, null);
        }));
    }

    private Mono<Operation> readOperation(TrustedActor actor, TargetRef target, String turnId) {
        return reactiveHistory.operation(actor, target, turnId);
    }

    private Mono<Operation> changeTurn(TrustedActor actor, TargetRef target, String turnId, Work lease, Function<Turn, TurnUpdate> change) {
        return reactiveHistory.changeTurn(actor, target, turnId, lease, change);
    }

    private Mono<AcceptedExecution> accepted(TrustedActor actor, Authentication auth, TargetRef target, Turn initial, Material material, Work lease) {
        if (initial.invocationId() != null) {
            return Mono.just(new AcceptedExecution(initial.invocationId(), AcceptedExecution.Kind.INVOCATION, initial.createdAt()));
        }
        return contexts.prepare(auth, target.target(), CANVAS_RECOVERY, Duration.ofSeconds(30), material.request().budgetRef(), material.releaseRef(), aiKey(initial.operationKey()),
                current -> {
                    same(actor, current);
                    return actions.receipt(material.preview().prepareId(), current);
                }).switchIfEmpty(Mono.defer(() -> changeTurn(actor, target, initial.id(), lease, fresh -> {
            if (!enabled() || "CANCEL_REQUESTED".equals(fresh.executionState()) || !material.deadline().isAfter(clock.instant())) {
                String end = "CANCEL_REQUESTED".equals(fresh.executionState()) ? "CANCELLED" : "EXPIRED";
                return nextTurn(fresh, null, end, "PENDING", null, null, end, true, null);
            }
            return new TurnUpdate(fresh, false);
        }).flatMap(decision -> !settled(decision.turn()) ? contexts.prepare(auth, target.target(), CANVAS_ACTION, Duration.ofSeconds(material.request().timeoutSeconds()),
                material.request().budgetRef(), material.releaseRef(), aiKey(initial.operationKey()), material.deadline(), prepared -> {
                    same(actor, prepared);
                    return actions.submitPreparedReactive(material.preview().prepareId(), prepared,
                            () -> texts.requireCanvasTarget(target, material.request().targetDraft(), initial.id(), lease, prepared));
                }) : Mono.empty())));
    }

    private Mono<Operation> complete(TrustedActor actor, TargetRef target, String turnId, Material material, PreparedActionService.Result result, Work lease) {
        if (result.status() == PreparedActionService.Status.PENDING) {
            return changeTurn(actor, target, turnId, lease, current -> nextTurn(current, current.invocationId(), "SUCCEEDED", "VALIDATING",
                    null, null, null, false, null));
        }
        // 原生转换与布局先在事务外完成，事务只登记唯一候选和轮次终态。
        return Mono.fromCallable(() -> resultUpdate(material, result)).subscribeOn(Schedulers.boundedElastic())
                .flatMap(change -> changeTurn(actor, target, turnId, lease, change));
    }

    private Function<Turn, TurnUpdate> resultUpdate(Material material, PreparedActionService.Result result) {
        String source = null;
        JsonNode output = null;
        String problem = null;
        boolean question = false;
        Validation validation = null;
        try {
            if (result.status() != PreparedActionService.Status.VALID || !(result.value() instanceof PreparedActionService.StructuredData data)
                    || !schema(material.request().canvasType(), material.request().task()).equals(result.schemaRef())
                    || !material.preview().action().definitionRef().equals(result.definitionRef())) {
                throw new ArticleFailure(CANVAS_AI_INVALID_OUTPUT);
            }
            output = data.data();
            question = ArticleCanvasAiSource.question(output);
            if (!question) {
                source = "PATCH".equals(material.request().task())
                        ? ArticleCanvasAiSource.patch(material.request().canvasType(), material.basisSource(), material.request().selection(), material.basisDigest(), material.selectionDigest(), output)
                        : ArticleCanvasAiSource.generate(material.request().canvasType(), output);
                ArticleCanvasSource.validate(new ArticleCanvas.Source(material.request().canvasType(), "AI 候选", source, ArticleCanvasAiSource.digest(source), 1));
            }
        } catch (RuntimeException invalid) {
            ArticleFailure failure = invalid instanceof ArticleFailure known ? known : null;
            problem = failure == null ? "CANVAS_AI_INVALID_OUTPUT" : failure.code().name();
            validation = new Validation(result.status() == PreparedActionService.Status.VALID ? "BUSINESS" : "STRUCTURE", "$.data",
                    failure != null && failure.documentIssue() != null ? failure.documentIssue().reason()
                            : failure != null ? failure.code().getDescription() : "结果结构或图关系无效，请调整要求后重新生成");
        }
        final String nativeSource = source;
        final JsonNode checkedOutput = output;
        final String error = problem;
        final boolean asks = question;
        final Validation details = validation;
        return current -> {
            if (settled(current)) return new TurnUpdate(current, false);
            if (!Objects.equals(current.invocationId(), result.invocationId())) {
                throw new ArticleFailure(IDEMPOTENCY_CONFLICT);
            }
            Candidate candidate = null;
            if (error == null && !asks) {
                ObjectNode diff = JSON.createObjectNode();
                diff.put("summary", checkedOutput.path("summary").asString());
                if ("PATCH".equals(material.request().task())) {
                    diff.set("operations", checkedOutput.path("data").path("operations"));
                }
                candidate = new Candidate(ids.nextId(), current.id(), current.threadId(), material.id(), result.resultDigest(), result.schemaRef().id(),
                        checkedOutput, nativeSource, ArticleCanvasAiSource.digest(nativeSource), diff, clock.instant().plus(Duration.ofDays(7)));
            }
            var revised = nextTurn(current, current.invocationId(), "SUCCEEDED", error != null ? "INVALID" : asks ? "NEEDS_INPUT" : "READY",
                    candidate == null ? null : candidate.id(), asks ? checkedOutput : null, error, true, details);
            return new TurnUpdate(revised.turn(), revised.finished(), candidate);
        };
    }

    private static TurnUpdate nextTurn(Turn current, String invocation, String state, String resultState, String candidateId,
                                       JsonNode question, String failure, boolean finished, Validation validation) {
        if (settled(current)) {
            return new TurnUpdate(current, false);
        }
        Turn next = new Turn(current.id(), current.threadId(), current.parentTurnId(), current.materialId(), current.operationKey(), current.requestDigest(),
                invocation == null ? current.invocationId() : invocation, state, resultState, candidateId == null ? current.candidateId() : candidateId,
                question == null ? current.question() : question, failure, current.version() + 1, current.createdAt(), validation == null ? current.validation() : validation);
        return new TurnUpdate(next, finished);
    }

    public Mono<CommandReceipt<Operation>> cancel(TrustedActor actor, Cancel input, String key) {
        CommandMeta meta = meta(key);
        return Mono.fromCallable(() -> DefaultCommandExecutor.digest(List.of(JSON.writeValueAsString(input))))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(digest -> reactiveHistory.cancel(actor, meta, input, digest));
    }

    public Mono<CommandReceipt<Adoption>> adopt(TrustedActor actor, Adopt input, String key) {
        CommandMeta meta = meta(key);
        return Mono.fromCallable(() -> DefaultCommandExecutor.digest(List.of(JSON.writeValueAsString(input))))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(digest -> reactiveHistory.adopt(actor, meta, input, digest));
    }

    public Mono<CommandReceipt<Adoption>> undo(TrustedActor actor, Undo input, String key) {
        CommandMeta meta = meta(key);
        return Mono.fromCallable(() -> DefaultCommandExecutor.digest(List.of(JSON.writeValueAsString(input))))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(digest -> reactiveHistory.undo(actor, meta, input, digest));
    }

    private static boolean settled(Turn turn) {
        return settled(turn.executionState(), turn.candidateState());
    }

    public static boolean settled(String executionState, String candidateState) {
        return List.of("SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED").contains(executionState) && !"VALIDATING".equals(candidateState);
    }

    private static String aiKey(String key) {
        return ArticleCanvasAiSource.digest("article-canvas-ai:" + key);
    }

    private Mono<Void> readable(TrustedActor actor, TargetRef target) {
        return reactiveHistory.requireRead(actor, target);
    }

    private static String subject(TrustedActor actor) {
        return actor.principal().subjectId();
    }

    private static CommandMeta meta(String key) {
        return new CommandMeta(key, UUID.randomUUID().toString());
    }

    private static void same(TrustedActor actor, ExecutionContext context) {
        if (!subject(actor).equals(context.authorization().principal().subjectId())) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
    }

    private static int limit(Integer requested) {
        return requested == null ? 20 : Math.max(1, Math.min(50, requested));
    }

    public static String entry(String type, String task) {
        return "canvas-" + type + ("PATCH".equals(task) ? "-patch" : "-generate");
    }

    public static DefinitionRef schema(String type, String task) {
        return new DefinitionRef("schema", "PATCH".equals(task) ? "article-canvas-patch" : "drawio".equals(type) ? "article-canvas-graph" : "article-canvas-tree", "1");
    }

    public static String emptyDraftSource(String type) {
        return "drawio".equals(type) ? "<mxGraphModel><root><mxCell id=\"0\"/><mxCell id=\"1\" parent=\"0\"/></root></mxGraphModel>"
                : "{\"nodeData\":{\"id\":\"root\",\"topic\":\"中心主题\",\"root\":true}}";
    }

    private void tick() {
        if (!historyAvailable()) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        var pending = reactiveHistory.pendingWork();
        pending.concatMap(work -> {
            var claim = reactiveHistory.claimWork(work);
            return claim.filter(Boolean::booleanValue).flatMap(claimed -> recover(work));
        }, 1).doFinally(signal -> running.set(false)).subscribe(ignored -> {
        }, failure -> running.set(false));
    }

    private Mono<Void> recover(Work work) {
        var input = reactiveHistory.workerInput(work);
        return input.flatMap(fixed -> {
            Turn turn = fixed.turn();
            Material material = fixed.material();
            Authentication auth = UsernamePasswordAuthenticationToken.authenticated(material.subjectName(), null, List.of());
            return contexts.prepare(auth, work.target().target(), turn.invocationId() == null || "CANCEL_REQUESTED".equals(turn.executionState()) ? CANVAS_RECOVERY : CANVAS_READ,
                            Duration.ofSeconds(25), material.request().budgetRef(), material.releaseRef(), aiKey(work.operationKey()), context -> {
                                if (!work.subjectId().equals(context.authorization().principal().subjectId())) {
                                    return Mono.error(new ArticleFailure(ACCESS_DENIED));
                                }
                        return reactiveHistory.workerActor(context);
                            }).flatMap(actor -> advance(actor, auth, work.target(), turn, work));
        }).timeout(Duration.ofSeconds(25)).onErrorResume(failure -> Mono.empty()).then(Mono.defer(() -> {
            return reactiveHistory.releaseWork(work);
        }));
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
