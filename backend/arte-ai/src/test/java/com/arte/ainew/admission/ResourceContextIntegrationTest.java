package com.arte.ainew.admission;

import com.arte.ainew.api.entry.ExecutionReceiptService;
import com.arte.ainew.application.context.ResourceContexts;
import com.arte.ainew.application.entry.DefaultAiActionService;
import com.arte.ainew.application.entry.DefaultExecutionReceiptService;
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
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.pojo.value.StructuredValue;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ResourceContextIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final ResourceVersionRef TARGET = reference("target", "node:0:4");
    private static final ResourceVersionRef REFERENCE = reference("reference", "node:0:700");
    private static final ResourceVersionRef WHOLE = reference("reference", null);

    private final MutableSource source = new MutableSource();
    private AdmissionFixture fixture;
    private Scheduler scheduler;
    private JdbcTemplate jdbc;
    private JdbcDataSource db;

    @Before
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

    @After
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
        var service = new com.arte.ainew.application.entry.ChatCommandService(store, fixture.conversations, fixture.chat,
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
        assertEquals(completedRewrite.toString(), Invocation.State.SUCCEEDED, completedRewrite.state());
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

        @Override
        public String resourceType() {
            return "article";
        }

        String text(ResourceVersionRef resource) {
            return resource.equals(TARGET) ? "目标🙂" : "参考🙂".repeat(175);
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
