package com.arte.article.application;

import com.arte.ainew.api.entry.PreparedActionService;
import com.arte.ainew.api.execution.ExecutionControl;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.pojo.context.ResourceSelection;
import com.arte.ainew.pojo.execution.ControlReceipt;
import com.arte.ainew.pojo.execution.ExecutionControlRequest;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleCanvasAi;
import com.arte.article.contract.ArticleCanvasAi.*;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting;
import com.arte.article.infrastructure.ArticleCanvasAiStore;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Candidate;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Material;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Work;
import com.arte.article.infrastructure.ArticleCanvasAiStore.WorkerInput;
import com.arte.article.infrastructure.ArticleCanvasStore;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.diagnostics.SafeExceptionDiagnostics;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.platform.JdbcTransactionRunner;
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
import java.util.function.Supplier;

import static com.arte.article.application.ArticleAiExecutionContext.Operation.*;
import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;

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
    private final ArticleCanvasAiStore records;
    private final ArticleCanvasService canvases;
    private final ArticleWritingService writing;
    private final ArticleAiContextAdapter texts;
    private final ArticleOrganizationCommands commands;
    private final JdbcTransactionRunner tx;
    private final ArticleAiExecutionContext contexts;
    private final PreparedActionService actions;
    private final ExecutionControl control;
    private final NewAiProperties properties;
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
        return reactiveHistory == null ? records.available() : reactiveHistory.available();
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

    public ArticleCanvasAiService(ArticleCanvasAiStore records, ArticleCanvasService canvases, ArticleWritingService writing,
                                  ArticleAiContextAdapter texts, ArticleOrganizationCommands commands, JdbcTransactionRunner tx,
                                  ArticleAiExecutionContext contexts, PreparedActionService actions, ExecutionControl control,
                                  NewAiProperties properties, Clock clock, boolean enabled) {
        this(records, canvases, writing, texts, commands, tx, contexts, actions, control, properties, clock, enabled, canvases.enabled(), commands::id, null);
    }

    public ArticleCanvasAiService(ReactiveHistory history, ArticleAiContextAdapter texts, ArticleAiExecutionContext contexts,
                                  PreparedActionService actions, ExecutionControl control, NewAiProperties properties, Clock clock,
                                  PlatformIdGenerator ids, boolean enabled, boolean canvasEnabled) {
        this(null, null, null, texts, null, null, contexts, actions, control, properties, clock, enabled, canvasEnabled, ids, Objects.requireNonNull(history));
    }

    private ArticleCanvasAiService(ArticleCanvasAiStore records, ArticleCanvasService canvases, ArticleWritingService writing,
                                   ArticleAiContextAdapter texts, ArticleOrganizationCommands commands, JdbcTransactionRunner tx,
                                   ArticleAiExecutionContext contexts, PreparedActionService actions, ExecutionControl control,
                                   NewAiProperties properties, Clock clock, boolean enabled, boolean canvasEnabled,
                                   PlatformIdGenerator ids, ReactiveHistory history) {
        this.records = records;
        this.canvases = canvases;
        this.writing = writing;
        this.texts = texts;
        this.commands = commands;
        this.tx = tx;
        this.contexts = contexts;
        this.actions = actions;
        this.control = control;
        this.properties = properties;
        this.clock = clock;
        this.ids = ids;
        this.reactiveHistory = history;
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
        if (reactiveHistory == null) return database(() -> tx.readOnly(() -> material(actor, input, current)));
        return reactiveHistory.prepareMaterial(actor, input, facts -> composePreparation(actor, input, current, facts, ids.nextId()));
    }

    private Mono<Material> persistMaterial(TrustedActor actor, Material material) {
        if (reactiveHistory != null) return reactiveHistory.persistMaterial(actor, material);
        return database(() -> tx.required(() -> {
            if (material.preview() == null) records.insertMaterial(material);
            else records.prepared(material);
            return material;
        }));
    }

    private Material material(TrustedActor actor, Prepare input, ExecutionContext current) {
        var target = input.target();
        requireEdit(actor, target);
        var draft = draft(actor, target, input.targetDraft());
        checkPreparationDraft(input, draft.source());
        var thread = input.threadId() == null ? null : thread(actor, target, input.threadId(), false);
        checkPreparationThread(input, thread);
        Turn parent = input.parentTurnId() == null ? null : turn(actor, target, input.parentTurnId(), false);
        if (parent != null) checkPreparationParent(input, parent);

        Candidate candidate = usesCandidateBasis(input) ? candidate(actor, target, input.basis().candidateId()) : null;
        String basis = preparationBasis(input, draft.source(), candidate);
        var basisReferences = candidate == null ? List.<ResourceVersionRef>of() : material(actor, target, candidate.materialId()).references();
        var history = preparationHistory(actor, input);
        var clarification = parent != null && "NEEDS_INPUT".equals(parent.candidateState())
                ? new PreparationTurn(parent, material(actor, target, parent.materialId()), null) : null;
        var excerpts = input.references().stream().map(ref -> {
            checkPreparationReference(ref);
            return preview(actor, target.scope(), ref);
        }).toList();
        long revision = target.branch().draftId() == null ? target.branch().revisionNo()
                : writing.draftInCurrentTransaction(actor, target.target(), target.branch().draftId()).draft().baseRevision();
        var inputs = new PreparationInputs(basis, basisReferences, history, clarification, excerpts, revision);
        var composed = composePreparation(actor, input, current, inputs, ids.nextId());
        composed.references().stream().filter(ref -> !input.references().contains(ref)).forEach(ref -> preview(actor, target.scope(), ref));
        return composed;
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

    private PreparationHistory preparationHistory(TrustedActor actor, Prepare input) {
        String id = preparationHistoryStart(input);
        List<PreparationTurn> turns = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        while (id != null && visited.size() < 100 && turns.size() < input.history().maxTurns()) {
            if (!visited.add(id)) throw new ArticleFailure(CANVAS_AI_INVALID_OUTPUT);
            var turn = turn(actor, input.target(), id, false);
            checkPreparationParent(input, turn);
            if (includePreparationTurn(turn)) {
                var prior = material(actor, input.target(), turn.materialId());
                String summary = turn.candidateId() == null ? null : records.candidate(input.target(), subject(actor), turn.candidateId())
                        .orElseThrow(() -> new ArticleFailure(NOT_FOUND)).result().path("summary").asString();
                turns.add(new PreparationTurn(turn, prior, summary));
            } else {
                notes.add("未发送未完成或失败轮次 " + turn.id());
            }
            id = turn.parentTurnId();
        }
        if (id != null) notes.add("较早历史未发送");
        return new PreparationHistory(turns.reversed(), notes);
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
        if (reactiveHistory != null) {
            CommandMeta meta = meta(key);
            return database(() -> JSON.writeValueAsString(input)).flatMap(encoded -> reactiveHistory.submit(actor, meta, input, encoded, enabled()));
        }
        return database(() -> commands.execute(actor, input.target().scope(), meta(key), SUBMIT_COMMAND, OPERATION_SCHEMA, Operation.class,
                List.of(JSON.writeValueAsString(input)), editGates(input.target()), prior -> requireRead(actor, prior.target()), operation -> {
                    Material material = records.prepared(input.target(), subject(actor), input.prepareId()).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    if (!enabled()) {
                        throw new ArticleFailure(CAPABILITY_NOT_READY);
                    }
                    if (records.materialTurn(input.target(), subject(actor), material.id()).isPresent()) {
                        throw new ArticleFailure(IDEMPOTENCY_CONFLICT);
                    }
                    if (!input.target().equals(material.request().target())) {
                        throw new ArticleFailure(NOT_FOUND);
                    }
                    if (!material.expiresAt().isAfter(clock.instant()) || !material.preview().contentDigest().equals(input.contentDigest())
                            || input.expectedThreadVersion() != material.request().expectedThreadVersion()) {
                        throw new ArticleFailure(AI_OPERATION_EXPIRED);
                    }
                    draft(actor, input.target(), material.request().targetDraft());
                    Prepare request = material.request();
                    String threadId = request.threadId() == null ? ids.nextId() : request.threadId();
                    ArticleCanvasAiStore.Thread thread = request.threadId() == null
                            ? new ArticleCanvasAiStore.Thread(threadId, input.target(), subject(actor), request.canvasType(), request.targetDraft().canvasDraftId(), 0, null, null, clock.instant())
                            : thread(actor, input.target(), threadId, true);
                    if (thread.version() != input.expectedThreadVersion()) {
                        throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                    }
                    if (thread.activeTurnId() != null) {
                        throw new ArticleFailure(CANVAS_AI_THREAD_BUSY);
                    }
                    Turn turn = new Turn(operation, threadId, request.parentTurnId(), material.id(), key, ArticleCanvasAiSource.digest(JSON.writeValueAsString(input)),
                            null, "SUBMITTING", "PENDING", null, null, null, 1, clock.instant());
                    if (request.threadId() == null) {
                        records.insertThread(thread);
                    }
                    ArticleCanvasAiStore.Thread next = new ArticleCanvasAiStore.Thread(thread.id(), thread.target(), thread.subjectId(), thread.canvasType(), thread.canvasDraftId(),
                            thread.version() + 1, turn.id(), turn.id(), clock.instant());
                    if (!records.updateThread(next, thread.version())) {
                        throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                    }
                    records.insertTurn(input.target(), subject(actor), turn);
                    commands.changed(actor, input.target().scope(), SUBMIT_COMMAND, operation, turn.id(), next.version());
                    return new Result<>(new Operation(input.target(), threadId, next.version(), turn), next.version());
                }));
    }

    public Mono<Operation> receipt(TrustedActor actor, Authentication auth, Query query) {
        var turn = reactiveHistory == null ? database(() -> {
            requireRead(actor, query.target());
            return records.operation(query.target(), subject(actor), query.operationKey()).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        }) : reactiveHistory.turnForReceipt(actor, query);
        return turn.flatMap(value -> advance(actor, auth, query.target(), value, null));
    }

    public Mono<JsonNode> materials(TrustedActor actor, Query query) {
        if (reactiveHistory != null) return reactiveHistory.materials(actor, query);
        return database(() -> {
            requireRead(actor, query.target());
            Material material = material(actor, query.target(), query.materialSnapshotId());
            material.references().forEach(ref -> preview(actor, query.target().scope(), ref));
            return JSON.readTree(material.inputJson());
        });
    }

    public Mono<Page<ArticleCanvasAiStore.Thread>> threads(TrustedActor actor, Query query) {
        int size = limit(query.limit());
        var lookup = reactiveHistory == null ? database(() -> {
            requireRead(actor, query.target());
            return records.threads(query.target(), subject(actor), query.cursor(), size + 1);
        }) : reactiveHistory.threads(actor, query, size + 1);
        return lookup.map(values -> {
            List<ArticleCanvasAiStore.Thread> page = values.stream().limit(size).toList();
            return new Page<>(page, values.size() > size ? ArticleCanvasAiStore.cursor(page.getLast().updatedAt(), page.getLast().id()) : null);
        });
    }

    public Mono<Page<Turn>> turns(TrustedActor actor, Query query) {
        int size = limit(query.limit());
        var lookup = reactiveHistory == null ? database(() -> {
            requireRead(actor, query.target());
            thread(actor, query.target(), query.threadId(), false);
            return records.turns(query.target(), subject(actor), query.threadId(), query.cursor(), size + 1);
        }) : reactiveHistory.turns(actor, query, size + 1);
        return lookup.map(values -> {
            List<Turn> page = values.stream().limit(size).toList();
            return new Page<>(page, values.size() > size ? ArticleCanvasAiStore.cursor(page.getLast().createdAt(), page.getLast().id()) : null);
        });
    }

    public Mono<JsonNode> selection(TrustedActor actor, Options input) {
        if (reactiveHistory != null) return reactiveHistory.selection(actor, input);
        return database(() -> {
            requireRead(actor, input.target());
            ArticleCanvasStore.Draft draft = draft(actor, input.target(), input.targetDraft());
            String source = input.candidateId() == null ? draft.source().source() : candidate(actor, input.target(), input.candidateId()).source();
            return ArticleCanvasAiSource.options(draft.source().canvasType(), source);
        });
    }

    public Mono<ArticleAiContextAdapter.Excerpt> reference(TrustedActor actor, Authentication auth, Reference input) {
        return readable(actor, input.target()).then(Mono.defer(() -> contexts.prepare(auth, input.target().target(), CANVAS_RECOVERY, Duration.ofSeconds(30), null, properties.releaseRef(), UUID.randomUUID().toString(), current -> {
                    same(actor, current);
                    return texts.pin(new ResourceSelection("article", input.articleId(), Long.toString(input.revisionNo()), null, null, input.headingId(), null), current)
                            .flatMap(ref -> reactiveHistory == null ? database(() -> preview(actor, input.target().scope(), ref))
                                    : reactiveHistory.reference(actor, input.target(), ref));
                })));
    }

    public Mono<CommandReceipt<?>> adoptionReceipt(TrustedActor actor, AdoptionQuery query) {
        if (reactiveHistory != null) return reactiveHistory.adoptionReceipt(actor, query);
        return database(() -> {
            requireRead(actor, query.target());
            if (!List.of("adopt", "undo").contains(query.command())) {
                throw new IllegalArgumentException("invalid command");
            }
            CommandReceipt<?> result = commands.receipt(actor, query.target().scope(), "article:canvas-ai:" + query.command(), query.operationKey());
            if (!(result.value() instanceof Adoption adoption)) {
                throw new ArticleFailure(NOT_FOUND);
            }
            ArticleCanvasAiStore.Adoption stored = records.adoption(query.target(), subject(actor), adoption.adoptionId(), false)
                    .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            thread(actor, query.target(), stored.threadId(), false);
            return result;
        });
    }

    public Mono<CandidateView> candidate(TrustedActor actor, Query query) {
        if (reactiveHistory != null) return reactiveHistory.candidate(actor, query);
        return database(() -> {
            requireRead(actor, query.target());
            Candidate candidate = candidate(actor, query.target(), query.candidateId());
            Material material = material(actor, query.target(), candidate.materialId());
            material.references().forEach(ref -> preview(actor, query.target().scope(), ref));
            boolean stale;
            try {
                draft(actor, query.target(), material.request().targetDraft());
                stale = false;
            } catch (ArticleFailure failure) {
                stale = true;
            }
            return new CandidateView(candidate, stale, material.request().targetDraft());
        });
    }

    private Mono<Operation> advance(TrustedActor actor, Authentication auth, TargetRef target, Turn initial, Work lease) {
        var input = reactiveHistory == null ? database(() -> {
            requireRead(actor, target);
            return material(actor, target, initial.materialId());
        }) : reactiveHistory.advanceMaterial(actor, target, initial.materialId());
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
        return reactiveHistory == null ? database(() -> operation(actor, target, turnId)) : reactiveHistory.operation(actor, target, turnId);
    }

    private Mono<Operation> changeTurn(TrustedActor actor, TargetRef target, String turnId, Work lease, Function<Turn, TurnUpdate> change) {
        if (reactiveHistory != null) return reactiveHistory.changeTurn(actor, target, turnId, lease, change);
        return database(() -> commands.guarded(actor, readGates(target), () -> {
            checkLease(lease);
            Turn current = turn(actor, target, turnId, true);
            saveTurn(actor, target, current, change.apply(current));
            return operation(actor, target, turnId);
        }));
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
                    if (reactiveHistory != null || texts.hasReactiveSources()) {
                        return actions.submitPreparedReactive(material.preview().prepareId(), prepared,
                                () -> texts.requireCanvasTarget(target, material.request().targetDraft(), initial.id(), lease, prepared));
                    }
                    return actions.submitPrepared(material.preview().prepareId(), prepared, () -> commands.guarded(actor, editGates(target), () -> {
                        checkLease(lease);
                        Turn now = turn(actor, target, initial.id(), true);
                        if ("CANCEL_REQUESTED".equals(now.executionState()) || settled(now)) {
                            throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                        }
                        draft(actor, target, material.request().targetDraft());
                        return null;
                    }));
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

    private void update(TrustedActor actor, TargetRef target, Turn current, String invocation, String state, String resultState,
                        String candidateId, JsonNode question, String failure, boolean finished) {
        saveTurn(actor, target, current, nextTurn(current, invocation, state, resultState, candidateId, question, failure, finished, null));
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

    private void saveTurn(TrustedActor actor, TargetRef target, Turn current, TurnUpdate change) {
        if (change.turn() == current) return;
        if (change.candidate() != null) records.insertCandidate(target, subject(actor), change.candidate());
        records.updateTurn(target, subject(actor), change.turn());
        if (change.finished()) {
            ArticleCanvasAiStore.Thread thread = thread(actor, target, current.threadId(), true);
            if (current.id().equals(thread.activeTurnId())) {
                if (!records.updateThread(new ArticleCanvasAiStore.Thread(thread.id(), thread.target(), thread.subjectId(), thread.canvasType(), thread.canvasDraftId(),
                        thread.version() + 1, thread.headTurnId(), null, clock.instant()), thread.version())) {
                    throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                }
            }
        }
    }

    private Operation operation(TrustedActor actor, TargetRef target, String turnId) {
        Turn turn = turn(actor, target, turnId, false);
        ArticleCanvasAiStore.Thread thread = thread(actor, target, turn.threadId(), false);
        return new Operation(target, thread.id(), thread.version(), turn);
    }

    public Mono<CommandReceipt<Operation>> cancel(TrustedActor actor, Cancel input, String key) {
        if (reactiveHistory != null) {
            CommandMeta meta = meta(key);
            return database(() -> DefaultCommandExecutor.digest(List.of(JSON.writeValueAsString(input))))
                    .flatMap(digest -> reactiveHistory.cancel(actor, meta, input, digest));
        }
        return database(() -> commands.execute(actor, input.target().scope(), meta(key), CANCEL_COMMAND, OPERATION_SCHEMA, Operation.class,
                List.of(JSON.writeValueAsString(input)), readGates(input.target()), prior -> requireRead(actor, input.target()), operation -> {
                    Turn turn = turn(actor, input.target(), input.turnId(), true);
                    ArticleCanvasAiStore.Thread thread = thread(actor, input.target(), turn.threadId(), true);
                    if (thread.version() != input.expectedThreadVersion()) {
                        throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                    }
                    if (!settled(turn)) {
                        update(actor, input.target(), turn, turn.invocationId(), "CANCEL_REQUESTED", turn.candidateState(), null, null, null, false);
                    }
                    return new Result<>(operation(actor, input.target(), turn.id()), thread.version());
                }));
    }

    public Mono<CommandReceipt<Adoption>> adopt(TrustedActor actor, Adopt input, String key) {
        if (reactiveHistory != null) {
            CommandMeta meta = meta(key);
            return database(() -> DefaultCommandExecutor.digest(List.of(JSON.writeValueAsString(input))))
                    .flatMap(digest -> reactiveHistory.adopt(actor, meta, input, digest));
        }
        return database(() -> commands.execute(actor, input.target().scope(), meta(key), ADOPT_COMMAND, ADOPTION_SCHEMA, Adoption.class,
                List.of(JSON.writeValueAsString(input)), editGates(input.target()), prior -> requireRead(actor, input.target()), operation -> {
                    Candidate candidate = candidate(actor, input.target(), input.candidateId());
                    if (!candidate.resultDigest().equals(input.resultDigest()) || !candidate.sourceDigest().equals(input.candidateSourceDigest())) {
                        throw new ArticleFailure(CANVAS_AI_INVALID_OUTPUT);
                    }
                    Material material = material(actor, input.target(), candidate.materialId());
                    material.references().forEach(ref -> preview(actor, input.target().scope(), ref));
                    ArticleCanvasAiStore.Thread thread = thread(actor, input.target(), candidate.threadId(), true);
                    if (thread.version() != input.expectedThreadVersion()) {
                        throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                    }
                    String before;
                    String instance;
                    ArticleCanvas.DraftReceipt receipt;
                    DraftRef adoptedTarget;
                    ArticleCanvas.Source source = new ArticleCanvas.Source(material.request().canvasType(), "AI 画布", candidate.source(), candidate.sourceDigest(), 1);
                    if ("APPLY_DRAFT".equals(input.destination())) {
                        if (!input.targetDraft().equals(material.request().targetDraft())) {
                            throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                        }
                        ArticleCanvasStore.Draft current;
                        try {
                            current = draft(actor, input.target(), input.targetDraft());
                        } catch (ArticleFailure changed) {
                            throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                        }
                        before = current.source().source();
                        instance = current.instance();
                        adoptedTarget = input.targetDraft();
                        source = new ArticleCanvas.Source(source.canvasType(), current.source().title(), source.source(), source.sourceDigest(), Math.min(current.source().coverPage(), ArticleCanvasSource.validate(source).size()));
                        receipt = canvases.replaceAiDraft(actor, input.target().target(), input.target().branch(), adoptedTarget.canvasDraftId(), adoptedTarget.canvasDraftVersion(),
                                adoptedTarget.sourceDigest(), instance, adoptedTarget.targetNode(), source);
                    } else if ("NEW_DRAFT".equals(input.destination())) {
                        if ("REPLACE".equals(input.targetDraft().targetNode().kind())) {
                            throw new ArticleFailure(CANVAS_TARGET_MISSING);
                        }
                        before = emptyDraftSource(source.canvasType());
                        instance = ids.nextId();
                        receipt = canvases.saveDraft(actor, meta(aiKey("new-" + operation)), new ArticleCanvas.SaveDraft(input.target().scope(), input.target().articleId(), input.target().branch(),
                                input.targetDraft().targetNode(), instance, null, 0, source)).value();
                        adoptedTarget = new DraftRef(receipt.canvasDraftId(), 0, instance, ArticleCanvasAiSource.digest(before), input.targetDraft().targetNode());
                    } else {
                        throw new IllegalArgumentException("unsupported canvas adoption destination");
                    }
                    ArticleCanvasAiStore.Adoption adoption = new ArticleCanvasAiStore.Adoption(operation, candidate.id(), thread.id(), receipt.canvasDraftId(), instance, adoptedTarget,
                            before, ArticleCanvasAiSource.digest(before), receipt.sourceDigest(), receipt.canvasDraftVersion(), "APPLIED", clock.instant());
                    records.insertAdoption(input.target(), subject(actor), adoption);
                    long version = advanceThread(thread);
                    commands.changed(actor, input.target().scope(), ADOPT_COMMAND, operation, receipt.canvasDraftId(), receipt.canvasDraftVersion());
                    return new Result<>(new Adoption(operation, version, receipt.canvasDraftId(), receipt.canvasDraftVersion(), receipt.sourceDigest(), source.source(), instance, true), version);
                }));
    }

    public Mono<CommandReceipt<Adoption>> undo(TrustedActor actor, Undo input, String key) {
        if (reactiveHistory != null) {
            CommandMeta meta = meta(key);
            return database(() -> DefaultCommandExecutor.digest(List.of(JSON.writeValueAsString(input))))
                    .flatMap(digest -> reactiveHistory.undo(actor, meta, input, digest));
        }
        return database(() -> commands.execute(actor, input.target().scope(), meta(key), UNDO_COMMAND, ADOPTION_SCHEMA, Adoption.class,
                List.of(JSON.writeValueAsString(input)), editGates(input.target()), prior -> requireRead(actor, input.target()), operation -> {
                    ArticleCanvasAiStore.Adoption old = records.adoption(input.target(), subject(actor), input.adoptionId(), true).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    if (!"APPLIED".equals(old.state()) || !old.editorInstance().equals(input.editorInstance()) || old.afterVersion() != input.expectedDraftVersion()
                            || !old.afterDigest().equals(input.expectedSourceDigest())) {
                        throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                    }
                    ArticleCanvasAiStore.Thread thread = thread(actor, input.target(), old.threadId(), true);
                    ArticleCanvasStore.Draft currentDraft = canvases.requireAiDraft(actor, input.target().target(), input.target().branch(), old.canvasDraftId(),
                            old.afterVersion(), old.afterDigest(), old.editorInstance(), old.targetDraft().targetNode());
                    ArticleCanvas.Source source = new ArticleCanvas.Source(thread.canvasType(), currentDraft.source().title(), old.beforeSource(), old.beforeDigest(),
                            Math.min(currentDraft.source().coverPage(), ArticleCanvasSource.validate(new ArticleCanvas.Source(thread.canvasType(), currentDraft.source().title(), old.beforeSource(), old.beforeDigest(), 1)).size()));
                    ArticleCanvas.DraftReceipt receipt;
                    try {
                        receipt = canvases.replaceAiDraft(actor, input.target().target(), input.target().branch(), old.canvasDraftId(), old.afterVersion(), old.afterDigest(),
                                old.editorInstance(), old.targetDraft().targetNode(), source);
                    } catch (ArticleFailure failure) {
                        throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                    }
                    records.updateAdoption(input.target(), subject(actor), new ArticleCanvasAiStore.Adoption(old.id(), old.candidateId(), old.threadId(), old.canvasDraftId(), old.editorInstance(), old.targetDraft(),
                            old.beforeSource(), old.beforeDigest(), old.afterDigest(), old.afterVersion(), "UNDONE", old.createdAt()));
                    long version = advanceThread(thread);
                    commands.changed(actor, input.target().scope(), UNDO_COMMAND, operation, old.canvasDraftId(), receipt.canvasDraftVersion());
                    return new Result<>(new Adoption(old.id(), version, receipt.canvasDraftId(), receipt.canvasDraftVersion(), receipt.sourceDigest(), source.source(), old.editorInstance(), false), version);
                }));
    }

    private long advanceThread(ArticleCanvasAiStore.Thread thread) {
        if (!records.updateThread(new ArticleCanvasAiStore.Thread(thread.id(), thread.target(), thread.subjectId(), thread.canvasType(), thread.canvasDraftId(),
                thread.version() + 1, thread.headTurnId(), thread.activeTurnId(), clock.instant()), thread.version())) {
            throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
        }
        return thread.version() + 1;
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

    private void checkLease(Work lease) {
        if (lease != null && !records.leaseCurrent(lease)) {
            throw new ArticleFailure(OPERATION_PENDING);
        }
    }

    private <T> Mono<T> database(Supplier<T> work) {
        return Mono.fromCallable(work::get).subscribeOn(Schedulers.boundedElastic());
    }

    private void requireRead(TrustedActor actor, TargetRef target) {
        article(actor, target);
    }

    private Mono<Void> readable(TrustedActor actor, TargetRef target) {
        if (reactiveHistory != null) return reactiveHistory.requireRead(actor, target);
        return Mono.fromRunnable(() -> requireRead(actor, target)).subscribeOn(Schedulers.boundedElastic()).then();
    }

    private void requireEdit(TrustedActor actor, TargetRef target) {
        if (!article(actor, target).editable()) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
    }

    private ArticleWriting.Detail article(TrustedActor actor, TargetRef target) {
        return tx.isTransactionActive() ? writing.getInCurrentTransaction(actor, target.target()) : writing.get(actor, target.target());
    }

    private ArticleAiContextAdapter.Excerpt preview(TrustedActor actor, Scope scope, ResourceVersionRef reference) {
        return tx.isTransactionActive() ? texts.previewInCurrentTransaction(actor, scope, reference) : texts.preview(actor, scope, reference);
    }

    private ArticleCanvasStore.Draft draft(TrustedActor actor, TargetRef target, DraftRef draft) {
        return canvases.requireAiDraft(actor, target.target(), target.branch(), draft.canvasDraftId(), draft.canvasDraftVersion(), draft.sourceDigest(), draft.editorInstance(), draft.targetNode());
    }

    private ArticleCanvasAiStore.Thread thread(TrustedActor actor, TargetRef target, String id, boolean lock) {
        ArticleCanvasAiStore.Thread thread = records.thread(target, subject(actor), id, lock).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        if (!Objects.equals(thread.target().branch().draftId(), target.branch().draftId())) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return thread;
    }

    private Material material(TrustedActor actor, TargetRef target, String id) {
        Material material = records.material(target, subject(actor), id).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        if (!Objects.equals(material.request().target().branch().draftId(), target.branch().draftId())) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return material;
    }

    private Turn turn(TrustedActor actor, TargetRef target, String id, boolean lock) {
        return records.turn(target, subject(actor), id, lock).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private Candidate candidate(TrustedActor actor, TargetRef target, String id) {
        Candidate value = records.candidate(target, subject(actor), id).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        if (!value.expiresAt().isAfter(clock.instant())) {
            throw new ArticleFailure(CANVAS_AI_CANDIDATE_EXPIRED);
        }
        thread(actor, target, value.threadId(), false);
        return value;
    }

    private static List<AccessRequest> editGates(TargetRef target) {
        return List.of(request(target.scope(), ArticleCollaborationService.ref(target.target()), ARTICLE_EDIT));
    }

    private static List<AccessRequest> readGates(TargetRef target) {
        return List.of(request(target.scope(), ArticleCollaborationService.ref(target.target()), ARTICLE_READ));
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
        var pending = reactiveHistory == null ? database(records::pending).flatMapMany(Flux::fromIterable) : reactiveHistory.pendingWork();
        pending.concatMap(work -> {
            var claim = reactiveHistory == null ? database(() -> records.claim(work)) : reactiveHistory.claimWork(work);
            return claim.filter(Boolean::booleanValue).flatMap(claimed -> recover(work));
        }, 1).doFinally(signal -> running.set(false)).subscribe(ignored -> {
        }, failure -> running.set(false));
    }

    private Mono<Void> recover(Work work) {
        var input = reactiveHistory == null ? database(() -> {
            Turn turn = records.operation(work.target(), work.subjectId(), work.operationKey()).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            Material material = records.material(work.target(), work.subjectId(), turn.materialId()).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            return new WorkerInput(turn, material);
        }) : reactiveHistory.workerInput(work);
        return input.flatMap(fixed -> {
            Turn turn = fixed.turn();
            Material material = fixed.material();
            Authentication auth = UsernamePasswordAuthenticationToken.authenticated(material.subjectName(), null, List.of());
            return contexts.prepare(auth, work.target().target(), turn.invocationId() == null || "CANCEL_REQUESTED".equals(turn.executionState()) ? CANVAS_RECOVERY : CANVAS_READ,
                            Duration.ofSeconds(25), material.request().budgetRef(), material.releaseRef(), aiKey(work.operationKey()), context -> {
                                if (!work.subjectId().equals(context.authorization().principal().subjectId())) {
                                    return Mono.error(new ArticleFailure(ACCESS_DENIED));
                                }
                                return reactiveHistory == null ? database(() -> texts.actor(context)) : reactiveHistory.workerActor(context);
                            }).flatMap(actor -> advance(actor, auth, work.target(), turn, work));
        }).timeout(Duration.ofSeconds(25)).onErrorResume(failure -> Mono.empty()).then(Mono.defer(() -> {
            if (reactiveHistory != null) return reactiveHistory.releaseWork(work);
            return Mono.fromRunnable(() -> records.release(work)).subscribeOn(Schedulers.boundedElastic()).then();
        }));
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
