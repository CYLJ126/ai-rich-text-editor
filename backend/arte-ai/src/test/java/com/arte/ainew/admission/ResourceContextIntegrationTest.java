package com.arte.ainew.admission;

import com.arte.ainew.api.entry.ActionConfigurations.*;
import com.arte.ainew.api.entry.*;
import com.arte.ainew.application.context.ResourceContexts;
import com.arte.ainew.application.entry.*;
import com.arte.ainew.application.entry.ActionTemplateRenderer.InvalidTemplate;
import com.arte.ainew.application.execution.DefaultExecutionControl;
import com.arte.ainew.application.execution.DefaultExecutionEventService;
import com.arte.ainew.application.execution.GenerationDispatcher;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.application.tool.chat.ToolChatInputs;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionEvent;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.config.NewAiExecutionProperties;
import com.arte.ainew.context.ExecutionRuntimeContext;
import com.arte.ainew.persistence.jdbc.JdbcActionConfigurationStore;
import com.arte.ainew.persistence.jdbc.JdbcPreparedActionStore;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.pojo.context.ContextRequest;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.conversation.Conversation;
import com.arte.ainew.pojo.entry.EntryRequests;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationResult;
import com.arte.ainew.pojo.execution.OutboxMessage;
import com.arte.ainew.pojo.execution.Usage;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.generation.GenerationSignal;
import com.arte.ainew.pojo.generation.ModelResult;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.adapter.ResourceContextAdapter;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.pojo.value.StructuredValue;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

public class ResourceContextIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final ResourceVersionRef TARGET = reference("target", "node:0:4");
    private static final ResourceVersionRef EXPLAIN_TARGET = reference("explain-target", "node:0:3");
    private static final ResourceVersionRef REFERENCE = reference("reference", "node:0:700");
    private static final ResourceVersionRef WHOLE = reference("reference", null);

    private static final DefinitionRef LABELS = new DefinitionRef("action", "note-labels", "1");
    private static final ResourceVersionRef NOTE = new ResourceVersionRef("note", "note-a", "1", null, null,
            CanonicalJson.sha256("一份独立笔记"));
    private static final DefinitionRef CONTINUE = new DefinitionRef("action", "continue", "2");
    private static final ResourceVersionRef BEFORE = reference("before", "node:0:708");
    private static final ResourceVersionRef AFTER = reference("after", "node:0:708");

    private final MutableSource source = new MutableSource();
    private AdmissionFixture fixture;
    private Scheduler scheduler;
    private JdbcTemplate jdbc;
    private JdbcDataSource db;

    @BeforeEach
    public void setup() {
        db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("arte-ai-new-ddl-mysql.sql")).execute(db);
        scheduler = Schedulers.newBoundedElastic(4, 64, "source-test");
        jdbc = new JdbcTemplate(db);
        fixture = new AdmissionFixture(db, scheduler);
        fixture.authorization.resourceContexts(new ResourceContexts(List.of(source)));
        fixture.initializeBudget("alice");
    }

    @AfterEach
    public void close() {
        jdbc.execute("DROP ALL OBJECTS");
        scheduler.dispose();
    }

    @Test
    public void actualUserMessageContainsExactTargetAndOnlyTheIncludedReference() {
        var current = fixture.context("alice", "source-snapshot");
        var draft = fixture.chatRequest("unused", 0, "question", current);
        var binding = fixture.catalog.resolve(AdmissionFixture.BINDING, AdmissionFixture.CAP, current).block(WAIT);
        var request = new ContextRequest(draft.context().messages(), null, List.of(), List.of(REFERENCE, TARGET), TARGET,
                new ContextBudget(1024, 360, 128, 0));
        ContextSnapshot snapshot = fixture.contexts.assemble(request, binding, current).block(WAIT);
        assertEquals(2, snapshot.fragments().size());
        var target = snapshot.fragments().getFirst();
        var reference = snapshot.fragments().getLast();
        assertEquals(ContextSnapshot.Origin.TARGET, target.origin());
        assertEquals("目标🙂", target.text());
        assertEquals(CanonicalJson.sha256(target.text()), target.source().excerptDigest());
        assertTrue(reference.truncated());
        assertTrue(source.text(REFERENCE).startsWith(reference.text()));
        assertEquals(reference.source().citationId(), snapshot.truncations().getFirst().selectionId());
        assertEquals(3, snapshot.messages().getFirst().content().size());
        assertEquals(ChatMessage.Role.USER, snapshot.messages().getFirst().role());
        assertTrue(((ChatMessage.Text) snapshot.messages().getFirst().content().get(1)).text().contains("目标🙂"));
        var full = new ContextRequest(request.messages(), null, List.of(), List.of(WHOLE), null, request.budget());
        assertEquals(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED,
                assertThrows(AdmissionException.class, () -> fixture.contexts.assemble(full, binding, current).block(WAIT)).getResultCode());
        fixture.authorization.resourceContexts(ResourceContexts.EMPTY);
        assertThrows(AccessDeniedException.class, () -> fixture.contexts.assemble(request, binding, current).block(WAIT));
    }

    @Test
    public void explainSendsTheSelectedNameAndExplicitlyIdentifiesTheTextField() {
        var current = fixture.context("alice", "explain-selection");
        var base = action(current);
        var explanation = new DefinitionRef("action", "explain", "2");
        var request = new EntryRequests.Action(explanation, new StructuredValue.ObjectValue(Map.of()),
                EXPLAIN_TARGET, List.of(), base.capability(), base.binding(), base.maxInputTokens(),
                base.maxOutputTokens(), base.options());
        var actions = new DefaultAiActionService(fixture.authorization, fixture.catalog, fixture.contexts, fixture.coordinator);
        var accepted = actions.execute(request, current).block(WAIT);

        dispatch(accepted, call -> {
            var input = call.request().input();
            var parts = input.messages().getLast().content();
            assertEquals(explanation, input.action());
            assertEquals(2, parts.size());
            assertTrue(((ChatMessage.Text) parts.getFirst()).text().contains("以该条目的 text 文字为解读对象"));
            assertTrue(((ChatMessage.Text) parts.getLast()).text().contains("\"text\":\"吴昌硕\""));
            return Flux.just(result(input.sources().getFirst()));
        });
        assertEquals(Invocation.State.SUCCEEDED, invocation(accepted).state());
    }

    @Test
    public void receiptAndActualResultRemainBoundToTheSourceAfterAdmissionAndHistoryReuse() {
        var current = fixture.context("alice", "new-action");
        var action = action(current);
        var actions = new DefaultAiActionService(fixture.authorization, fixture.catalog, fixture.contexts, fixture.coordinator);
        var receipts = new DefaultExecutionReceiptService(fixture.authorization, fixture.conversations, fixture.executions);
        var digest = actions.requestDigest(action, current).block(WAIT);
        source.deniedTransaction = ResourceContextAdapter.Purpose.ADMISSION;
        assertThrows(AccessDeniedException.class, () -> actions.execute(action, current).block(WAIT));
        assertEquals(0, count("arte_ai_context_snapshot"));
        assertEquals(0, count("arte_ai_invocation"));

        source.deniedTransaction = null;
        var accepted = actions.execute(action, current).block(WAIT);
        var query = new ExecutionReceiptService.Query(AdmissionFixture.CAP, action.action(), null, current.idempotencyKey(), digest);
        var read = fixture.context("alice", "read-receipt");
        assertEquals(accepted, receipts.find(query, read).block(WAIT));
        assertNull(receipts.find(query, fixture.context("bob", "other-owner")).block(WAIT));
        var mismatch = new ExecutionReceiptService.Query(query.capability(), query.action(), null, query.operationKey(), "0".repeat(64));
        assertEquals(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT,
                assertThrows(AdmissionException.class, () -> receipts.find(mismatch, read).block(WAIT)).getResultCode());

        dispatch(accepted, call -> {
            assertEquals(action.action(), call.request().input().action());
            assertEquals(1, call.request().input().sources().size());
            assertTrue(call.request().input().messages().getLast().content().stream().anyMatch(part ->
                    part instanceof ChatMessage.Text text && text.text().contains("目标🙂")));
            return Flux.just(result(call.request().input().sources().getFirst()));
        });
        var reader = new DefaultExecutionEventService(fixture.authorization, fixture.executions, fixture.executions, fixture.payloads);
        assertEquals(Invocation.State.SUCCEEDED, invocation(accepted).state());
        var result = (InvocationResult.Generation) reader.result(accepted.executionId(), read).block(WAIT);
        assertEquals(1, result.value().sources().size());

        source.denied = ResourceContextAdapter.Purpose.REPLAY;
        assertThrows(AccessDeniedException.class, () -> receipts.find(query, read).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> reader.replay(new ExecutionEvent.Cursor(accepted.executionId(), 0), 20, read).block(WAIT));
        assertThrows(AdmissionException.class, () -> reader.result(accepted.executionId(), read).block(WAIT));
        assertThrows(AccessDeniedException.class, () -> fixture.contexts.find(invocation(accepted).contextSnapshotId(), read).block(WAIT));
    }

    @Test
    public void followUpCarriesPriorSourcesEvenWhenNoNewMaterialIsSelected() {
        Conversation conversation = fixture.conversations.create("资料会话", null, List.of(), fixture.context("alice", "create")).block(WAIT);
        var context = fixture.context("alice", "question-with-source");
        var request = fixture.chatRequest(conversation.conversationId(), 0, "原问题", context);
        var withSource = new ContextRequest(request.context().messages(), null, List.of(), List.of(TARGET), null, request.context().budget());
        var accepted = fixture.chat.submit(new EntryRequests.Chat(conversation.conversationId(), 0, null, null, withSource,
                request.capability(), request.binding(), request.generationOptions(), request.options()), context).block(WAIT);
        assertEquals(request.context().messages().getFirst(), fixture.conversations.turn(conversation.conversationId(),
                invocation(accepted).conversation().turnId(), fixture.context("alice", "turn")).block(WAIT).userMessage());
        dispatch(accepted, call -> Flux.just(result(call.request().input().sources().getFirst())));
        var next = fixture.context("alice", "next");
        var followUp = fixture.chatRequest(conversation.conversationId(), 1, "继续", next);
        source.denied = ResourceContextAdapter.Purpose.HISTORY;
        assertThrows(AccessDeniedException.class, () -> fixture.chat.submit(followUp, next).block(WAIT));
        source.denied = null;
        var continued = fixture.chat.submit(followUp, next).block(WAIT);
        var generation = (GenerationRequest) invocation(continued).request().input();
        assertEquals(((GenerationRequest) invocation(accepted).request().input()).sources(), generation.sources());
        assertEquals(3, generation.messages().size());
        ContextSnapshot persisted = fixture.contexts.find(invocation(continued).contextSnapshotId(), next).block(WAIT);
        assertEquals(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED, assertThrows(AdmissionException.class,
                () -> ToolChatInputs.snapshot(persisted.snapshotId(), persisted, persisted.messages(), null,
                        persisted.createdAt(), fixture.properties.limits())).getResultCode());
        assertFalse(generation.messages().stream().flatMap(message -> message.content().stream()).anyMatch(part ->
                part instanceof ChatMessage.Text text && text.text().contains("目标🙂")));

        source.denied = ResourceContextAdapter.Purpose.EXTERNAL_SEND;
        var called = new AtomicInteger();
        dispatch(continued, call -> {
            called.incrementAndGet();
            return Flux.empty();
        });
        assertEquals(0, called.get());
        assertEquals(Invocation.State.FAILED, invocation(continued).state());
    }

    @Test
    public void invalidCitationAndTransactionalDispatchDenialCannotReachAResult() {
        var current = fixture.context("alice", "invalid-citation");
        var actions = new DefaultAiActionService(fixture.authorization, fixture.catalog, fixture.contexts, fixture.coordinator);
        var accepted = actions.execute(action(current), current).block(WAIT);
        dispatch(accepted, call -> {
            SourceRef actual = call.request().input().sources().getFirst();
            return Flux.just(result(new SourceRef(actual.citationId(), actual.resource(), "0".repeat(64))));
        });
        assertNull(invocation(accepted).result());
        assertNotEquals(Invocation.State.SUCCEEDED, invocation(accepted).state());

        var next = fixture.context("alice", "dispatch-denied");
        var blocked = actions.execute(action(next), next).block(WAIT);
        source.deniedTransaction = ResourceContextAdapter.Purpose.DISPATCH;
        dispatch(blocked, call -> {
            fail("Revoked sources must not be sent");
            return Flux.empty();
        });
        assertEquals(Invocation.State.FAILED, invocation(blocked).state());
        assertNull(invocation(blocked).activeAttemptId());
    }

    @Test
    public void sharedPreviewPinsManagedMaterialAndExcludesDependentHistoryAsWholeTurns() {
        new ResourceDatabasePopulator(new ClassPathResource("arte-ai-chat-command-migration.sql")).execute(db);
        var store = new com.arte.ainew.persistence.mybatis.JdbcChatCommandStore(db, fixture.codec, scheduler);
        fixture.executions.withChatCommandGate(store);
        var results = new com.arte.ainew.application.entry.DefaultChatResultEvidenceService(fixture.conversations, fixture.authorization,
                fixture.executions, fixture.payloads, null);
        fixture.contexts.chatResults(results);
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("gateway", new ModelGateway() {
            public boolean supportsTextChat(com.arte.ainew.pojo.control.ResolvedBinding binding,
                                            com.arte.ainew.pojo.control.ConnectionDefinition connection) {
                return true;
            }

            public Flux<GenerationSignal> generate(com.arte.ainew.pojo.execution.GatewayCall<GenerationRequest> call) {
                throw new AssertionError("Preflight cannot dispatch");
            }
        });
        var service = new com.arte.ainew.application.entry.ChatCommandService(store, null, fixture.conversations, fixture.chat,
                fixture.coordinator, beans.getBeanProvider(com.arte.ainew.application.tool.chat.ToolChatService.class),
                beans.getBeanProvider(com.arte.ainew.application.tool.chat.ToolSetService.class),
                beans.getBeanProvider(com.arte.ainew.spi.assistant.AssistantContextAccess.class), fixture.authorization,
                fixture.catalog.admissionGuard(), fixture.catalog.entitlementAdapter(), fixture.catalog.readAdapter(), fixture.catalog.policyProvider(),
                beans.getBeanProvider(ModelGateway.class), null, scheduler, fixture.executions, Clock.systemUTC(), fixture.properties.limits(), true);
        var current = fixture.context("alice", "shared-create");
        String conversation = fixture.conversations.create("shared resources", null, List.of(), current).block(WAIT).conversationId();
        var selection = new com.arte.ainew.pojo.context.ResourceSelection("article", TARGET.resourceId(), TARGET.version(),
                null, null, TARGET.rangeRef(), null);
        var initial = intent(conversation, 0, "source question", List.of(selection), ContextRequest.HistoryMode.DEFAULT, null);
        var preview = service.preflight(initial, null, current).block(WAIT);
        assertEquals(List.of(TARGET), preview.materials().resolved());
        assertEquals(1, preview.materials().included().size());
        assertTrue(preview.canRemember());
        assertEquals(0, count("arte_ai_invocation"));
        var first = service.send(initial, preview.confirmation(), com.arte.ainew.pojo.entry.ChatCommands.Confirmation.REMEMBER,
                "shared-source", null, current).block(WAIT);
        var firstReceipt = new AcceptedExecution(first.executionId(), first.kind(), first.acceptedAt());
        dispatch(firstReceipt, call -> Flux.just(result(call.request().input().sources().getFirst())));
        var query = new com.arte.ainew.api.entry.ChatResultEvidenceService.Query(conversation, first.turnId(),
                com.arte.ainew.pojo.conversation.AnswerCandidate.invocation(first.executionId()));
        var evidence = results.find(query, current).block(WAIT);
        assertEquals(com.arte.ainew.api.entry.ChatResultEvidenceService.Adoption.ELIGIBLE, evidence.adoption());
        assertEquals("建议", evidence.text());

        long version = fixture.conversations.find(conversation, current).block(WAIT).version();
        var sameRange = service.preflight(intent(conversation, version, "same reference", List.of(selection),
                ContextRequest.HistoryMode.DEFAULT, null), null, current).block(WAIT);
        assertTrue(sameRange.canReuse());
        var differentRange = new com.arte.ainew.pojo.context.ResourceSelection("article", TARGET.resourceId(), TARGET.version(),
                null, null, "node:0:1", null);
        assertFalse(service.preflight(intent(conversation, version, "different reference", List.of(differentRange),
                ContextRequest.HistoryMode.DEFAULT, null), null, current).block(WAIT).canReuse());
        var rewrite = new com.arte.ainew.pojo.context.ResultSelection(query, evidence.result());
        var rewriteIntent = intent(conversation, version, "rewrite only", List.of(), ContextRequest.HistoryMode.NONE, rewrite);
        var rewritten = service.preflight(rewriteIntent, null, current).block(WAIT);
        assertEquals(rewrite, rewritten.materials().rewriteSource());
        assertEquals(evidence.sources(), rewritten.materials().included());
        var second = service.send(rewriteIntent, rewritten.confirmation(), com.arte.ainew.pojo.entry.ChatCommands.Confirmation.ONCE,
                "shared-rewrite", null, current).block(WAIT);
        var secondReceipt = new AcceptedExecution(second.executionId(), second.kind(), second.acceptedAt());
        dispatch(secondReceipt, call -> {
            assertEquals(1, call.request().input().messages().size());
            assertTrue(call.request().input().messages().getFirst().content().contains(
                    com.arte.ainew.application.support.TextInputs.rewritePart(evidence.text())));
            return Flux.just(result(call.request().input().sources().getFirst()));
        });
        var completedRewrite = invocation(secondReceipt);
        assertEquals(Invocation.State.SUCCEEDED, completedRewrite.state(), completedRewrite.toString());
        version = fixture.conversations.find(conversation, current).block(WAIT).version();
        source.denied = ResourceContextAdapter.Purpose.HISTORY;
        var excluded = service.preflight(intent(conversation, version, "exclude", List.of(), ContextRequest.HistoryMode.EXCLUDE_MANAGED, null),
                null, current).block(WAIT);
        assertTrue(excluded.historyTurnIds().isEmpty());
        assertTrue(excluded.materials().included().isEmpty());
        assertEquals(2, excluded.materials().excludedHistory());
        assertFalse(excluded.canRemember());
        var without = service.preflight(intent(conversation, version, "none", List.of(), ContextRequest.HistoryMode.NONE, null),
                null, current).block(WAIT);
        assertTrue(without.historyTurnIds().isEmpty());
        assertEquals(0, without.materials().excludedHistory());
    }

    @Test
    public void preparedContinuationSendsPreviewedMaterialsAndOnlyExposesTypedText() {
        var features = preparedActions();
        var preparing = fixture.context("alice", null);
        var preview = features.service().prepare(continuation(), preparing).block(WAIT);
        assertEquals(CONTINUE, preview.action().definitionRef());
        assertEquals(3, preview.materials().size());
        assertEquals(2, preview.truncations().size());
        var before = preview.materials().get(1);
        var after = preview.materials().get(2);
        assertTrue(source.text(BEFORE).endsWith(before.excerpt()));
        assertTrue(source.text(AFTER).startsWith(after.excerpt()));
        assertTrue(before.includedCharacters() > after.includedCharacters());
        assertEquals(0, count("arte_ai_invocation"));
        assertEquals(0, count("arte_ai_context_snapshot"));

        var context = fixture.context("alice", "prepared");
        assertNull(features.service().receipt(preview.prepareId(), context).block(WAIT));
        source.deniedTransaction = ResourceContextAdapter.Purpose.ADMISSION;
        assertThrows(AccessDeniedException.class, () -> features.service().submitPrepared(preview.prepareId(), context).block(WAIT));
        assertEquals(0, count("arte_ai_invocation"));
        assertNotNull(features.tickets().find(AdmissionFixture.owner("alice-id"), preview.prepareId()).orElseThrow().snapshot());
        source.deniedTransaction = null;
        var accepted = features.service().submitPrepared(preview.prepareId(), context).block(WAIT);
        assertEquals(accepted, features.service().receipt(preview.prepareId(), context).block(WAIT));
        assertNull(features.tickets().find(AdmissionFixture.owner("alice-id"), preview.prepareId()).orElseThrow().snapshot());
        assertEquals(PreparedActionService.Status.PENDING, features.service().result(accepted.executionId(), context).block(WAIT).status());
        var snapshot = fixture.payloads.find(AdmissionFixture.owner("alice-id"), preview.prepareId()).block(WAIT);
        assertEquals(preview.contentDigest(), snapshot.contentDigest());

        dispatch(accepted, call -> {
            var generation = call.request().input();
            assertEquals(CONTINUE, generation.action());
            assertEquals(snapshot.messages(), generation.messages());
            assertEquals(snapshot.sources(), generation.sources());
            assertEquals(ChatMessage.Role.SYSTEM, generation.messages().getFirst().role());
            assertTrue(((ChatMessage.Text) generation.messages().getFirst().content().getFirst()).text().contains("3–8"));
            var user = ((ChatMessage.Text) generation.messages().getLast().content().getFirst()).text();
            assertTrue(user.contains("{{@task.target_chars@}}"));
            assertTrue(user.contains("目标🙂"));
            return Flux.just(writingResult("  " + CanonicalJson.encode(Map.of("text", "新内容\n下一段"))));
        });
        assertEquals(Invocation.State.SUCCEEDED, invocation(accepted).state());
        var result = features.service().result(accepted.executionId(), context).block(WAIT);
        assertEquals(PreparedActionService.Status.VALID, result.status());
        assertEquals(WritingActionDefinition.OUTPUT_SCHEMA, result.schemaRef());
        assertEquals(snapshot.sources(), result.sources());
        assertEquals(invocation(accepted).result().contentDigest(), result.resultDigest());
        assertEquals("新内容\n下一段", ((PreparedActionService.WritingText) result.value()).text());
    }

    @Test
    public void preparedActionReplaysAfterVersionSwitchAndExpiryButRejectsADifferentTicketOrKey() {
        var features = preparedActions();
        var runtime = fixture.context("alice", "same-key");
        var first = features.service().prepare(continuation(), runtime).block(WAIT);
        var second = features.service().prepare(continuation(), runtime).block(WAIT);
        var unused = features.service().prepare(continuation(), runtime).block(WAIT);
        var accepted = features.service().submitPrepared(first.prepareId(), runtime).block(WAIT);
        assertRejected(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT, features.service().submitPrepared(second.prepareId(), runtime));
        assertRejected(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT, features.service().submitPrepared(first.prepareId(), fixture.context("alice", "other-key")));
        assertRejected(ResultCodeEnum.AI_CONTEXT_EXPIRED_OR_INVALID, features.service().submitPrepared(first.prepareId(), fixture.context("bob", "same-key")));

        var scope = new Scope("tenant", "workspace");
        var saved = features.configurations().save(ALICE_CONFIG, scope, "continue", "save",
                new Save("0", CONTINUE, null, null, Map.of("maxCharacters", JsonNodeFactory.instance.numberNode(7)))).block(WAIT);
        features.configurations().activate(ALICE_CONFIG, scope, "continue", "activate",
                new Activate("1", Selection.PERSONAL, saved.savedRevision().ref())).block(WAIT);
        assertRejected(ResultCodeEnum.AI_VERSION_CONFLICT, features.service().submitPrepared(unused.prepareId(), fixture.context("alice", "new-key")));
        var replay = fixture.context("alice", "same-key");
        assertEquals(accepted, features.service().submitPrepared(first.prepareId(), replay).block(WAIT));
        jdbc.update("UPDATE arte_ai_action_preparation SET expires_ms = 0");
        assertEquals(accepted, features.service().submitPrepared(first.prepareId(), replay).block(WAIT));
        assertRejected(ResultCodeEnum.AI_CONTEXT_EXPIRED_OR_INVALID,
                features.service().submitPrepared(unused.prepareId(), fixture.context("alice", "expired-key")));
        var fresh = features.service().prepare(continuation(), fixture.context("alice", "fresh")).block(WAIT);
        assertEquals(saved.savedRevision().ref(), fresh.action().ref());
        assertEquals(2, count("arte_ai_action_preparation"));
        assertEquals(1, count("arte_ai_invocation"));

        dispatch(accepted, call -> Flux.just(writingResult("{\"text\":\"原始结果\"}")));
        var rerun = fixture.context("alice", "rerun-exact");
        var repeated = features.service().prepareRepeat(accepted.executionId(), rerun).block(WAIT);
        assertEquals(first.contentDigest(), repeated.contentDigest());
        assertEquals(first.action(), repeated.action()); // 显式按原输入复跑，个人生效版本已切换。
        assertNotEquals(first.prepareId(), repeated.prepareId());
        var repeatedReceipt = features.service().submitPrepared(repeated.prepareId(), rerun).block(WAIT);
        assertNotEquals(accepted.executionId(), repeatedReceipt.executionId());
    }

    @Test
    public void concurrentPreparedSubmissionsReturnOneReceiptAndRejectAnotherTicketForTheSameKey() {
        var features = preparedActions();
        var first = fixture.context("alice", "concurrent");
        var second = fixture.context("alice", "concurrent");
        var preview = features.service().prepare(continuation(), first).block(WAIT);
        var both = Mono.zip(features.service().submitPrepared(preview.prepareId(), first),
                features.service().submitPrepared(preview.prepareId(), second)).block(WAIT);
        assertEquals(both.getT1(), both.getT2());
        assertEquals(1, count("arte_ai_invocation"));

        var next = fixture.context("alice", "concurrent-different");
        var a = features.service().prepare(continuation(), next).block(WAIT);
        var b = features.service().prepare(continuation(), next).block(WAIT);
        var different = Mono.zip(features.service().submitPrepared(a.prepareId(), next).materialize(),
                features.service().submitPrepared(b.prepareId(), fixture.context("alice", "concurrent-different")).materialize()).block(WAIT);
        assertNotEquals(different.getT1().isOnNext(), different.getT2().isOnNext());
        var error = (AdmissionException) (different.getT1().isOnError() ? different.getT1() : different.getT2()).getThrowable();
        assertEquals(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT, error.getResultCode());
        var unconsumed = different.getT1().isOnError() ? a : b;
        assertNotNull(features.tickets().find(AdmissionFixture.owner("alice-id"), unconsumed.prepareId()).orElseThrow().snapshot());
        assertEquals(2, count("arte_ai_invocation"));
    }

    @Test
    public void malformedModelOutputRemainsAResultWithoutWritableText() {
        var features = preparedActions();
        var cases = Map.of(
                "示例说明", PreparedActionService.InvalidReason.INVALID_JSON,
                "```json\n{\"text\":\"示例\"}\n```", PreparedActionService.InvalidReason.INVALID_JSON,
                "{\"text\":\"a\",\"text\":\"b\"}", PreparedActionService.InvalidReason.INVALID_JSON,
                "{\"text\":\"a\"} {}", PreparedActionService.InvalidReason.INVALID_JSON,
                "{\"text\":\"a\",\"reason\":\"b\"}", PreparedActionService.InvalidReason.SCHEMA_MISMATCH,
                "{\"text\":\" \"}", PreparedActionService.InvalidReason.SCHEMA_MISMATCH,
                "{\"text\":\"🙂🙂🙂🙂🙂🙂🙂🙂🙂\"}", PreparedActionService.InvalidReason.LIMIT_EXCEEDED);
        for (var example : cases.entrySet()) {
            var runtime = fixture.context("alice", UUID.randomUUID().toString());
            var preview = features.service().prepare(continuation(), runtime).block(WAIT);
            var accepted = features.service().submitPrepared(preview.prepareId(), runtime).block(WAIT);
            dispatch(accepted, call -> Flux.just(writingResult(example.getKey())));
            var result = features.service().result(accepted.executionId(), runtime).block(WAIT);
            assertEquals(PreparedActionService.Status.INVALID_OUTPUT, result.status(), result.toString());
            assertEquals(example.getValue(), result.reason(), result.toString());
            assertNull(result.value());
            assertNotNull(result.resultDigest());
        }
    }

    @Test
    public void partialAndMissingOutputHaveDifferentResultStates() {
        var features = preparedActions();
        var context = fixture.context("alice", "partial");
        var preview = features.service().prepare(continuation(), context).block(WAIT);
        var accepted = features.service().submitPrepared(preview.prepareId(), context).block(WAIT);
        dispatch(accepted, call -> Flux.just(writingResult("{\"text\":\"半段", false)));
        var partial = features.service().result(accepted.executionId(), context).block(WAIT);
        assertEquals(PreparedActionService.Status.INVALID_OUTPUT, partial.status());
        assertEquals(PreparedActionService.InvalidReason.INCOMPLETE, partial.reason());
        assertNull(partial.value());

        var next = fixture.context("alice", "no-output");
        var second = features.service().prepare(continuation(), next).block(WAIT);
        var denied = features.service().submitPrepared(second.prepareId(), next).block(WAIT);
        source.deniedTransaction = ResourceContextAdapter.Purpose.DISPATCH;
        dispatch(denied, call -> {
            fail("Revoked sources must not be sent");
            return Flux.empty();
        });
        var none = features.service().result(denied.executionId(), next).block(WAIT);
        assertEquals(PreparedActionService.Status.NO_RESULT, none.status());
        assertNull(none.resultDigest());
    }

    @Test
    public void disabledTaskRejectsNewExecutionAndKeepsItsSelectedRevision() {
        var features = preparedActions();
        var configs = features.configurations();
        var scope = new Scope("tenant", "workspace");
        var saved = configs.save(ALICE_CONFIG, scope, CONTINUE.id(), "save", new Save("0", CONTINUE, null, null, Map.of())).block(WAIT);
        var activated = configs.activate(ALICE_CONFIG, scope, CONTINUE.id(), "select",
                new Activate(saved.configurationVersion(), Selection.PERSONAL, saved.savedRevision().ref())).block(WAIT);
        var current = fixture.context("alice", "toggle-continue");
        var preview = features.service().prepare(continuation(), current).block(WAIT);
        var command = new Enable(activated.configurationVersion(), false);
        var disabled = configs.enable(ALICE_CONFIG, scope, CONTINUE.id(), "disable", command).block(WAIT);
        assertEquals(disabled, configs.enable(ALICE_CONFIG, scope, CONTINUE.id(), "disable", command).block(WAIT));
        assertFalse(features.service().activeTask(CONTINUE.id(), current).block(WAIT).action().enabledForUse());
        assertEquals(saved.savedRevision().ref(), disabled.active().ref());
        assertEquals(ResultCodeEnum.AI_CAPABILITY_DISABLED, assertThrows(AdmissionException.class,
                () -> features.service().prepare(continuation(), current).block(WAIT)).getResultCode());
        assertThrows(AdmissionException.class, () -> features.service().submitPrepared(preview.prepareId(), current).block(WAIT));
        var enabled = configs.enable(ALICE_CONFIG, scope, CONTINUE.id(), "enable", new Enable(disabled.configurationVersion(), true)).block(WAIT);
        assertTrue(enabled.active().enabledForUse());
        assertEquals(saved.savedRevision().ref(), enabled.active().ref());
        assertNotNull(features.service().prepare(continuation(), current).block(WAIT));
    }

    private record PreparedFeatures(PreparedActionService service, ActionConfigurationService configurations,
                                    JdbcPreparedActionStore tickets) {
    }

    private static final com.arte.ainew.spi.auth.ActionConfigurationAccess.Session ALICE_CONFIG =
            new com.arte.ainew.spi.auth.ActionConfigurationAccess.Session() {
                @Override
                public <T> T inCurrentTransaction(Scope scope, Function<ExecutionOwner, T> operation) {
                    return operation.apply(AdmissionFixture.owner("alice-id"));
                }
            };

    @Test
    public void actionCatalogSearchesAndFiltersBeforeApplyingItsPageLimit() {
        var additional = IntStream.rangeClosed(1, 21)
                .mapToObj(number -> new ActionPresetDefinition(
                        new DefinitionRef("action", "writing-" + number, "1"), "写作 " + number, Map.of(), List.of()))
                .toArray(ActionPresetDefinition[]::new);
        var configurations = preparedActions(additional).configurations();
        var scope = new Scope("tenant", "workspace");
        var first = configurations.list(ALICE_CONFIG, scope, null, " 写作 ", VersionFilter.SYSTEM_DEFAULT).block(WAIT);
        var second = configurations.list(ALICE_CONFIG, scope, first.nextCursor(), "写作", VersionFilter.SYSTEM_DEFAULT).block(WAIT);
        assertEquals(20, first.records().size());
        assertEquals(1, second.records().size());
        assertNull(second.nextCursor());
        assertEquals(21, Stream.concat(first.records().stream(), second.records().stream()).map(Summary::entryId).distinct().count());

        String entryId = second.records().getFirst().entryId();
        var definition = second.records().getFirst().active().definitionRef();
        var saved = configurations.save(ALICE_CONFIG, scope, entryId, "save-filter-test",
                new Save("0", definition, null, null, Map.of())).block(WAIT);
        configurations.activate(ALICE_CONFIG, scope, entryId, "activate-filter-test",
                new Activate("1", Selection.PERSONAL, saved.savedRevision().ref())).block(WAIT);
        var personal = configurations.list(ALICE_CONFIG, scope, null, " WRITING ", VersionFilter.PERSONAL).block(WAIT);
        assertEquals(List.of(entryId), personal.records().stream().map(Summary::entryId).toList());
        assertNull(personal.nextCursor());
        assertTrue(personal.records().getFirst().active().available());
        var detail = configurations.detail(ALICE_CONFIG, scope, entryId, "1").block(WAIT);
        assertTrue(detail.history().records().isEmpty());
        assertEquals(saved.savedRevision(), detail.activeRevision());
        assertTrue(configurations.list(ALICE_CONFIG, scope, null, null, VersionFilter.UNAVAILABLE).block(WAIT).records().isEmpty());

        jdbc.update("UPDATE arte_ai_action_configuration SET active_definition_version = '0' WHERE active_preset_id IS NOT NULL");
        var unavailable = configurations.list(ALICE_CONFIG, scope, null, null, VersionFilter.UNAVAILABLE).block(WAIT);
        assertEquals(List.of(entryId), unavailable.records().stream().map(Summary::entryId).toList());
        assertFalse(unavailable.records().getFirst().active().available());
    }

    @Test
    public void nonArticleResourceUsesARegisteredListSchemaAndRetainsItsResponseOrder() {
        var noteSource = new MutableSource("note");
        fixture.authorization.resourceContexts(new ResourceContexts(List.of(noteSource)));
        var features = preparedActions();
        var intent = new PreparedActionService.Intent(LABELS.id(), NOTE, null, null, List.of(), Map.of(), "",
                AdmissionFixture.CAP, AdmissionFixture.BINDING, 768, 128);
        var outputs = List.of(
                "{\"titles\":[\"笔记甲\",\"笔记乙\"]}",
                "{\"titles\":[\"只有一条\"]}",
                "{\"titles\":[\"重复\",\"重复\"]}",
                "{\"titles\":[\"包含\\n换行\",\"正常\"]}",
                "{\"titles\":[\"😀😀😀😀😀😀😀😀😀\",\"正常\"]}",
                "{\"text\":\"旧版正文格式\"}");
        for (int i = 0; i < outputs.size(); i++) {
            var current = fixture.context("alice", "note-labels-" + i);
            var preview = features.service().prepare(intent, current).block(WAIT);
            assertEquals(LABELS, preview.action().definitionRef());
            assertEquals(NOTE, preview.materials().getFirst().source().resource());
            var accepted = features.service().submitPrepared(preview.prepareId(), current).block(WAIT);
            String output = outputs.get(i);
            dispatch(accepted, call -> {
                var system = (ChatMessage.Text) call.request().input().messages().getFirst().content().getFirst();
                assertEquals("给出 2 条标签，每条最多 8 字。", system.text());
                var user = (ChatMessage.Text) call.request().input().messages().getLast().content().getFirst();
                assertTrue(user.text().contains("一份独立笔记"));
                assertTrue(user.text().contains("简洁"));
                return Flux.just(writingResult(output));
            });
            var result = features.service().result(accepted.executionId(), current).block(WAIT);
            assertEquals(WritingActionDefinition.Schema.TITLES.reference(), result.schemaRef());
            if (i == 0) {
                assertEquals(PreparedActionService.Status.VALID, result.status());
                assertEquals(new PreparedActionService.WritingTitles(List.of("笔记甲", "笔记乙")), result.value());
            } else {
                assertEquals(PreparedActionService.Status.INVALID_OUTPUT, result.status());
                assertEquals(i == 4 ? PreparedActionService.InvalidReason.LIMIT_EXCEEDED : PreparedActionService.InvalidReason.SCHEMA_MISMATCH,
                        result.reason());
                assertNull(result.value());
            }
        }
    }

    @Test
    public void templateDraftAndFormalContinuationShareMessagesWithoutSharingAdoption() {
        var features = preparedActions();
        var context = fixture.context("alice", "trial-original");
        var scope = new Scope("tenant", "workspace");
        var overrides = Map.<String, tools.jackson.databind.JsonNode>of();
        var template = new ActionMessageTemplate.Personal("1", "续写 {{@task.target_chars@}} 字。\r\n结束。", null);
        var draft = new ActionTemplateTrial.Variant(ActionTemplateTrial.Kind.DRAFT, CONTINUE, null, null, overrides, template);

        var trial = features.service().prepareTemplateTrial(continuation(), draft, true, null, context).block(WAIT);
        assertEquals(0, count("arte_ai_invocation"));
        assertNotEquals(trial.candidate().preview().prepareId(), trial.baseline().preview().prepareId());
        assertEquals(trial.candidate().preview().materials(), trial.baseline().preview().materials());
        assertEquals(trial.candidate().preview().truncations(), trial.baseline().preview().truncations());
        assertTrue(trial.candidate().messages().getFirst().text().startsWith("续写 3–8 字。\n结束。\n\n"));
        assertTrue(trial.candidate().messages().getLast().text().contains("原样 {{@task.target_chars@}}"));
        var id = trial.candidate().preview().prepareId();
        assertRejected(ResultCodeEnum.AI_ACTION_NOT_FOUND, features.service().submitPrepared(id, context));
        assertRejected(ResultCodeEnum.AI_CONTEXT_EXPIRED_OR_INVALID,
                features.service().templateTrialReceipt(id, fixture.context("bob", "trial-original")));

        var saved = features.configurations().save(ALICE_CONFIG, scope, "continue", "save-template", new Save(
                "0", CONTINUE, null, null, overrides, ActionMessageTemplate.Mode.OVERRIDE, template)).block(WAIT);
        assertEquals(Selection.SYSTEM_DEFAULT, saved.active().selection());
        assertEquals(saved, features.configurations().receipt(ALICE_CONFIG, scope, "continue", "save-template").block(WAIT));
        var ref = saved.savedRevision().ref();
        assertRejected(ResultCodeEnum.AI_VERSION_CONFLICT, features.configurations().save(ALICE_CONFIG, scope, "continue", "legacy-edit",
                new Save("1", CONTINUE, ref.presetId(), ref.presetRevision(), overrides)));
        features.configurations().activate(ALICE_CONFIG, scope, "continue", "active-template",
                new Activate("1", Selection.PERSONAL, ref)).block(WAIT);

        var both = Mono.zip(features.service().submitTemplateTrial(id, context),
                features.service().submitTemplateTrial(id, fixture.context("alice", "trial-original"))).block(WAIT);
        assertEquals(both.getT1(), both.getT2());
        var accepted = both.getT1();
        assertEquals(accepted, features.service().templateTrialReceipt(id, context).block(WAIT));
        assertEquals(1, count("arte_ai_invocation"));
        dispatch(accepted, call -> {
            var actual = call.request().input().messages().stream().map(message ->
                    ((ChatMessage.Text) message.content().getFirst()).text()).toList();
            assertEquals(trial.candidate().messages().stream().map(ActionTemplateTrial.Message::text).toList(), actual);
            return Flux.just(writingResult("{\"text\":\"试跑正文\"}"));
        });
        var result = features.service().templateTrialResult(accepted.executionId(), context).block(WAIT);
        assertEquals(new PreparedActionService.WritingText("试跑正文"), result.output().value());
        assertEquals("SETTLED", result.settlementState());
        assertNotNull(result.actualFee());
        assertRejected(ResultCodeEnum.AI_ACTION_NOT_FOUND, features.service().result(accepted.executionId(), context));
        source.denied = ResourceContextAdapter.Purpose.REPLAY;
        var restricted = features.service().templateTrialResult(accepted.executionId(), context).block(WAIT);
        assertFalse(restricted.resultAccessible());
        assertNull(restricted.output());
        assertEquals(result.actualFee(), restricted.actualFee());
        assertEquals(accepted, features.service().templateTrialReceipt(id, context).block(WAIT));
        source.denied = null;

        var formalContext = fixture.context("alice", "formal-template");
        var formal = features.service().prepare(continuation(), formalContext).block(WAIT);
        assertEquals(ref, formal.action().ref());
        var before = features.tickets().find(AdmissionFixture.owner("alice-id"), formal.prepareId()).orElseThrow().snapshot();
        assertNotNull(before.actionTemplateDigest());
        var formalReceipt = features.service().submitPrepared(formal.prepareId(), formalContext).block(WAIT);
        dispatch(formalReceipt, call -> {
            assertEquals(before.messages(), call.request().input().messages());
            return Flux.just(writingResult("{\"text\":\"正式续写\"}"));
        });
        assertEquals(new PreparedActionService.WritingText("正式续写"),
                features.service().result(formalReceipt.executionId(), formalContext).block(WAIT).value());
        assertRejected(ResultCodeEnum.AI_ACTION_NOT_FOUND, features.service().templateTrialResult(formalReceipt.executionId(), formalContext));
    }

    @Test
    public void validatesTemplateRolesAndKeepsSampleTextWithinTheSelectedMessage() {
        var example = new ActionTemplateSample("continue", "sample-v1", "例文", "1", "引号：\"A\"\n{{@task.target_chars@}}", null, null);
        var samples = new ActionTemplateSamples(List.of(example));
        fixture.authorization.resourceContexts(new ResourceContexts(List.of(samples, source)));
        var features = preparedActions();
        var scope = new Scope("tenant", "workspace");
        var configurations = features.configurations();
        var invalid = new ActionMessageTemplate.Personal("1", "🙂\r\n{{@article.target|json@}}", "{{@article.target|json@}}");
        var issues = configurations.validateTemplate(ALICE_CONFIG, scope, "continue", CONTINUE, Map.of(), invalid).block(WAIT).issues();
        assertEquals(1, issues.size());
        assertEquals("WRONG_ROLE", issues.getFirst().code());
        assertEquals(Integer.valueOf(3), issues.getFirst().start());
        assertThrows(InvalidTemplate.class, () -> configurations.save(ALICE_CONFIG, scope, "continue", "wrong-role",
                new Save("0", CONTINUE, null, null, Map.of(), ActionMessageTemplate.Mode.OVERRIDE, invalid)).block(WAIT));
        assertEquals("0", configurations.detail(ALICE_CONFIG, scope, "continue", null).block(WAIT).configurationVersion());

        var context = fixture.context("alice", "sample");
        var intent = new PreparedActionService.Intent("continue", samples.reference(example, "target"), null, null,
                List.of(), Map.of(), "", AdmissionFixture.CAP, AdmissionFixture.BINDING, 768, 128);
        var personal = new ActionMessageTemplate.Personal("1", "字数 {{@task.target_chars@}}", "前缀：\\{{@未定义@}}\n{{@article.target|json@}}");
        var variant = new ActionTemplateTrial.Variant(ActionTemplateTrial.Kind.DRAFT, CONTINUE, null, null, Map.of(), personal);
        var prepared = features.service().prepareTemplateTrial(intent, variant, false, null, context).block(WAIT);
        var message = prepared.candidate().messages().getLast().text();
        assertTrue(message.startsWith("前缀：{{@未定义@}}\n"));
        assertTrue(message.contains(CanonicalJson.encode(example.target())));
        assertFalse(prepared.candidate().messages().getFirst().text().contains("引号"));
        var accepted = features.service().submitTemplateTrial(prepared.candidate().preview().prepareId(), context).block(WAIT);
        dispatch(accepted, call -> Flux.just(writingResult("未返回 JSON")));
        var result = features.service().templateTrialResult(accepted.executionId(), context).block(WAIT);
        assertEquals("未返回 JSON", result.rawResult());
        assertEquals(PreparedActionService.Status.INVALID_OUTPUT, result.output().status());
        assertNull(result.output().value());
    }

    @Test
    public void validatesOneHundredShortTemplatesWithinLocalLatencyTarget() {
        var features = preparedActions();
        var scope = new Scope("tenant", "workspace");
        var template = new ActionMessageTemplate.Personal("1", "续写 {{@task.target_chars@}} 字。", null);
        var validation = features.configurations().validateTemplate(ALICE_CONFIG, scope, "continue", CONTINUE, Map.of(), template);
        for (int i = 0; i < 10; i++) assertTrue(validation.block(WAIT).valid());
        long[] nanos = new long[100];
        for (int i = 0; i < nanos.length; i++) {
            long start = System.nanoTime();
            assertTrue(validation.block(WAIT).valid());
            nanos[i] = System.nanoTime() - start;
        }
        java.util.Arrays.sort(nanos);
        double p95 = nanos[94] / 1_000_000.0;
        System.out.printf(java.util.Locale.ROOT, "Local template validation p95 = %.3f ms (n=100)%n", p95);
        assertTrue(p95 <= 100, "Local validation p95 should be within 100 ms");
    }

    private static ActionMessageTemplate.Editor templateEditor() {
        var roles = java.util.Set.of(ActionMessageTemplate.Role.USER);
        var system = "正文续写 {{@task.target_chars@}} 字。";
        var user = "{{@article.target|json@}}\n{{@article.before|json@}}\n{{@article.after|json@}}\n{{@request.instruction|json@}}";
        var keys = List.of("article.target", "article.before", "article.after", "request.instruction");
        var variables = new java.util.ArrayList<ActionMessageTemplate.Variable>();
        variables.add(new ActionMessageTemplate.Variable("task.target_chars", "字数", "范围", "string",
                java.util.Set.of(ActionMessageTemplate.Role.SYSTEM, ActionMessageTemplate.Role.USER),
                ActionMessageTemplate.Encoding.TEXT, ActionMessageTemplate.RequiredWhen.NEVER, "", 64));
        for (var key : keys) {
            variables.add(new ActionMessageTemplate.Variable(key, key, key, "json", roles, ActionMessageTemplate.Encoding.JSON,
                    switch (key) {
                        case "article.target" -> ActionMessageTemplate.RequiredWhen.ALWAYS;
                        case "request.instruction" -> ActionMessageTemplate.RequiredWhen.INPUT_PRESENT;
                        default -> ActionMessageTemplate.RequiredWhen.CONTEXT_ENABLED;
                    }, null, 1, switch (key) {
                        case "article.before" -> "includeBefore";
                        case "article.after" -> "includeAfter";
                        default -> null;
                    }));
        }
        return new ActionMessageTemplate.Editor(new ActionMessageTemplate.Messages(system, user), "只返回正文 JSON。", variables);
    }

    private PreparedFeatures preparedActions(ActionPresetDefinition... additional) {
        new ResourceDatabasePopulator(new ClassPathResource("arte-ai-action-configuration-migration.sql"),
                new ClassPathResource("arte-ai-action-preparation-migration.sql")).execute(db);
        var nodes = JsonNodeFactory.instance;
        var bool = ActionPresetDefinition.Kind.BOOLEAN;
        var integer = ActionPresetDefinition.Kind.INTEGER;
        var definition = new ActionPresetDefinition(CONTINUE, "续写", Map.of(
                "minCharacters", new ActionPresetDefinition.Field("最少字数", integer, nodes.numberNode(3), 1, 800),
                "maxCharacters", new ActionPresetDefinition.Field("最多字数", integer, nodes.numberNode(8), 1, 800),
                "includeBefore", new ActionPresetDefinition.Field("附前文", bool, nodes.booleanNode(false), 0, 0),
                "includeAfter", new ActionPresetDefinition.Field("附后文", bool, nodes.booleanNode(false), 0, 0),
                "beforePercent", new ActionPresetDefinition.Field("前文比例", integer, nodes.numberNode(75), 0, 100),
                "instruction", new ActionPresetDefinition.Field("个人要求", ActionPresetDefinition.Kind.TEXT, nodes.stringNode(""), 0, 4096)),
                List.of(new ActionPresetDefinition.Range("minCharacters", "maxCharacters")), templateEditor());

        var jdbcTransaction = new TransactionTemplate(new DataSourceTransactionManager(db));
        var transactions = new JdbcTransactionRunner() {
            @Override
            public <T> T required(Supplier<T> work) {
                return jdbcTransaction.execute(status -> work.get());
            }

            @Override
            public <T> T readOnly(Supplier<T> work) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean isReadOnly() {
                return TransactionSynchronizationManager.isCurrentTransactionReadOnly();
            }

            @Override
            public boolean isTransactionActive() {
                return TransactionSynchronizationManager.isActualTransactionActive() && TransactionSynchronizationManager.hasResource(db);
            }

            @Override
            public <T> T resource(Object key, Supplier<T> factory) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void markRollbackOnly() {
                throw new UnsupportedOperationException();
            }
        };
        var gateway = new ModelGateway() {
            @Override
            public boolean supportsTextChat(com.arte.ainew.pojo.control.ResolvedBinding binding,
                                            com.arte.ainew.pojo.control.ConnectionDefinition connection) {
                return true;
            }

            @Override
            public Flux<GenerationSignal> generate(com.arte.ainew.pojo.execution.GatewayCall<GenerationRequest> call) {
                throw new AssertionError("Preparing a writing action cannot dispatch");
            }
        };
        var list = new ActionPresetDefinition(LABELS, "笔记标签", Map.of(
                "candidateCount", new ActionPresetDefinition.Field("条数", integer, nodes.numberNode(2), 1, 5),
                "maxCharacters", new ActionPresetDefinition.Field("单条上限", integer, nodes.numberNode(8), 1, 100),
                "instruction", new ActionPresetDefinition.Field("个人要求", ActionPresetDefinition.Kind.TEXT, nodes.stringNode(""), 0, 4096),
                "style", new ActionPresetDefinition.Field("风格", ActionPresetDefinition.Kind.TEXT, nodes.stringNode("简洁"), 0, 120)), List.of());
        var definitions = Stream.concat(Stream.of(definition, list), Stream.of(additional)).toList();
        var configs = new ActionConfigurationService(definitions, new JdbcActionConfigurationStore(db), transactions, scheduler);
        var tickets = new JdbcPreparedActionStore(db, fixture.codec);
        var service = new DefaultPreparedActionService(List.of(
                        new WritingActionDefinition(CONTINUE, "字数 {{@task.target_chars@}}", 800, 512),
                        new WritingActionDefinition(LABELS, "给出 {{@task.candidate_count@}} 条标签，每条最多 {{@task.target_chars@}} 字。",
                                100, 0, WritingActionDefinition.Schema.TITLES)),
                configs, tickets, fixture.authorization, fixture.catalog, fixture.catalog.policyProvider(), fixture.properties.limits(),
                fixture.catalog.readAdapter(), null, gateway, fixture.executions, fixture.catalog.admissionGuard(), fixture.coordinator,
                new DefaultExecutionControl(fixture.authorization, fixture.executions, fixture.coordinator), fixture.executions,
                fixture.payloads, fixture.payloads, transactions, scheduler, Clock.systemUTC());
        return new PreparedFeatures(service, configs, tickets);
    }

    private static PreparedActionService.Intent continuation() {
        return new PreparedActionService.Intent("continue", TARGET, BEFORE, AFTER, List.of(),
                Map.of("includeBefore", JsonNodeFactory.instance.booleanNode(true),
                        "includeAfter", JsonNodeFactory.instance.booleanNode(true)),
                "原样 {{@task.target_chars@}}", AdmissionFixture.CAP, AdmissionFixture.BINDING, 768, 128);
    }

    private static GenerationSignal.Result writingResult(String output) {
        return writingResult(output, true);
    }

    private static GenerationSignal.Result writingResult(String output, boolean complete) {
        return new GenerationSignal.Result(new ModelResult("reply",
                new ModelResult.ModelIdentity("test-provider", "test-model", null),
                List.of(new ChatMessage("reply", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text(output)), List.of(), null)),
                complete ? ModelResult.FinishReason.STOP : ModelResult.FinishReason.LENGTH, complete, null,
                new Usage(Usage.Basis.PROVIDER_REPORTED, 5L, 2L, 7L), List.of()));
    }

    private static void assertRejected(ResultCodeEnum code, Mono<?> operation) {
        assertEquals(code, assertThrows(AdmissionException.class, () -> operation.block(WAIT)).getResultCode());
    }

    private static com.arte.ainew.pojo.entry.ChatCommands.Intent intent(String conversation, long version, String text,
                                                                        List<com.arte.ainew.pojo.context.ResourceSelection> resources, ContextRequest.HistoryMode mode,
                                                                        com.arte.ainew.pojo.context.ResultSelection rewrite) {
        return new com.arte.ainew.pojo.entry.ChatCommands.Intent(conversation, version, 0, text, AdmissionFixture.BINDING,
                AdmissionFixture.CAP, "alice-budget", 768, new com.arte.ainew.pojo.generation.GenerationOptions(128, null, null, List.of()),
                60, null, null, null, List.of(), Map.of(), resources, mode, rewrite);
    }

    private EntryRequests.Action action(ExecutionContext current) {
        return new EntryRequests.Action(new DefinitionRef("action", "rewrite", "1"),
                new StructuredValue.ObjectValue(Map.of("instruction", new StructuredValue.StringValue("简化"))),
                TARGET, List.of(), AdmissionFixture.CAP, AdmissionFixture.BINDING, 512, 128,
                fixture.chatRequest("unused", 0, "unused", current).options());
    }

    private Invocation invocation(AcceptedExecution accepted) {
        return fixture.executions.find(AdmissionFixture.owner("alice-id"), accepted.executionId()).block(WAIT);
    }

    private void dispatch(AcceptedExecution accepted, ModelGateway gateway) {
        var properties = new NewAiExecutionProperties(true, false, 2, Duration.ofMillis(100), Duration.ofSeconds(10),
                Duration.ofSeconds(10), Duration.ofDays(1));
        var dispatcher = new GenerationDispatcher(fixture.authorization, fixture.catalog, fixture.catalog, fixture.catalog.readAdapter(),
                fixture.catalog.policyProvider(), fixture.catalog.admissionGuard(), fixture.executions, fixture.executions,
                fixture.executions, fixture.payloads, fixture.payloads, fixture.executions, gateway,
                fixture.properties.deployment(), properties, Clock.systemUTC(), null);
        Invocation invocation = invocation(accepted);
        OutboxMessage claim = fixture.executions.claim(OutboxMessage.Kind.DISPATCH, "worker", Duration.ofSeconds(10), 10)
                .block(WAIT).stream().filter(message -> message.invocationId().equals(accepted.executionId())).findFirst().orElseThrow();
        dispatcher.dispatch(claim, ExecutionRuntimeContext.start(invocation.request().context())).block(WAIT);
    }

    private static GenerationSignal.Result result(SourceRef source) {
        return new GenerationSignal.Result(new ModelResult("reply",
                new ModelResult.ModelIdentity("test-provider", "test-model", null),
                List.of(new ChatMessage("reply", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text("建议")), List.of(), null)),
                ModelResult.FinishReason.STOP, true, null, new Usage(Usage.Basis.PROVIDER_REPORTED, 5L, 2L, 7L), List.of(source)));
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private static ResourceVersionRef reference(String id, String range) {
        return new ResourceVersionRef("article", id, "1", null, range, CanonicalJson.sha256(id));
    }

    private static final class MutableSource implements ResourceContextAdapter {
        volatile Purpose denied;
        volatile Purpose deniedTransaction;

        private final String type;

        MutableSource() {
            this("article");
        }

        MutableSource(String type) {
            this.type = type;
        }

        @Override
        public String resourceType() {
            return type;
        }

        String text(ResourceVersionRef resource) {
            if (resource.equals(NOTE)) return "一份独立笔记";
            if (resource.equals(TARGET)) return "目标🙂";
            if (resource.equals(EXPLAIN_TARGET)) {
                return "吴昌硕";
            }
            if (resource.equals(BEFORE)) return "远处" + "前文🙂".repeat(175) + "最近";
            if (resource.equals(AFTER)) return "最近" + "后文🙂".repeat(175) + "远处";
            return "参考🙂".repeat(175);
        }

        @Override
        public Mono<ResourceVersionRef> pin(com.arte.ainew.pojo.context.ResourceSelection selection, ExecutionContext current) {
            return authorize(List.of(), Purpose.PREPARE, current)
                    .thenReturn(reference(selection.resourceId(), selection.rangeRef()));
        }

        @Override
        public Mono<ContextSnapshot.Fragment> resolve(ResourceVersionRef resource, ContextBudget budget, ExecutionContext context) {
            return authorize(List.of(resource), Purpose.PREPARE, context).then(Mono.fromSupplier(() ->
                    new ContextSnapshot.Fragment(ContextSnapshot.Origin.USER_SELECTED,
                            new SourceRef("selection", resource, CanonicalJson.sha256(text(resource))), text(resource), text(resource).length())));
        }

        @Override
        public Mono<Void> authorize(List<ResourceVersionRef> resources, Purpose purpose, ExecutionContext context) {
            return Mono.defer(() -> purpose == denied ? Mono.error(new AccessDeniedException("AI source unavailable")) : Mono.empty());
        }

        @Override
        public void requireInCurrentTransaction(List<ResourceVersionRef> resources, Purpose purpose, ExecutionContext context) {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            if (purpose == deniedTransaction) {
                throw new AccessDeniedException("AI source unavailable");
            }
        }
    }
}
