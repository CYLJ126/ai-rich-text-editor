package com.arte.article.transport;

import com.arte.ainew.api.control.SkillRegistry;
import com.arte.ainew.api.orchestrator.AgentRuntime;
import com.arte.ainew.api.orchestrator.WorkflowRuntime;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.automation.Automation;
import com.arte.ainew.pojo.automation.WritingSkill;
import com.arte.ainew.pojo.budget.Money;
import com.arte.article.application.ArticleAiExecutionContext;
import com.arte.article.application.ArticleAiExecutionContext.Operation;
import com.arte.article.application.ArticleAutomationDrafts;
import com.arte.article.application.ArticleWritingService;
import com.arte.article.contract.ArticleAi.Reference;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 提供写作 Skill 和文章自动化任务接口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 18:20 ✾
 */
@RestController
@RequestMapping(HTTP_PREFIX + "/automation")
@PreAuthorize("isAuthenticated()")
public class ArticleAutomationController {

    private static final JsonMapper SKILL_IMPORT = JsonMapper.builder().build();
    private static final Set<String> SKILL_FIELDS = Set.of("skillId", "expectedVersion", "name", "purpose", "instructions",
            "examples", "resources", "action", "capability", "binding", "trialExpectation");
    private final WorkflowRuntime workflow;
    private final ObjectProvider<AgentRuntime> agents;
    private final SkillRegistry skills;
    private final ArticleWritingService writing;
    private final ArticleWritingQueries queries;
    private final ArticleAiExecutionContext contexts;
    private final ArticleActorResolver actors;
    private final Scheduler scheduler;
    private final ArticleAutomationDrafts drafts;
    private final String releaseRef;

    public ArticleAutomationController(ArticleWritingQueries queries, WorkflowRuntime workflow,
                                       ObjectProvider<AgentRuntime> agents, SkillRegistry skills,
                                       ArticleAiExecutionContext contexts, ArticleActorResolver actors, Scheduler scheduler,
                                       ArticleAutomationDrafts drafts, String releaseRef) {
        this(workflow, agents, skills, null, contexts, actors, scheduler, drafts, releaseRef,
                java.util.Objects.requireNonNull(queries));
    }

    public ArticleAutomationController(WorkflowRuntime workflow, ObjectProvider<AgentRuntime> agents, SkillRegistry skills,
                                       ArticleWritingService writing, ArticleAiExecutionContext contexts, ArticleActorResolver actors,
                                       Scheduler scheduler, ArticleAutomationDrafts drafts, String releaseRef) {
        this(workflow, agents, skills, writing, contexts, actors, scheduler, drafts, releaseRef, null);
    }

    private ArticleAutomationController(WorkflowRuntime workflow, ObjectProvider<AgentRuntime> agents, SkillRegistry skills,
                                       ArticleWritingService writing, ArticleAiExecutionContext contexts, ArticleActorResolver actors,
                                       Scheduler scheduler, ArticleAutomationDrafts drafts, String releaseRef, ArticleWritingQueries queries) {
        this.workflow = workflow;
        this.agents = agents;
        this.skills = skills;
        this.writing = writing;
        this.queries = queries;
        this.contexts = contexts;
        this.actors = actors;
        this.scheduler = scheduler;
        this.drafts = drafts;
        this.releaseRef = releaseRef;
    }

    /**
     * 列出当前空间内本人可用的 Skill 版本。
     */
    @PostMapping("/skills/list")
    public Mono<ResultContext<List<WritingSkill.Version>>> skills(Authentication auth, @RequestBody Target target) {
        return scoped(auth, target, false, 30, null, skills::list);
    }

    /**
     * 校验并保存无脚本 Skill 草稿。
     */
    @PostMapping("/skills/draft")
    public Mono<ResultContext<WritingSkill.Version>> draft(Authentication auth, @RequestBody JsonNode json) {
        JsonNode definition = json.path("draft");
        if (!json.isObject() || !Set.of("target", "draft").containsAll(json.propertyNames())
                || !definition.isObject() || !SKILL_FIELDS.containsAll(definition.propertyNames())) {
            throw new IllegalArgumentException("Only declarative Skill fields are accepted");
        }
        Draft input = SKILL_IMPORT.treeToValue(json, Draft.class);
        return scoped(auth, input.target(), true, 30, null, context -> skills.draft(input.draft(), context));
    }

    /** 验证、发布或停用指定的 Skill 版本。 */
    @PostMapping("/skills/transition")
    public Mono<ResultContext<WritingSkill.Version>> transition(Authentication auth, @RequestBody Transition input) {
        return scoped(auth, input.target(), true, 30, null, context -> skills.transition(input.change(), context));
    }

    /** 以固定文章修订和预算登记自动化任务。 */
    @PostMapping("/runs/start")
    public Mono<ResultContext<Automation.Run>> start(Authentication auth, @RequestBody Start input,
                                                     @RequestHeader("Idempotency-Key") String key) {
        ContractChecks.id(key, "operationKey");
        ContractChecks.range(input.timeoutSeconds(), "timeoutSeconds", 15, 3600);
        return actors.resolve(auth)
                .flatMap(actor -> authorized(auth, actor, input.target(), true, input.timeoutSeconds(), key, context ->
                        fixed(auth, actor, input.target(), input.revisionNo()).flatMap(target ->
                                Flux.fromIterable(ContractChecks.list(input.sources(), "sources", 0, 8))
                                        .concatMap(value -> fixed(auth, actor, new Target(input.target().scope(), value.articleId()), value.revisionNo()))
                                        .collectList().map(sources -> new Automation.Start(input.kind(), input.skill(), target, sources,
                                                input.capability(), input.binding(), input.budgetRef(), input.maxCost(), input.inputTokens(), input.outputTokens(),
                                                input.maxSteps(), input.maxSources(), input.timeoutSeconds(), input.instruction(), input.draftInstruction())))
                                .flatMap(intent -> {
                                    if (intent.kind() == Automation.Kind.REVIEW_AGENT) {
                                        AgentRuntime agent = agents.getIfAvailable();
                                        if (agent == null) {
                                            return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
                                        }
                                        return agent.start(intent, context);
                                    }
                                    return workflow.start(intent, context);
                                })));
    }

    /** 复用原提纲并登记新的起草任务。 */
    @PostMapping("/runs/redraft")
    public Mono<ResultContext<Automation.Run>> redraft(Authentication auth, @RequestBody Redraft input,
                                                       @RequestHeader("Idempotency-Key") String key) {
        ContractChecks.id(key, "operationKey");
        return scoped(auth, input.target(), true, input.command().timeoutSeconds(), key, context ->
                checkTarget(input.target(), input.command().id(), context).then(workflow.redraft(input.command(), context)));
    }

    /** 核对任务检查点和原调用状态。 */
    @PostMapping("/runs/refresh")
    public Mono<ResultContext<Automation.Run>> refresh(Authentication auth, @RequestBody RunQuery input) {
        return scoped(auth, input.target(), false, 30, null, context ->
                checkTarget(input.target(), input.id(), context).then(workflow.refresh(input.id(), context)));
    }

    /** 列出当前文章的近期任务。 */
    @PostMapping("/runs/recent")
    public Mono<ResultContext<List<Automation.Run>>> recent(Authentication auth, @RequestBody Target target) {
        return scoped(auth, target, false, 30, null, context -> workflow.recent(ARTICLE.value(), target.articleId(), context));
    }

    /** 确认或推进当前任务步骤。 */
    @PostMapping("/runs/advance")
    public Mono<ResultContext<Automation.Run>> advance(Authentication auth, @RequestBody Advance input) {
        return scoped(auth, input.target(), true, 180, null, context ->
                checkTarget(input.target(), input.command().id(), context).then(workflow.advance(input.command(), context)));
    }

    /** 请求停止任务并保留原调用信息。 */
    @PostMapping("/runs/stop")
    public Mono<ResultContext<Automation.Run>> stop(Authentication auth, @RequestBody Advance input) {
        return scoped(auth, input.target(), false, 30, null, context ->
                checkTarget(input.target(), input.command().id(), context).then(workflow.stop(input.command(), context)));
    }

    /** 读取指定步骤的固定结果。 */
    @PostMapping("/runs/output")
    public Mono<ResultContext<Automation.Output>> output(Authentication auth, @RequestBody OutputQuery input) {
        return scoped(auth, input.target(), false, 30, null, context ->
                checkTarget(input.target(), input.id(), context).then(workflow.output(input.id(), input.step(), context)));
    }

    /** 将已确认的结果追加到私有草稿。 */
    @PostMapping("/runs/save-private-draft")
    public Mono<ResultContext<CommandReceipt<DraftReceipt>>> savePrivateDraft(Authentication auth, @RequestBody SaveDraft input) {
        return actors.resolve(auth)
                .flatMap(actor -> authorized(auth, actor, input.target(), false, 30, null, context ->
                        checkTarget(input.target(), input.id(), context).flatMap(run -> {
                            if (input.step() < 0 || input.step() >= run.steps().size()) {
                                return Mono.error(new ArticleFailure(NOT_FOUND));
                            }
                            Automation.StepKind kind = run.steps().get(input.step()).kind();
                            if (kind != Automation.StepKind.DRAFT && kind != Automation.StepKind.SUGGEST) {
                                return Mono.error(new ArticleFailure(PROPAGATION_DENIED));
                            }
                            return workflow.output(run.id(), input.step(), context).flatMap(output ->
                                    drafts.saveReactive(actor, auth, input.target(), input.baseVersion(), run, output, input.digest(), context, scheduler));
                        })));
    }

    private Mono<Automation.Run> checkTarget(Target target, String id, ExecutionContext context) {
        return workflow.get(id, context).filter(run -> ARTICLE.value().equals(run.intent().target().resourceType())
                        && target.articleId().equals(run.intent().target().resourceId()))
                .switchIfEmpty(Mono.error(new ArticleFailure(NOT_FOUND)));
    }

    private Mono<ResourceVersionRef> fixed(Authentication auth, TrustedActor actor, Target target, long revision) {
        var stored = queries == null ? Mono.fromSupplier(() -> writing.revision(actor, target, revision)).subscribeOn(scheduler)
                : queries.revision(auth, target, revision);
        return stored.publishOn(scheduler).map(value -> new ResourceVersionRef(ARTICLE.value(), target.articleId(), Long.toString(revision),
                null, null, ContentDigests.sha256(value.document().canonicalJson())));
    }

    private <T> Mono<ResultContext<T>> scoped(Authentication auth, Target target, boolean write, int timeout, String key,
                                              Function<ExecutionContext, Mono<T>> work) {
        return actors.resolve(auth).flatMap(actor -> authorized(auth, actor, target, write, timeout, key, work));
    }

    private <T> Mono<ResultContext<T>> authorized(Authentication auth, TrustedActor actor, Target target, boolean write, int timeout,
                                                  String key, Function<ExecutionContext, Mono<T>> work) {
        var visible = queries == null ? Mono.fromSupplier(() -> writing.get(actor, target)).subscribeOn(scheduler) : queries.get(auth, target);
        return visible
                .flatMap(view -> contexts.prepare(auth, target, write ? Operation.AUTOMATION : Operation.ACTION_RECEIPT,
                        Duration.ofSeconds(timeout), null, releaseRef, key == null ? UUID.randomUUID().toString() : key, context -> {
                            if (!context.authorization().principal().subjectId().equals(actor.principal().subjectId())) {
                                return Mono.error(new ArticleFailure(ACCESS_DENIED));
                            }
                            return work.apply(context);
                        })).map(ResultContext::success);
    }

    /**
     * 向当前文章所属空间导入 Skill 草稿的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param draft 私有草稿或待提交的草稿定义
     */
    public record Draft(Target target, WritingSkill.Draft draft) {
    }

    /**
     * 更新 Skill 固定版本状态的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param change 本次提交的变更内容
     */
    public record Transition(Target target, WritingSkill.Transition change) {
    }

    /**
     * 登记固定输入和预算的写作自动化任务。
     *
     * @param target 本次操作的目标文章或资源
     * @param revisionNo 文章正文修订号
     * @param kind 记录、请求或结果的类型
     * @param skill 本次选用的固定 Skill 版本
     * @param sources 本次涉及的来源引用
     * @param capability 本次调用使用的固定 AI 能力版本
     * @param binding 所选模型绑定的固定版本
     * @param budgetRef 本次调用使用的预算引用
     * @param maxCost 自动化任务允许的费用上限
     * @param inputTokens 允许使用的输入 Token 数
     * @param outputTokens 本次生成允许的输出 Token 数
     * @param maxSteps 自动化任务允许推进的步骤上限
     * @param maxSources 自动化任务允许使用的资料上限
     * @param timeoutSeconds 操作允许的最长秒数
     * @param instruction 用户为本次任务提供的要求
     * @param draftInstruction 仅影响起草步骤的补充要求
     */
    public record Start(Target target, long revisionNo, Automation.Kind kind, DefinitionRef skill,
                        List<Reference> sources,
                        DefinitionRef capability, DefinitionRef binding, String budgetRef, Money maxCost,
                        long inputTokens,
                        int outputTokens, int maxSteps, int maxSources, int timeoutSeconds, String instruction,
                        String draftInstruction) {
    }

    /**
     * 按任务标识查询文章自动化任务的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param id 当前记录的标识
     */
    public record RunQuery(Target target, String id) {
    }

    /**
     * 推进或停止自动化任务的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param command 请求执行的命令
     */
    public record Advance(Target target, Automation.Advance command) {
    }

    /**
     * 复用固定提纲并登记新起草的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param command 请求执行的命令
     */
    public record Redraft(Target target, Automation.Redraft command) {
    }

    /**
     * 查看自动化任务某一步结果的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param id 当前记录的标识
     * @param step 要查看或采纳的自动化任务步骤序号
     */
    public record OutputQuery(Target target, String id, int step) {
    }

    /**
     * 将已确认的自动化结果追加到私有草稿的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param id 当前记录的标识
     * @param step 要查看或采纳的自动化任务步骤序号
     * @param baseVersion 操作所依据的资源版本
     * @param digest 内容或原操作的校验摘要
     */
    public record SaveDraft(Target target, String id, int step, long baseVersion, String digest) {
        public SaveDraft {
            ContractChecks.digest(digest, "outputDigest");
        }
    }
}
