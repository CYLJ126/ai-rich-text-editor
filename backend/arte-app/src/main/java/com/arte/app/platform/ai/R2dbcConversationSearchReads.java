package com.arte.app.platform.ai;

import com.arte.ainew.application.search.ConversationSearchEvidence;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.conversation.Turn;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.tool.ToolChatLink;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.search.ConversationSearchIndex;
import com.arte.ainew.spi.search.ConversationSearchReads;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 在响应式数据库快照回查会话检索命中与定位窗口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 13:33 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.ai-new.enabled", "arte.ai-new-search.enabled", "arte.ai-new-search.query-enabled"}, havingValue = "true")
public final class R2dbcConversationSearchReads implements ConversationSearchReads {
    private static final String TURN = "SELECT id_key, conversation_key, sequence_no, workspace_snapshot FROM arte_ai_turn WHERE conversation_key = :conversation";
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcConversationContentVisibility visibility;
    private final ExecutionRecordCodec codec;
    private final R2dbcExecutionResultStore results;

    public R2dbcConversationSearchReads(DatabaseClient database, PublicTransactionRunner transactions, R2dbcConversationContentVisibility visibility,
                                        ExecutionRecordCodec codec, R2dbcExecutionResultStore results) {
        this.database = database;
        this.transactions = transactions;
        this.visibility = visibility;
        this.codec = codec;
        this.results = results;
    }

    @Override
    public Mono<Map<String, Visible>> visible(ExecutionOwner owner, List<ConversationSearchIndex.Hit> hits, Scheduler scheduler) {
        return Mono.defer(() -> {
            if (hits.size() > 100) return Mono.error(new IllegalArgumentException("Visibility batch exceeds limit"));
            var candidates = ConversationSearchEvidence.candidates(owner, hits);
            var ids = hitIds(candidates, "conversationId");
            if (ids.isEmpty()) return Mono.just(Map.of());
            return visibility.archived(owner, ids).flatMap(excluded -> transactions.readOnly(() ->
                    visibility.activeSnapshots(owner, ids, excluded).flatMap(conversations -> {
                        if (conversations.isEmpty()) return Mono.just(Map.of());
                        var titles = conversations.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().title()));
                        return visibility.turns(conversations.keySet(), hitIds(candidates, "turnId")).flatMap(turns ->
                                invocations(owner, hitIds(candidates, "invocationId")).flatMap(invocations ->
                                        visibility.finalLinks(owner, invocations.values()).flatMap(links ->
                                                results.searchResultEvidence(owner, invocations.values()).map(result ->
                                                        ConversationSearchEvidence.visible(owner, candidates, titles, turns, invocations,
                                                                (invocation, turn) -> linked(invocation, turn, links), result)))));
                    })));
        });
    }

    @Override
    public Mono<Set<String>> readableInvocations(ExecutionOwner owner, Map<String, Invocation> invocations, Scheduler scheduler) {
        return visibility.readableInvocations(owner, invocations);
    }

    @Override
    public Mono<Void> requireConversation(ExecutionOwner owner, String conversationId, long version, Scheduler scheduler) {
        return visibility.archived(owner, Set.of(conversationId)).flatMap(excluded -> transactions.readOnly(() ->
                currentConversation(owner, conversationId, version, excluded))).then();
    }

    @Override
    public Mono<Window> around(ExecutionOwner owner, Around request, Scheduler scheduler) {
        return Mono.defer(() -> {
            if (request.size() < 1 || request.size() > 10) return Mono.error(new IllegalArgumentException("History window exceeds limit"));
            var id = request.conversationId();
            return visibility.archived(owner, Set.of(id)).flatMap(excluded -> transactions.readOnly(() ->
                    currentConversation(owner, id, request.version(), excluded).then(target(request))
                            .flatMap(anchor -> aroundRows(request, anchor))
                            .flatMap(rows -> {
                                long first = rows.isEmpty() ? request.afterSequence() : rows.getFirst().sequence();
                                long last = rows.isEmpty() ? request.afterSequence() : rows.getLast().sequence();
                                return exists(id, first, true).flatMap(earlier ->
                                        exists(id, last, false).map(later -> new Window(request.version(), rows, earlier, later)));
                            })));
        });
    }

    private Mono<Turn> target(Around request) {
        return database.sql(TURN + " AND id_key = :turn")
                .bind("conversation", key(request.conversationId())).bind("turn", key(request.turnId()))
                .map((row, metadata) -> turn(row)).one()
                .switchIfEmpty(Mono.error(() -> new AdmissionException(ResultCodeEnum.AI_TURN_NOT_FOUND)));
    }

    private Mono<List<Turn>> aroundRows(Around request, Turn target) {
        var after = request.afterSequence();
        if (after != null) {
            if (target.sequence() != after) return Mono.error(new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT));
            return range(request.conversationId(), after, request.backward(), request.size()).map(rows -> {
                if (!request.backward()) return rows;
                var result = new ArrayList<>(rows);
                Collections.reverse(result);
                return List.copyOf(result);
            });
        }
        var id = request.conversationId();
        return range(id, target.sequence(), true, request.size() - 1).flatMap(earlier ->
                range(id, target.sequence(), false, request.size() - 1).map(later ->
                        centered(target, earlier, later, request.size())));
    }

    private static List<Turn> centered(Turn target, List<Turn> earlier, List<Turn> later, int size) {
        int before = Math.min(earlier.size(), (size - 1) / 2), after = Math.min(later.size(), size - 1 - before);
        before = Math.min(earlier.size(), size - 1 - after);
        var rows = new ArrayList<>(earlier.subList(0, before));
        Collections.reverse(rows);
        rows.add(target);
        rows.addAll(later.subList(0, after));
        return List.copyOf(rows);
    }

    private Mono<List<Turn>> range(String id, long after, boolean backward, int size) {
        if (size == 0) return Mono.just(List.of());
        String comparison = backward ? " < :after ORDER BY sequence_no DESC" : " > :after ORDER BY sequence_no ASC";
        return database.sql(TURN + " AND sequence_no" + comparison + " LIMIT :limit")
                .bind("conversation", key(id)).bind("after", after).bind("limit", size)
                .map((row, metadata) -> turn(row)).all().collectList();
    }

    private Mono<Boolean> exists(String id, long after, boolean backward) {
        String comparison = backward ? " < :after" : " > :after";
        return database.sql("SELECT sequence_no FROM arte_ai_turn WHERE conversation_key = :conversation AND sequence_no"
                        + comparison + " LIMIT 1")
                .bind("conversation", key(id)).bind("after", after).mapValue(Long.class).one().hasElement();
    }

    private Turn turn(Row row) {
        var value = codec.decode(row.get("workspace_snapshot", String.class), Turn.class);
        if (!key(value.turnId()).equals(row.get("id_key", String.class))
                || !key(value.conversationId()).equals(row.get("conversation_key", String.class))
                || value.sequence() != row.get("sequence_no", Long.class)) throw new IllegalStateException("History turn identity mismatch");
        return value;
    }

    private Mono<R2dbcConversationContentVisibility.ActiveConversation> currentConversation(ExecutionOwner owner, String id, long version,
                                                                                            Set<String> excluded) {
        return visibility.activeSnapshots(owner, Set.of(id), excluded).flatMap(values -> {
            var conversation = values.get(id);
            if (conversation == null) return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND));
            if (conversation.conversation().version() != version) return Mono.error(new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT));
            return Mono.just(conversation);
        });
    }

    private Mono<Map<String, Invocation>> invocations(ExecutionOwner owner, Set<String> ids) {
        if (ids.isEmpty()) return Mono.just(Map.of());
        return database.sql("""
                        SELECT id_key, workspace_snapshot FROM arte_ai_invocation WHERE owner_key = :owner AND id_key IN (:ids)
                        """).bind("owner", key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                .bind("ids", ids.stream().map(CanonicalJson::key).toList()).map((row, metadata) -> {
                    var value = codec.decode(row.get("workspace_snapshot", String.class), Invocation.class);
                    var context = value.request().context();
                    if (!owner.equals(ExecutionOwners.from(context)) || !key(context.executionId()).equals(row.get("id_key", String.class)))
                        throw new IllegalStateException("Search execution identity mismatch");
                    return value;
                }).all().collectMap(invocation -> invocation.request().context().executionId());
    }

    private static Set<String> hitIds(List<ConversationSearchIndex.Hit> hits, String field) {
        return hits.stream().map(hit -> ConversationSearchEvidence.field(hit.source(), field)).filter(Objects::nonNull)
                .collect(Collectors.toUnmodifiableSet());
    }

    private static boolean linked(Invocation invocation, Turn turn, Map<String, ToolChatLink> links) {
        var conversation = invocation.conversation();
        if (conversation != null) return conversation.conversationId().equals(turn.conversationId()) && conversation.turnId().equals(turn.turnId());
        var link = links.get(invocation.request().context().executionId());
        return link != null && link.conversationId().equals(turn.conversationId()) && link.turnId().equals(turn.turnId());
    }
}
