package com.arte.app.platform.automation;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.entry.AiActionDefinition;
import com.arte.ai.api.entry.AiActionService;
import com.arte.ai.api.entry.ExecutionReceiptService;
import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.api.execution.ExecutionEventService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.automation.DefaultAutomationRuntime;
import com.arte.ai.application.automation.DefaultSkillRegistry;
import com.arte.ai.application.entry.DefaultAiActionService;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.pojo.automation.Automation.*;
import com.arte.ai.pojo.automation.WritingSkill;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.control.RateDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.entry.EntryRequests;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.ModelResult;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.app.platform.ai.R2dbcAutomationStateStore;
import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import com.arte.article.transport.ArticleAutomationController;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.MockMakers.PROXY;
import static org.mockito.Mockito.*;

/**
 * 固定版本与运行检查点测试
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 18:20 ✾
 */
class AutomationRuntimeTest {

    private static final String DIGEST = "a".repeat(64);
    private static final DefinitionRef ACTION = ref("action", "outline");
    private static final DefinitionRef CAPABILITY = ref("capability", "text");
    private static final DefinitionRef BINDING = ref("binding", "test-model");
    private static final DefinitionRef RATE = ref("rate", "test-rate");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-12T10:00:00Z"), ZoneOffset.UTC);
    private static final Duration WAIT = Duration.ofSeconds(5);
    private final Map<String, AcceptedExecution> accepted = new HashMap<>();
    private final Map<String, DefinitionRef> acceptedActions = new HashMap<>();
    private final Map<String, ExecutionEventService.InvocationSnapshot> snapshots = new HashMap<>();
    private final List<EntryRequests.Action> dispatched = new ArrayList<>();
    private final AtomicBoolean loseReceipt = new AtomicBoolean();
    private DefaultAutomationRuntime workflow;
    private DefaultSkillRegistry skills;
    private AiR2dbcTestDatabase database;
    private AiR2dbcTestDatabase mysqlAdmin;
    private String mysqlDatabase;
    private AdmissionAuthorization authorization;
    private AiActionService actions;
    private BindingManager bindings;
    private PublishedAiCatalog catalog;
    private ExecutionReceiptService receipts;
    private ExecutionEventService events;
    private ExecutionControl control;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        String mysql = System.getProperty("automation.test.mysql");
        ConnectionFactory connections;
        if (mysql == null) {
            connections = AiR2dbcTestDatabase.h2("mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        } else {
            mysqlDatabase = "automation_test_" + UUID.randomUUID().toString().replace("-", "");
            String databaseUrl = mysql.replaceFirst("/mysql(?=\\?|$)", "/" + mysqlDatabase);
            if (mysql.equals(databaseUrl)) throw new IllegalArgumentException("Expected a MySQL admin URL with /mysql");
            mysqlAdmin = AiR2dbcTestDatabase.connect(AiR2dbcTestDatabase.mysql(mysql, "root", "platform-test"));
            mysqlAdmin.execute("create database " + mysqlDatabase + " character set utf8mb4 collate utf8mb4_bin");
            connections = AiR2dbcTestDatabase.mysql(databaseUrl, "root", "platform-test");
        }
        database = AiR2dbcTestDatabase.connect(connections);
        new ResourceDatabasePopulator(new FileSystemResource("../arte-ai/scripts/arte-ai-writing-automation-ac10-mysql.sql"))
                .populate(connections).block(WAIT);
        authorization = mock(AdmissionAuthorization.class);
        when(authorization.prepare(any(), anySet(), anyBoolean(), any())).thenAnswer(call -> {
            Function<ExecutionContext, Mono<Object>> work = call.getArgument(3);
            return Mono.defer(() -> work.apply(call.getArgument(0)));
        });
        when(authorization.requireWrite(any(), anyString())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(authorization.requireFreshRead(any(), anyString())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(authorization.requireInReactiveTransaction(any(), anyString())).thenReturn(Mono.empty());
        bindings = mock(BindingManager.class, withSettings().mockMaker(PROXY));
        ResolvedBinding binding = mock(ResolvedBinding.class);
        when(binding.rate()).thenReturn(RATE);
        when(bindings.resolve(eq(BINDING), eq(CAPABILITY), any())).thenReturn(Mono.just(binding));
        catalog = mock(PublishedAiCatalog.class, withSettings().mockMaker(PROXY));
        when(catalog.rate(eq(RATE), any())).thenReturn(Mono.just(new RateDefinition(RATE, money("10"), money("20"), null)));
        actions = mock(AiActionService.class, withSettings().mockMaker(PROXY));
        List<AiActionDefinition> definitions = new DefaultAiActionService(authorization, bindings, null, null).published();
        when(actions.published()).thenReturn(definitions);
        when(actions.requestDigest(any(), any())).thenAnswer(call -> {
            EntryRequests.Action request = call.getArgument(0);
            var definition = definitions.stream().filter(item -> item.reference().equals(request.action())).findFirst().orElseThrow();
            assertTrue(request.maxOutputTokens() <= definition.maxOutputTokens());
            assertTrue(request.input().fields().get("instruction").characterCount() <= definition.input().get("instruction").maxCharacters());
            return Mono.just(CanonicalJson.digest(request));
        });
        when(actions.execute(any(), any())).thenAnswer(call -> {
            EntryRequests.Action request = call.getArgument(0);
            ExecutionContext context = call.getArgument(1);
            assertEquals(context.deadline(), request.options().deadline());
            assertEquals(1, request.options().maxAttempts());
            assertEquals(0, request.options().maxToolSteps());
            assertFalse(accepted.containsKey(context.idempotencyKey()), "Receipt recovery must not redispatch a committed invocation");
            dispatched.add(request);
            AcceptedExecution receipt = new AcceptedExecution(context.executionId(), AcceptedExecution.Kind.INVOCATION, CLOCK.instant());
            accepted.put(context.idempotencyKey(), receipt);
            acceptedActions.put(context.idempotencyKey(), request.action());
            return loseReceipt.getAndSet(false) ? Mono.error(new IllegalStateException("lost response")) : Mono.just(receipt);
        });
        receipts = mock(ExecutionReceiptService.class, withSettings().mockMaker(PROXY));
        when(receipts.find(any(), any())).thenAnswer(call -> {
            ExecutionReceiptService.Query query = call.getArgument(0);
            if (!query.action().equals(acceptedActions.get(query.operationKey()))) return Mono.empty();
            return Mono.justOrEmpty(accepted.get(query.operationKey()));
        });
        events = mock(ExecutionEventService.class, withSettings().mockMaker(PROXY));
        when(events.snapshots(anyList(), any())).thenAnswer(call -> {
            List<String> ids = call.getArgument(0);
            return Mono.just(ids.stream().map(snapshots::get).toList());
        });
        control = mock(ExecutionControl.class, withSettings().mockMaker(PROXY));
        when(control.request(any(), any())).thenReturn(Mono.empty());
        workflow = runtime();
        skills = new DefaultSkillRegistry(new R2dbcAutomationStateStore(database.client(), database.transactions()),
                authorization, actions, bindings, CLOCK);
    }

    @AfterEach
    void cleanup() {
        if (mysqlAdmin != null) {
            mysqlAdmin.execute("drop database if exists " + mysqlDatabase);
        } else if (database != null) {
            database.execute("DROP ALL OBJECTS");
        }
    }

    @Test
    void chapterReviewUsesTheSameFixedRangeAcrossPreparationDispatchAndRecovery() {
        var context = context("writer", "space", "chapter-review");
        var target = new ResourceVersionRef("article", "target", "1", null, null, DIGEST);
        var first = new ResourceVersionRef("article", "target", "1", null, "@md1:review-blocks:0:1", DIGEST);
        var second = new ResourceVersionRef("article", "target", "1", null, "@md1:review-blocks:1:2", DIGEST);
        var intent = new Start(Kind.CHAPTER_REVIEW, null, target, List.of(first, second), CAPABILITY, BINDING, "budget",
                money("1"), 16_000, 4096, 3, 2, 180, "逐章核对", "");
        var run = workflow.start(intent, context).block(WAIT);
        assertNotNull(run);
        assertEquals(money("0.24192"), run.perStep());
        assertTrue(dispatched.isEmpty());
        assertTrue(workflow.recent("article", "target", context).block(WAIT).isEmpty());
        assertEquals(List.of(run), workflow.recentChapterReviews("article", "target", context).block(WAIT));
        loseReceipt.set(true);
        var ready = run;
        assertThrows(IllegalStateException.class, () -> advance(ready, null, context));
        run = runtime().refresh(run.id(), context).block(WAIT);
        assertEquals(first, dispatched.getFirst().target());
        assertEquals(64 * 1024, dispatched.getFirst().options().maxOutputBytes());
        complete(run, "第一段结论", InvocationBudgetState.SETTLED);
        run = workflow.refresh(run.id(), context).block(WAIT);
        run = advance(run, null, context);
        assertEquals(second, dispatched.get(1).target());
        complete(run, "第二段结论", InvocationBudgetState.SETTLED);
        run = workflow.refresh(run.id(), context).block(WAIT);
        assertEquals(StepKind.REVIEW_SUMMARY, run.next());
        run = advance(run, null, context);
        assertEquals(3, dispatched.size());
        assertTrue(dispatched.stream().allMatch(step -> step.maxOutputTokens() == 4096
                && step.action().equals(new DefinitionRef("action", "review", "2"))));
        complete(run, "汇总结果", InvocationBudgetState.SETTLED);
        assertEquals(State.COMPLETED, workflow.refresh(run.id(), context).block(WAIT).state());
    }

    @Test
    void skillPublicationRequiresSuccessfulTrialOfItsExactVersionAndIsScoped() {
        var context = context("writer", "space", "skill-trial");
        var draft = new WritingSkill.Draft("company-style", 0, "写作规范", "复用术语", "保留数字", List.of("用词示例"),
                List.of(), ACTION, CAPABILITY, BINDING, "核对提纲是否保留数字");
        var version = skills.draft(draft, context).block(WAIT);
        assertEquals(version, skills.draft(draft, context).block(WAIT));
        assertCode(ResultCodeEnum.AI_INVALID_STATE, skills.transition(
                new WritingSkill.Transition(version.reference(), WritingSkill.State.DRAFT, WritingSkill.State.PUBLISHED, null), context));
        var trial = workflow.start(intent(Kind.SKILL_TRIAL, version.reference(), 1, "1"), context).block(WAIT);
        trial = advance(trial, null, context);
        complete(trial, "符合规范的提纲", InvocationBudgetState.SETTLED);
        trial = workflow.refresh(trial.id(), context).block(WAIT);
        assertEquals(State.COMPLETED, trial.state());
        assertTrue(dispatched.getFirst().input().fields().toString().contains("保留数字"));
        var verified = skills.transition(new WritingSkill.Transition(version.reference(), WritingSkill.State.DRAFT, WritingSkill.State.VERIFIED,
                trial.id()), context).block(WAIT);
        assertEquals(WritingSkill.State.VERIFIED, verified.state());
        skills.transition(new WritingSkill.Transition(version.reference(), WritingSkill.State.VERIFIED, WritingSkill.State.PUBLISHED, null),
                context).block(WAIT);
        assertTrue(skills.list(context("other", "space", "read")).block(WAIT).isEmpty());
        assertTrue(skills.list(context("writer", "other-space", "read")).block(WAIT).isEmpty());
        skills.transition(new WritingSkill.Transition(version.reference(), WritingSkill.State.PUBLISHED, WritingSkill.State.DISABLED, null),
                context).block(WAIT);
        assertCode(ResultCodeEnum.AI_INVALID_STATE,
                workflow.start(intent(Kind.DRAFTING, version.reference(), 3, "1"), context("writer", "space", "disabled")));
        assertEquals("符合规范的提纲", workflow.output(trial.id(), 0, context).block(WAIT).text());
    }

    @Test
    void lostResponseRecoversFromStoreAndRedraftReusesOnlyTheOutline() {
        var context = context("writer", "space", "workflow");
        var original = workflow.start(intent(Kind.DRAFTING, null, 3, "1"), context).block(WAIT);
        assertEquals(original, workflow.start(original.intent(), context).block(WAIT));
        loseReceipt.set(true);
        assertThrows(IllegalStateException.class, () -> advance(original, null, context));
        workflow = runtime();
        Run acceptedOutline = workflow.refresh(original.id(), context).block(WAIT);
        assertEquals(State.RUNNING, acceptedOutline.state());
        assertEquals(1, dispatched.size());
        assertEquals(new DefinitionRef("action", "outline", "1"), dispatched.getFirst().action());
        complete(acceptedOutline, "固定提纲", InvocationBudgetState.SETTLED);
        var awaiting = workflow.refresh(original.id(), context).block(WAIT);
        assertEquals(State.WAITING_CONFIRMATION, awaiting.state());
        assertCode(ResultCodeEnum.AI_VERSION_CONFLICT, workflow.advance(new Advance(awaiting.id(), awaiting.revision(), DIGEST), context));
        var redraftContext = context("writer", "space", "redraft");
        var revised = workflow.redraft(new Redraft(awaiting.id(), awaiting.revision(), "把术语写全", money("1"), 180), redraftContext).block(WAIT);
        assertEquals(awaiting.id(), revised.reusedOutlineFrom());
        assertEquals(awaiting.steps(), revised.steps());
        assertEquals(1, dispatched.size());
        var drafting = advance(revised, revised.steps().getFirst().outputDigest(), redraftContext);
        assertEquals(StepKind.DRAFT, drafting.steps().getLast().kind());
        assertTrue(dispatched.getLast().input().fields().toString().contains("把术语写全"));
        assertTrue(dispatched.getLast().input().fields().toString().contains("固定提纲"));
        assertEquals(drafting, advance(revised, revised.steps().getFirst().outputDigest(), redraftContext));
        complete(drafting, "待审正文", InvocationBudgetState.SETTLED);
        var validation = workflow.refresh(revised.id(), redraftContext).block(WAIT);
        validation = advance(validation, null, redraftContext);
        complete(validation, "需人工复核", InvocationBudgetState.SETTLED);
        assertEquals(State.COMPLETED, workflow.refresh(revised.id(), redraftContext).block(WAIT).state());
        assertEquals(3, dispatched.size());
        assertCode(ResultCodeEnum.AI_NOT_FOUND, workflow.get(revised.id(), context("writer", "other-space", "read")));
    }

    @Test
    void twoDraftSectionsHaveSeparateCheckpointsAndAreBothUsedForValidation() {
        var context = context("writer", "space", "segmented-draft");
        var intent = new Start(Kind.DRAFTING, null, new ResourceVersionRef("article", "target", "1", null, null, DIGEST), List.of(),
                CAPABILITY, BINDING, "budget", money("1"), 16_000, 4096, 4, 4, 180, "固定需求", "");
        var run = advance(workflow.start(intent, context).block(WAIT), null, context);
        complete(run, "固定提纲", InvocationBudgetState.SETTLED);
        run = workflow.refresh(run.id(), context).block(WAIT);
        run = advance(run, run.steps().getFirst().outputDigest(), context);
        assertTrue(dispatched.getLast().input().fields().toString().contains("起草第 1 段"));
        complete(run, "正文第一段".repeat(450), InvocationBudgetState.SETTLED);
        run = workflow.refresh(run.id(), context).block(WAIT);
        assertEquals(StepKind.DRAFT, run.next());
        run = advance(run, null, context);
        assertTrue(dispatched.getLast().input().fields().toString().contains("起草第 2 段"));
        assertNotEquals(run.steps().get(1).invocationId(), run.steps().get(2).invocationId());
        complete(run, "正文第二段".repeat(450), InvocationBudgetState.SETTLED);
        run = workflow.refresh(run.id(), context).block(WAIT);
        assertEquals(StepKind.VALIDATE, run.next());
        run = advance(run, null, context);
        assertTrue(dispatched.getLast().input().fields().toString().contains("正文第一段"));
        assertTrue(dispatched.getLast().input().fields().toString().contains("正文第二段"));
        complete(run, "校验说明", InvocationBudgetState.SETTLED);
        assertEquals(State.COMPLETED, workflow.refresh(run.id(), context).block(WAIT).state());
        assertEquals(4, dispatched.size());
        assertEquals(List.of("outline", "draft-article", "draft-article", "review"),
                dispatched.stream().map(step -> step.action().id()).toList());
        assertTrue(dispatched.stream().allMatch(step -> step.maxOutputTokens() == 4096
                && step.action().version().equals("2") && step.options().maxOutputBytes() == 64 * 1024));
    }

    @Test
    void agentStopsForStepAndCostLimitsOrUnknownSettlement() {
        var context = context("writer", "space", "agent");
        assertCode(ResultCodeEnum.AI_INSUFFICIENT_BUDGET, workflow.startAgent(intent(Kind.REVIEW_AGENT, null, 3, "0.000001"), context));
        var agent = workflow.startAgent(intent(Kind.REVIEW_AGENT, null, 1, "1"), context).block(WAIT);
        var disabled = runtime(false);
        assertEquals(agent, disabled.get(agent.id(), context).block(WAIT));
        assertCode(ResultCodeEnum.AI_CAPABILITY_DISABLED,
                disabled.advance(new Advance(agent.id(), agent.revision(), null), context));
        assertTrue(dispatched.isEmpty());
        agent = advance(agent, null, context);
        complete(agent, "FINISH\n已有证据", InvocationBudgetState.SETTLED);
        agent = workflow.refresh(agent.id(), context).block(WAIT);
        assertEquals(State.STOPPED, agent.state());
        assertEquals("STEP_LIMIT", agent.reason());
        assertEquals(1, dispatched.size());

        var unknownContext = context("writer", "space", "agent-unknown");
        var unknown = workflow.startAgent(intent(Kind.REVIEW_AGENT, null, 3, "1"), unknownContext).block(WAIT);
        unknown = advance(unknown, null, unknownContext);
        complete(unknown, "COMPARE\n资料有缺口", InvocationBudgetState.PENDING_RECONCILIATION);
        unknown = workflow.refresh(unknown.id(), unknownContext).block(WAIT);
        assertEquals(State.UNKNOWN, unknown.state());
        assertEquals(unknown, advance(unknown, null, unknownContext));
        assertEquals(2, dispatched.size());
    }

    @Test
    void agentChoosesComparisonWithinFixedSourcesAndCannotProceedWhenEvidenceDisappears() {
        var context = context("writer", "space", "evidence-agent");
        var fixedSource = new ResourceVersionRef("article", "evidence", "2", null, null, DIGEST);
        var intent = new Start(Kind.REVIEW_AGENT, null, new ResourceVersionRef("article", "target", "1", null, null, DIGEST),
                List.of(fixedSource), CAPABILITY, BINDING, "budget", money("1"), 100, 50, 3, 1, 180, "", "");
        var run = advance(workflow.startAgent(intent, context).block(WAIT), null, context);
        complete(run, "COMPARE\n核对给定证据", InvocationBudgetState.SETTLED);
        var compare = workflow.refresh(run.id(), context).block(WAIT);
        assertEquals(StepKind.COMPARE, compare.next());
        String invocationId = run.steps().getFirst().invocationId();
        var saved = snapshots.put(invocationId, new ExecutionEventService.InvocationSnapshot(invocationId, null, null, null));
        assertCode(ResultCodeEnum.AI_NOT_FOUND, workflow.advance(new Advance(compare.id(), compare.revision(), null), context));
        assertEquals(1, dispatched.size());
        snapshots.put(invocationId, saved);
        var comparing = advance(compare, null, context);
        assertEquals(StepKind.COMPARE, comparing.steps().getLast().kind());
        assertEquals(List.of(fixedSource), dispatched.getLast().references());
        complete(comparing, "证据比较结果", InvocationBudgetState.SETTLED);
        var suggest = workflow.refresh(comparing.id(), context).block(WAIT);
        var suggesting = advance(suggest, null, context);
        assertEquals(List.of(fixedSource), dispatched.getLast().references());
        assertTrue(dispatched.getLast().input().fields().toString().contains("证据比较结果"));
        complete(suggesting, "待人工确认的修订建议", InvocationBudgetState.SETTLED);
        assertEquals(State.COMPLETED, workflow.refresh(suggesting.id(), context).block(WAIT).state());
    }

    @Test
    void skillImportRejectsScriptDeclarationsBeforeAnyRegistration() {
        ArticleAutomationController controller = new ArticleAutomationController(org.mockito.Mockito.mock(com.arte.article.spi.ArticleWritingQueries.class), null, null, skills, null, null,
                Schedulers.immediate(), null, null);
        var payload = JsonMapper.builder().build().readTree("""
                {"target": {}, "draft": {"name": "写作规范", "scripts": ["draft.sh"]}}
                """);
        assertThrows(IllegalArgumentException.class, () -> controller.draft(null, payload));
        assertTrue(skills.list(context("writer", "space", "read")).block(WAIT).isEmpty());
    }

    private Run advance(Run run, String digest, ExecutionContext context) {
        return workflow.advance(new Advance(run.id(), run.revision(), digest), context).block(WAIT);
    }

    private void complete(Run run, String text, InvocationBudgetState budget) {
        String invocationId = run.steps().getLast().invocationId();
        Invocation invocation = mock(Invocation.class);
        when(invocation.state()).thenReturn(Invocation.State.SUCCEEDED);
        when(invocation.result()).thenReturn(new ResultRef("result-" + invocationId, "model-result", 1, DIGEST, false));
        var message = new ChatMessage("answer", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text(text)), List.of(), null);
        if (run.intent().kind() == Kind.CHAPTER_REVIEW) {
            var invocationRequest = mock(InvocationRequest.class);
            var requestData = mock(GenerationRequest.class);
            when(invocation.request()).thenReturn(invocationRequest);
            when(invocationRequest.input()).thenReturn(requestData);
            int stepIndex = run.steps().getLast().kind() == StepKind.REVIEW_SUMMARY ? 0 : run.steps().size() - 1;
            when(requestData.sources()).thenReturn(List.of(new SourceRef("citation", run.intent().sources().get(stepIndex), DIGEST)));
        }
        var result = new ModelResult("answer", new ModelResult.ModelIdentity("provider", "model", null), List.of(message),
                ModelResult.FinishReason.STOP, true, null, new Usage(Usage.Basis.PROVIDER_REPORTED, 10L, 5L, 15L), List.of());
        snapshots.put(invocationId, new ExecutionEventService.InvocationSnapshot(invocationId, invocation, budget, new InvocationResult.Generation(result)));
    }

    private DefaultAutomationRuntime runtime() {
        return runtime(true);
    }

    private DefaultAutomationRuntime runtime(boolean agentEnabled) {
        return new DefaultAutomationRuntime(new R2dbcAutomationStateStore(database.client(), database.transactions()),
                authorization, bindings, catalog, actions, receipts, events, control, CLOCK, Duration.ofSeconds(60), agentEnabled, null, null);
    }

    private static Start intent(Kind kind, DefinitionRef skill, int maxSteps, String amount) {
        return new Start(kind, skill, new ResourceVersionRef("article", "target", "1", null, null, DIGEST), List.of(),
                CAPABILITY, BINDING, "budget", money(amount), 100, 50, maxSteps, 4, 180, "固定需求", "");
    }

    private static ExecutionContext context(String actor, String space, String key) {
        return new ExecutionContext("root", "trace", new ExecutionAuthorization(new ExecutionPrincipal(actor, actor,
                ExecutionPrincipal.Kind.USER), "tenant", space, Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.READ), "grant"),
                CLOCK.instant().plusSeconds(180), null, null, null, key);
    }

    private static Money money(String amount) {
        return new Money(new BigDecimal(amount), Currency.getInstance("CNY"));
    }

    private static DefinitionRef ref(String type, String id) {
        return new DefinitionRef(type, id, "1");
    }

    private static void assertCode(ResultCodeEnum code, Mono<?> publisher) {
        assertEquals(code, assertThrows(AdmissionException.class, () -> publisher.block(WAIT)).getResultCode());
    }
}
