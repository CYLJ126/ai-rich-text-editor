package com.arte.ai.search;

import com.arte.ai.application.conversation.DefaultConversationService;
import com.arte.ai.application.execution.DefaultExecutionEventService;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.execution.Attempt;
import com.arte.ai.pojo.execution.Usage;
import com.arte.ai.spi.conversation.ConversationContentVisibility;
import com.arte.ai.testing.TestAiConfiguration;
import com.arte.ai.testing.TestAuthorizations;
import com.arte.ai.web.controller.AiInvocationController.SnapshotResponse;
import com.arte.core.enums.ResultCodeEnum;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static com.arte.ai.search.SearchSyncFixture.AT;
import static com.arte.ai.serialization.CanonicalJson.key;
import static org.junit.jupiter.api.Assertions.*;

public class SearchInvocationVisibilityTest {

    SearchQueryFixture q;
    DefaultExecutionEventService events;
    SearchExecutionTestStores stores;
    private final TestAiConfiguration configuration = new TestAiConfiguration(true, "release", null,
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

    @BeforeEach
    public void setup() {
        q = new SearchQueryFixture();
        q.f.conversation("conv", "title");
        q.f.turn("conv", "turn", "question", List.of("old", "new"));
        for (var id : List.of("old", "new")) {
            var i = q.f.invocation("conv", "turn", id, "answer " + id, id.equals("old"), true);
            var a = new Attempt(i.activeAttemptId(), id, 1, "worker", 1, AT.plusSeconds(60), 1, id.equals("old") ? Attempt.State.CANCELLED : Attempt.State.SUCCEEDED,
                    Attempt.Dispatch.CONFIRMED, null, null, Usage.unknown(), null, AT, AT);
            q.f.execute("INSERT INTO arte_ai_attempt(id_key,invocation_key,attempt_number,purpose,workspace_snapshot) VALUES(?,?,1,'EXECUTE',?)", key(a.attemptId()), key(id), q.f.codec.encode(a));
        }
        stores = SearchExecutionTestStores.connect(q.f.database, q.f.codec);
        ConversationContentVisibility visibility = (owner, invocations) -> q.reads.readableInvocations(owner, invocations, q.scheduler);
        events = stores.events(TestAuthorizations.create(q.resolver, configuration, q.clock), q.clock, visibility);
    }

    @AfterEach
    public void cleanup() {
        q.close();
    }

    @Test
    public void historicalPartialCandidateRemainsReadableButArchiveInvalidatesCachedSnapshots() {
        var normal = events.snapshots(List.of("old", "new"), q.context()).block();
        assertNotNull(normal.getFirst().result());
        assertNotNull(normal.getLast().result());
        var readable = SnapshotResponse.from(normal.getLast(), false);
        assertEquals(normal.getLast().invocation().result().resultId(), readable.storedResultId());
        var savedVersion = normal.getLast().invocation().version();
        var unchanged = events.snapshots(List.of("new"), Map.of("new", savedVersion), q.context()).block().getFirst();
        assertNull(SnapshotResponse.from(unchanged, false).storedResultId());
        q.f.archived.add("conv");
        var hidden = events.snapshots(List.of("old", "new"), Map.of("old", 1L, "new", 1L), q.context()).block();
        assertTrue(hidden.stream().allMatch(s -> s.invocation() == null && s.result() == null));
        assertTrue(hidden.stream().map(s -> SnapshotResponse.from(s, false)).allMatch(s -> s.missing() && s.storedResultId() == null));
        assertEquals(ResultCodeEnum.AI_NOT_FOUND, assertThrows(AdmissionException.class, () -> events.result("old", q.context()).block()).getResultCode());
        q.f.archived.clear();
        assertNotNull(events.result("old", q.context()).block());
    }

    @Test
    public void resultRemovedFromCurrentTurnCannotBeOpenedThroughOldSearchIdentity() {
        var t = q.f.codec.decode(q.f.scalar("SELECT workspace_snapshot FROM arte_ai_turn WHERE id_key=?", String.class, key("turn")), com.arte.ai.pojo.conversation.Turn.class);
        var updated = new Turn(t.turnId(), t.conversationId(), t.sequence(), null, null, t.userMessage(), List.of("new"), null, 1, AT, AT);
        q.f.execute("UPDATE arte_ai_turn SET workspace_snapshot=? WHERE id_key=?", q.f.codec.encode(updated), key("turn"));
        var values = events.snapshots(List.of("old", "new"), q.context()).block();
        assertNull(values.getFirst().invocation());
        assertNotNull(values.getLast().result());
    }

    @Test
    public void ordinaryDetailUsedByLowerSearchActionRejectsArchivedParentWithoutDependingOnQueryFlag() {
        var service = new DefaultConversationService(stores.states(), TestAuthorizations.create(q.resolver, configuration, q.clock), q.clock,
                (owner, ids) -> Mono.just(ids.stream().filter(q.f.archived::contains).collect(java.util.stream.Collectors.toSet())));
        assertEquals("conv", service.find("conv", q.context()).block().conversationId());
        q.f.archived.add("conv");
        assertEquals(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND,
                assertThrows(AdmissionException.class, () -> service.find("conv", q.context()).block()).getResultCode());
    }

    @Test
    public void archiveReadFailureInOrdinaryDetailCannotFallBackToVisible() {
        var service = new DefaultConversationService(stores.states(), TestAuthorizations.create(q.resolver, configuration, q.clock), q.clock,
                (owner, ids) -> Mono.error(new IllegalStateException("test qualification unavailable")));
        assertThrows(IllegalStateException.class, () -> service.find("conv", q.context()).block());
    }
}
