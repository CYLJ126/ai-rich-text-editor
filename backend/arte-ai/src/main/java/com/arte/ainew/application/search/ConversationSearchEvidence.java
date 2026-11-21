package com.arte.ainew.application.search;

import com.arte.ainew.pojo.conversation.AnswerCandidate;
import com.arte.ainew.pojo.conversation.Turn;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationResult;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.search.SearchIndexRecord;
import com.arte.ainew.spi.search.ConversationSearchIndex;
import com.arte.ainew.spi.search.ConversationSearchReads.Visible;
import com.arte.core.pojo.platform.ExecutionOwner;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 将索引命中与当前会话、轮次及结果证据对照，生成允许展示的条目。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 13:32 ✾
 */
public final class ConversationSearchEvidence {
    private ConversationSearchEvidence() {
    }

    public static List<ConversationSearchIndex.Hit> candidates(ExecutionOwner owner, List<ConversationSearchIndex.Hit> hits) {
        return hits.stream().filter(h -> owner.tenantId().equals(h.source().get("tenantId")) && owner.workspaceId().equals(h.source().get("workspaceId"))
                && owner.subjectId().equals(h.source().get("subjectId")) && Boolean.TRUE.equals(h.source().get("searchable"))).toList();
    }

    public static String field(Map<String, Object> source, String name) {
        return source.get(name) instanceof String value ? value : null;
    }

    private static String text(ChatMessage message) {
        return message.content().stream().filter(ChatMessage.Text.class::isInstance).map(ChatMessage.Text.class::cast).map(ChatMessage.Text::text).collect(Collectors.joining("\n"));
    }

    public static Map<String, Visible> visible(ExecutionOwner owner, List<ConversationSearchIndex.Hit> candidates,
                                               Map<String, String> titles, Map<String, Turn> turns, Map<String, Invocation> invocations,
                                               BiPredicate<Invocation, Turn> linked, Function<Invocation, InvocationResult.Generation> result) {
        var decoded = new HashMap<String, InvocationResult.Generation>();
        var output = new LinkedHashMap<String, Visible>();
        for (var hit : candidates) {
            var s = hit.source();
            String convId = field(s, "conversationId");
            if (convId == null) continue;
            var title = titles.get(convId);
            if (title == null) continue;
            if ("TITLE".equals(s.get("recordKind"))) {
                if (hit.entryKey().equals(SearchIndexRecord.key(owner, convId, "TITLE")))
                    output.put(hit.entryKey(), new Visible(title, null, null, null, null, false, title));
                continue;
            }
            if (!"MESSAGE".equals(s.get("recordKind"))) continue;
            String turnId = field(s, "turnId"), messageId = field(s, "messageId"), invocationId = field(s, "invocationId");
            if (turnId == null) continue;
            var turn = turns.get(turnId);
            if (turn == null || !turn.conversationId().equals(convId) || messageId == null) continue;
            if (!hit.entryKey().equals(SearchIndexRecord.key(owner, convId, "MESSAGE", turnId, invocationId == null ? "" : invocationId, messageId)))
                continue;
            if (invocationId == null) {
                if ("USER".equals(s.get("role")) && turn.userMessage().messageId().equals(messageId) && !text(turn.userMessage()).isBlank())
                    output.put(hit.entryKey(), new Visible(title, turnId, messageId, null, null, false, text(turn.userMessage())));
                continue;
            }
            var invocation = invocations.get(invocationId);
            int ordinal = invocation == null ? -1 : turn.candidates().indexOf(candidate(invocation));
            if (!"ASSISTANT".equals(s.get("role")) || ordinal < 0 || invocation == null || !linked.test(invocation, turn) || !invocation.state().terminal() || invocation.result() == null)
                continue;
            var generation = decoded.computeIfAbsent(invocationId, id -> result.apply(invocation));
            if (generation == null) continue;
            generation.value().outputs().stream().filter(m -> m.messageId().equals(messageId) && !text(m).isBlank()).findFirst().ifPresent(m ->
                    output.put(hit.entryKey(), new Visible(title, turnId, messageId, invocationId, ordinal + 1, invocation.result().partial(), text(m), candidate(invocation))));
        }
        return Map.copyOf(output);
    }

    public static AnswerCandidate candidate(Invocation invocation) {
        var context = invocation.request().context();
        return invocation.conversation() != null || context.parentExecutionId() == null
                ? AnswerCandidate.invocation(context.executionId()) : AnswerCandidate.run(context.parentExecutionId());
    }
}
