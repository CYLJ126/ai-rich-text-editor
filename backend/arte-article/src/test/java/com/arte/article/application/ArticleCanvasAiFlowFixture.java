package com.arte.article.application;

import com.arte.ainew.api.entry.ActionConfigurations;
import com.arte.ainew.api.entry.PreparedActionService;
import com.arte.ainew.api.execution.ExecutionControl;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionAuthorization;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionPrincipal;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.pojo.budget.Money;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleCanvasAi;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleCanvasAiStore;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.Currency;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static com.arte.article.contract.ArticleErrorCode.CANVAS_AI_THREAD_BUSY;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 真正运行 article 的 SQL、事务、幂等、固定目标、采纳和撤销，平台模型边界使用确定性回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 13:26 ✾
 */
final class ArticleCanvasAiFlowFixture {

    static void exercise(ArticlePersistenceContext persistence, PublicTransactionRunner tx, ArticleCanvasService canvases,
                         ArticleWritingService writing, ArticleOrganizationCommands commands, TrustedActor actor, Target article,
                         Clock clock, AtomicBoolean permission) {
        ArticleCanvasAiStore store = new ArticleCanvasAiStore(persistence);
        assertTrue(store.available());
        ArticleCanvas.Branch branch = new ArticleCanvas.Branch("FORMAL", writing.get(actor, article).article().revisionNo(), null);
        ArticleCanvas.Position position = canvases.get(actor, new ArticleCanvas.Location(article.scope(), article.articleId(), branch, "anchor", null)).targetNode();
        String original = "{\"nodeData\":{\"id\":\"root\",\"topic\":\"原文\",\"children\":[]}}";
        String instance = UUID.randomUUID().toString();
        ArticleCanvas.DraftReceipt draft = canvases.saveDraft(actor, new CommandMeta("ai-draft", "trace"), new ArticleCanvas.SaveDraft(article.scope(), article.articleId(), branch,
                position, instance, null, 0, new ArticleCanvas.Source("mindmap", "保留标题", original, ArticleCanvasAiSource.digest(original), 1))).value();
        ArticleCanvasAi.TargetRef target = new ArticleCanvasAi.TargetRef(article.scope(), article.articleId(), branch);
        ArticleCanvasAi.DraftRef draftRef = new ArticleCanvasAi.DraftRef(draft.canvasDraftId(), draft.canvasDraftVersion(), instance, draft.sourceDigest(), position);
        ExecutionContext execution = new ExecutionContext("prepare-context", "trace", new ExecutionAuthorization(
                new ExecutionPrincipal(actor.principal().subjectId(), "author", ExecutionPrincipal.Kind.USER), article.scope().tenantId(), article.scope().workspaceId(), Set.of("ai:invoke", "ai:read"), "grant"),
                clock.instant().plusSeconds(120), null, "budget", "release", "ai-original-key");
        ArticleAiExecutionContext contexts = mock(ArticleAiExecutionContext.class);
        when(contexts.prepare(any(), any(), any(), any(), any(), any(), anyString(), any())).thenAnswer(call -> call.<Function<ExecutionContext, Mono<?>>>getArgument(7).apply(execution));
        when(contexts.prepare(any(), any(), any(), any(), any(), any(), anyString(), any(), any())).thenAnswer(call -> call.<Function<ExecutionContext, Mono<?>>>getArgument(8).apply(execution));
        PreparedActionService platform = mock(PreparedActionService.class);
        JsonMapper json = JsonMapper.builder().build();
        when(platform.prepare(any(), any())).thenAnswer(call -> {
            PreparedActionService.Intent intent = call.getArgument(0);
            String materialId = intent.target().rangeRef().substring("canvas-material-".length());
            ArticleCanvasAiStore.Material material = store.material(target, actor.principal().subjectId(), materialId).orElseThrow();
            return Mono.just(new PreparedActionService.Preview("prepare-" + materialId, execution.deadline(),
                    new ActionConfigurations.Active(ActionConfigurations.Selection.SYSTEM_DEFAULT, new DefinitionRef("action", "canvas-mindmap-generate", "1"), null, true),
                    "a".repeat(64), List.of(new PreparedActionService.Material(ContextSnapshot.Origin.USER_SELECTED,
                    new SourceRef("citation", intent.target(), material.inputDigest()), material.inputJson().length(), material.inputJson())), List.of(), 100, new Money(BigDecimal.ONE, Currency.getInstance("USD"))));
        });
        AtomicBoolean accepted = new AtomicBoolean();
        AcceptedExecution receipt = new AcceptedExecution("invocation", AcceptedExecution.Kind.INVOCATION, clock.instant());
        when(platform.receipt(anyString(), any())).thenAnswer(call -> accepted.get() ? Mono.just(receipt) : Mono.empty());
        when(platform.submitPrepared(anyString(), any(), any())).thenAnswer(call -> {
            call.<Runnable>getArgument(2).run();
            accepted.set(true);
            return Mono.just(receipt);
        });
        when(platform.result(eq("invocation"), any())).thenReturn(Mono.just(new PreparedActionService.Result("invocation",
                new DefinitionRef("action", "canvas-mindmap-generate", "1"), new DefinitionRef("schema", "article-canvas-tree", "1"), "b".repeat(64), List.of(), PreparedActionService.Status.VALID,
                new PreparedActionService.StructuredData(json.readTree("{\"status\":\"READY\",\"summary\":\"已生成\",\"data\":{\"schemaVersion\":1,\"root\":{\"id\":\"root\",\"topic\":\"新图\",\"children\":[]}}}")), null)));
        ExecutionControl control = mock(ExecutionControl.class);
        Invocation invocation = mock(Invocation.class);
        AtomicReference<Invocation.State> state = new AtomicReference<>(Invocation.State.SUCCEEDED);
        when(invocation.state()).thenAnswer(call -> state.get());
        when(control.status(anyString(), any())).thenReturn(Mono.just(invocation));
        ArticleCanvasAiService service = new ArticleCanvasAiService(store, canvases, writing, mock(ArticleAiContextAdapter.class), commands, tx, contexts, platform, control,
                new NewAiProperties(true, null, "release", null, null), clock, true);
        service.close(); // 本测试由读取原回执明确推进，后台线程不参与确定性断言。
        ArticleCanvasAi.Prepare input = new ArticleCanvasAi.Prepare(target, draftRef, "mindmap", "GENERATE", "生成采购流程", new ArticleCanvasAi.Basis("EMPTY", null, null),
                new ArticleCanvasAi.Selection("WHOLE", null, List.of(), null), null, 0, null, new ArticleCanvasAi.History("NONE", null, 0), List.of(),
                new DefinitionRef("capability", "text", "1"), new DefinitionRef("binding", "model", "1"), "budget", 16000, 4096, 120);
        ArticleCanvasAi.Prepared prepared = service.prepare(actor, null, input).block(Duration.ofSeconds(5));
        assertNotNull(prepared);
        assertTrue(prepared.materials().path("history").isEmpty());
        ArticleCanvasAi.Submit submit = new ArticleCanvasAi.Submit(target, prepared.prepareId(), prepared.contentDigest(), 0);
        ArticleCanvasAi.Operation queued = service.submit(actor, submit, "submit-original").block().value();
        assertEquals(queued, service.submit(actor, submit, "submit-original").block().value());
        assertEquals(1, store.pending().size());
        verify(platform, never()).submitPrepared(anyString(), any(), any());
        ArticleCanvasAi.Query query = new ArticleCanvasAi.Query(target, null, "submit-original", null, null, null, null);
        ArticleCanvasAi.Operation completed = service.receipt(actor, UsernamePasswordAuthenticationToken.authenticated("author", null, List.of()), query).block();
        assertEquals("READY", completed.turn().candidateState());
        assertEquals("SUCCEEDED", completed.turn().executionState());
        assertEquals(0, store.pending().size());
        assertEquals(queued.threadVersion() + 1, completed.threadVersion());
        assertEquals(completed.turn().candidateId(), service.receipt(actor, null, query).block().turn().candidateId());
        verify(platform, times(1)).submitPrepared(anyString(), any(), any());
        ArticleCanvasAiStore.Candidate candidate = store.candidate(target, actor.principal().subjectId(), completed.turn().candidateId()).orElseThrow();
        assertTrue(store.candidate(target, "other-subject", candidate.id()).isEmpty());
        assertEquals(branch.revisionNo(), writing.get(actor, article).article().revisionNo());
        ArticleCanvasAi.Adopt adopt = new ArticleCanvasAi.Adopt(target, candidate.id(), candidate.resultDigest(), candidate.sourceDigest(), "APPLY_DRAFT", draftRef, completed.threadVersion());
        ArticleCanvasAi.Adoption applied = service.adopt(actor, adopt, "adopt-original").block().value();
        assertEquals(applied, service.adopt(actor, adopt, "adopt-original").block().value());
        assertTrue(applied.source().contains("新图"));
        assertEquals("保留标题", canvases.get(actor, new ArticleCanvas.Location(article.scope(), article.articleId(), branch, null, draft.canvasDraftId())).source().title());
        assertEquals(applied, service.adoptionReceipt(actor, new ArticleCanvasAi.AdoptionQuery(target, "adopt-original", "adopt")).block().value());
        ArticleCanvasAi.Adoption undone = service.undo(actor, new ArticleCanvasAi.Undo(target, applied.adoptionId(), instance, applied.canvasDraftVersion(), applied.sourceDigest()), "undo-original").block().value();
        assertEquals(original, undone.source());
        assertFalse(undone.undoAvailable());
        assertEquals(branch.revisionNo(), writing.get(actor, article).article().revisionNo());
        assertThrows(ArticleFailure.class, () -> service.adopt(actor, adopt, "stale-adoption").block());
        ArticleCanvasAi.DraftRef restoredDraft = new ArticleCanvasAi.DraftRef(undone.canvasDraftId(), undone.canvasDraftVersion(), instance, undone.sourceDigest(), position);
        ArticleCanvasAi.Prepared cancellation = service.prepare(actor, null, request(input, restoredDraft, null, 0, null, "测试取消")).block();
        accepted.set(false);
        ArticleCanvasAi.Operation toCancel = service.submit(actor, new ArticleCanvasAi.Submit(target, cancellation.prepareId(), cancellation.contentDigest(), 0), "cancel-before-admit").block().value();
        service.cancel(actor, new ArticleCanvasAi.Cancel(target, toCancel.turn().id(), toCancel.threadVersion()), "cancel-command").block();
        assertEquals("CANCELLED", service.receipt(actor, null, query(target, "cancel-before-admit")).block().turn().executionState());
        verify(platform, times(1)).submitPrepared(anyString(), any(), any());

        ArticleCanvasAi.Prepared unknown = service.prepare(actor, null, request(input, restoredDraft, null, 0, null, "测试未知受理状态")).block();
        service.submit(actor, new ArticleCanvasAi.Submit(target, unknown.prepareId(), unknown.contentDigest(), 0), "recover-original").block();
        when(platform.receipt(anyString(), any())).thenReturn(Mono.error(new IllegalStateException("temporary transport failure")));
        ArticleCanvasAi.Operation uncertain = service.receipt(actor, null, query(target, "recover-original")).block();
        assertEquals("UNKNOWN", uncertain.turn().executionState());
        assertNotNull(store.thread(target, actor.principal().subjectId(), uncertain.threadId(), false).orElseThrow().activeTurnId());
        assertEquals(CANVAS_AI_THREAD_BUSY, assertThrows(ArticleFailure.class, () -> service.prepare(actor, null,
                request(input, restoredDraft, uncertain.threadId(), uncertain.threadVersion(), uncertain.turn().id(), "不应重复发起")).block()).code());
        when(platform.receipt(anyString(), any())).thenAnswer(call -> accepted.get() ? Mono.just(receipt) : Mono.empty());
        state.set(Invocation.State.RUNNING);
        ArticleCanvasAi.Operation running;
        try (ArticleCanvasAiService restarted = new ArticleCanvasAiService(new ArticleCanvasAiStore(persistence), canvases, writing,
                mock(ArticleAiContextAdapter.class), commands, tx, contexts, platform, control,
                new NewAiProperties(true, null, "release", null, null), clock, true)) {
            restarted.close();
            running = restarted.receipt(actor, null, query(target, "recover-original")).block();
        }
        assertEquals("RUNNING", running.turn().executionState());
        service.cancel(actor, new ArticleCanvasAi.Cancel(target, running.turn().id(), running.threadVersion()), "cancel-accepted").block();
        when(control.request(any(), any())).thenReturn(Mono.just(mock(com.arte.ainew.pojo.execution.ControlReceipt.class)));
        state.set(Invocation.State.CANCELLED);
        assertEquals("CANCELLED", service.receipt(actor, null, query(target, "recover-original")).block().turn().executionState());
        assertTrue(store.pending().isEmpty());
        verify(platform, times(2)).submitPrepared(anyString(), any(), any());

        when(platform.result(eq("invocation"), any())).thenReturn(Mono.just(new PreparedActionService.Result("invocation",
                new DefinitionRef("action", "canvas-mindmap-generate", "1"), new DefinitionRef("schema", "article-canvas-tree", "1"), "d".repeat(64), List.of(), PreparedActionService.Status.VALID,
                new PreparedActionService.StructuredData(json.readTree("{\"status\":\"NEEDS_INPUT\",\"question\":\"使用哪个业务场景？\",\"options\":[\"采购\"]}")), null)));
        accepted.set(false);
        state.set(Invocation.State.SUCCEEDED);
        ArticleCanvasAi.Prepared question = service.prepare(actor, null, request(input, restoredDraft, null, 0, null, "生成业务图")).block();
        service.submit(actor, new ArticleCanvasAi.Submit(target, question.prepareId(), question.contentDigest(), 0), "question-original").block();
        ArticleCanvasAi.Operation asks = service.receipt(actor, null, query(target, "question-original")).block();
        assertEquals("NEEDS_INPUT", asks.turn().candidateState());
        assertNull(asks.turn().candidateId());
        ArticleCanvasAi.Prepared clarified = service.prepare(actor, null, request(input, restoredDraft, asks.threadId(), asks.threadVersion(), asks.turn().id(), "采购")).block();
        assertEquals("生成业务图", clarified.materials().path("clarification").path("originalInstruction").asString());
        assertEquals("采购", clarified.materials().path("clarification").path("answer").asString());
        assertTrue(clarified.materials().path("history").isEmpty());

        long latestThread = store.thread(target, actor.principal().subjectId(), completed.threadId(), false).orElseThrow().version();
        ArticleCanvasAi.Adoption fork = service.adopt(actor, new ArticleCanvasAi.Adopt(target, candidate.id(), candidate.resultDigest(), candidate.sourceDigest(),
                "NEW_DRAFT", restoredDraft, latestThread), "new-canvas-from-candidate").block().value();
        assertNotEquals(restoredDraft.canvasDraftId(), fork.canvasDraftId());
        assertEquals(branch.revisionNo(), writing.get(actor, article).article().revisionNo());
        permission.set(false);
        assertEquals(NOT_FOUND, assertThrows(ArticleFailure.class, () -> service.adoptionReceipt(actor, new ArticleCanvasAi.AdoptionQuery(target, "adopt-original", "adopt")).block()).code());
        permission.set(true);
    }

    private static ArticleCanvasAi.Query query(ArticleCanvasAi.TargetRef target, String key) {
        return new ArticleCanvasAi.Query(target, null, key, null, null, null, null);
    }

    private static ArticleCanvasAi.Prepare request(ArticleCanvasAi.Prepare original, ArticleCanvasAi.DraftRef draft, String thread, long version, String parent, String instruction) {
        return new ArticleCanvasAi.Prepare(original.target(), draft, original.canvasType(), original.task(), instruction, original.basis(), original.selection(),
                thread, version, parent, original.history(), original.references(), original.capability(), original.binding(), original.budgetRef(), original.maxInputTokens(), original.maxOutputTokens(), original.timeoutSeconds());
    }
}
