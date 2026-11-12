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
 * 固定文章修订并委托公共 AI 运行时，文章入口只准备提案。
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
    private final ArticleAiExecutionContext contexts;
    private final ArticleActorResolver actors;
    private final Scheduler scheduler;
    private final ArticleAutomationDrafts drafts;
    private final String releaseRef;

    public ArticleAutomationController(WorkflowRuntime workflow, ObjectProvider<AgentRuntime> agents, SkillRegistry skills,
                                       ArticleWritingService writing, ArticleAiExecutionContext contexts, ArticleActorResolver actors,
                                       Scheduler scheduler, ArticleAutomationDrafts drafts, String releaseRef) {
        this.workflow = workflow;
        this.agents = agents;
        this.skills = skills;
        this.writing = writing;
        this.contexts = contexts;
        this.actors = actors;
        this.scheduler = scheduler;
        this.drafts = drafts;
        this.releaseRef = releaseRef;
    }

    @PostMapping("/skills/list")
    public Mono<ResultContext<List<WritingSkill.Version>>> skills(Authentication auth, @RequestBody Target target) {
        return scoped(auth, target, false, 30, null, skills::list);
    }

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

    @PostMapping("/skills/transition")
    public Mono<ResultContext<WritingSkill.Version>> transition(Authentication auth, @RequestBody Transition input) {
        return scoped(auth, input.target(), true, 30, null, context -> skills.transition(input.change(), context));
    }

    @PostMapping("/runs/start")
    public Mono<ResultContext<Automation.Run>> start(Authentication auth, @RequestBody Start input,
                                                     @RequestHeader("Idempotency-Key") String key) {
        ContractChecks.id(key, "operationKey");
        ContractChecks.range(input.timeoutSeconds(), "timeoutSeconds", 15, 3600);
        TrustedActor actor = actors.currentActor();
        return authorized(auth, actor, input.target(), true, input.timeoutSeconds(), key, context ->
                Mono.fromSupplier(() -> new Automation.Start(input.kind(), input.skill(), fixed(actor, input.target(), input.revisionNo()),
                                ContractChecks.list(input.sources(), "sources", 0, 8).stream()
                                        .map(value -> fixed(actor, new Target(input.target().scope(), value.articleId()), value.revisionNo())).toList(),
                                input.capability(), input.binding(), input.budgetRef(), input.maxCost(), input.inputTokens(), input.outputTokens(),
                                input.maxSteps(), input.maxSources(), input.timeoutSeconds(), input.instruction(), input.draftInstruction()))
                        .subscribeOn(scheduler).flatMap(intent -> {
                            if (intent.kind() == Automation.Kind.REVIEW_AGENT) {
                                AgentRuntime agent = agents.getIfAvailable();
                                if (agent == null) {
                                    return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
                                }
                                return agent.start(intent, context);
                            }
                            return workflow.start(intent, context);
                        }));
    }

    @PostMapping("/runs/redraft")
    public Mono<ResultContext<Automation.Run>> redraft(Authentication auth, @RequestBody Redraft input,
                                                       @RequestHeader("Idempotency-Key") String key) {
        ContractChecks.id(key, "operationKey");
        return scoped(auth, input.target(), true, input.command().timeoutSeconds(), key, context ->
                checkTarget(input.target(), input.command().id(), context).then(workflow.redraft(input.command(), context)));
    }

    @PostMapping("/runs/refresh")
    public Mono<ResultContext<Automation.Run>> refresh(Authentication auth, @RequestBody RunQuery input) {
        return scoped(auth, input.target(), false, 30, null, context ->
                checkTarget(input.target(), input.id(), context).then(workflow.refresh(input.id(), context)));
    }

    @PostMapping("/runs/recent")
    public Mono<ResultContext<List<Automation.Run>>> recent(Authentication auth, @RequestBody Target target) {
        return scoped(auth, target, false, 30, null, context -> workflow.recent(ARTICLE.value(), target.articleId(), context));
    }

    @PostMapping("/runs/advance")
    public Mono<ResultContext<Automation.Run>> advance(Authentication auth, @RequestBody Advance input) {
        return scoped(auth, input.target(), true, 180, null, context ->
                checkTarget(input.target(), input.command().id(), context).then(workflow.advance(input.command(), context)));
    }

    @PostMapping("/runs/stop")
    public Mono<ResultContext<Automation.Run>> stop(Authentication auth, @RequestBody Advance input) {
        return scoped(auth, input.target(), false, 30, null, context ->
                checkTarget(input.target(), input.command().id(), context).then(workflow.stop(input.command(), context)));
    }

    @PostMapping("/runs/output")
    public Mono<ResultContext<Automation.Output>> output(Authentication auth, @RequestBody OutputQuery input) {
        return scoped(auth, input.target(), false, 30, null, context ->
                checkTarget(input.target(), input.id(), context).then(workflow.output(input.id(), input.step(), context)));
    }

    @PostMapping("/runs/save-private-draft")
    public Mono<ResultContext<CommandReceipt<DraftReceipt>>> savePrivateDraft(Authentication auth, @RequestBody SaveDraft input) {
        TrustedActor actor = actors.currentActor();
        return authorized(auth, actor, input.target(), false, 30, null, context ->
                checkTarget(input.target(), input.id(), context).flatMap(run -> {
                    if (input.step() < 0 || input.step() >= run.steps().size()) {
                        return Mono.error(new ArticleFailure(NOT_FOUND));
                    }
                    Automation.StepKind kind = run.steps().get(input.step()).kind();
                    if (kind != Automation.StepKind.DRAFT && kind != Automation.StepKind.SUGGEST) {
                        return Mono.error(new ArticleFailure(PROPAGATION_DENIED));
                    }
                    return workflow.output(run.id(), input.step(), context).flatMap(output ->
                            Mono.fromSupplier(() -> drafts.save(actor, input.target(), input.baseVersion(), run,
                                    output, input.digest(), context)).subscribeOn(scheduler));
                }));
    }

    private Mono<Automation.Run> checkTarget(Target target, String id, ExecutionContext context) {
        return workflow.get(id, context).filter(run -> ARTICLE.value().equals(run.intent().target().resourceType())
                        && target.articleId().equals(run.intent().target().resourceId()))
                .switchIfEmpty(Mono.error(new ArticleFailure(NOT_FOUND)));
    }

    private ResourceVersionRef fixed(TrustedActor actor, Target target, long revision) {
        String canonical = writing.revision(actor, target, revision).document().canonicalJson();
        return new ResourceVersionRef(ARTICLE.value(), target.articleId(), Long.toString(revision), null, null, ContentDigests.sha256(canonical));
    }

    private <T> Mono<ResultContext<T>> scoped(Authentication auth, Target target, boolean write, int timeout, String key,
                                              Function<ExecutionContext, Mono<T>> work) {
        return authorized(auth, actors.currentActor(), target, write, timeout, key, work);
    }

    private <T> Mono<ResultContext<T>> authorized(Authentication auth, TrustedActor actor, Target target, boolean write, int timeout,
                                                  String key, Function<ExecutionContext, Mono<T>> work) {
        return Mono.fromSupplier(() -> writing.get(actor, target)).subscribeOn(scheduler)
                .flatMap(view -> contexts.prepare(auth, target, write ? Operation.AUTOMATION : Operation.ACTION_RECEIPT,
                        Duration.ofSeconds(timeout), null, releaseRef, key == null ? UUID.randomUUID().toString() : key, context -> {
                            if (!context.authorization().principal().subjectId().equals(actor.principal().subjectId())) {
                                return Mono.error(new ArticleFailure(ACCESS_DENIED));
                            }
                            return work.apply(context);
                        })).map(ResultContext::success);
    }

    public record Draft(Target target, WritingSkill.Draft draft) {
    }

    public record Transition(Target target, WritingSkill.Transition change) {
    }

    public record Start(Target target, long revisionNo, Automation.Kind kind, DefinitionRef skill,
                        List<Reference> sources,
                        DefinitionRef capability, DefinitionRef binding, String budgetRef, Money maxCost,
                        long inputTokens,
                        int outputTokens, int maxSteps, int maxSources, int timeoutSeconds, String instruction,
                        String draftInstruction) {
    }

    public record RunQuery(Target target, String id) {
    }

    public record Advance(Target target, Automation.Advance command) {
    }

    public record Redraft(Target target, Automation.Redraft command) {
    }

    public record OutputQuery(Target target, String id, int step) {
    }

    public record SaveDraft(Target target, String id, int step, long baseVersion, String digest) {
        public SaveDraft {
            ContractChecks.digest(digest, "outputDigest");
        }
    }
}
