package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.search.SearchFailure;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.tool.ToolChatLink;
import com.arte.ai.pojo.tool.ToolChatRun;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.conversation.ConversationArchiveReader;
import com.arte.ai.spi.conversation.ConversationContentVisibility;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.arte.ai.serialization.CanonicalJson.key;

/**
 * 响应式回查会话和工具 Run 最终回答的当前可见性。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 07:23 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")

public final class R2dbcConversationContentVisibility implements ConversationContentVisibility {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final ConversationArchiveReader archives;
    private com.arte.app.platform.ai.image.AiChatImageAccess imageAccess;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void imageAccess(com.arte.app.platform.ai.image.AiChatImageAccess access) {
        this.imageAccess = access;
    }


    public R2dbcConversationContentVisibility(DatabaseClient database, PublicTransactionRunner transactions,
                                              ExecutionRecordCodec codec, ConversationArchiveReader archives) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.archives = archives;
    }

    @Override
    public Mono<Set<String>> readableInvocations(ExecutionOwner owner, Map<String, Invocation> invocations) {
        if (invocations.size() > 20) throw new IllegalArgumentException("Invocation visibility batch exceeds limit");
        var owned = invocations.entrySet().stream().filter(entry -> {
            var context = entry.getValue().request().context();
            return entry.getKey().equals(context.executionId()) && owner.equals(ExecutionOwners.from(context));
        }).map(Map.Entry::getValue).toList();
        return finalLinks(owner, owned).flatMap(preview -> {
            var conversationIds = new HashSet<String>();
            var turnIds = new HashSet<String>();
            owned.stream().map(Invocation::conversation).filter(java.util.Objects::nonNull).forEach(link -> {
                conversationIds.add(link.conversationId());
                turnIds.add(link.turnId());
            });
            preview.values().forEach(link -> {
                conversationIds.add(link.conversationId());
                turnIds.add(link.turnId());
            });
            return archived(owner, conversationIds).flatMap(excluded -> transactions.readOnly(() ->
                    finalLinks(owner, owned).flatMap(current -> activeConversations(owner, conversationIds, excluded)
                            .flatMap(conversations -> turns(conversations, turnIds))
                            .map(ready -> owned.stream()
                                    .filter(invocation -> readable(invocation, current, ready))
                                    .map(invocation -> invocation.request().context().executionId())
                                    .collect(Collectors.toUnmodifiableSet())))));
        }).flatMap(accepted -> reactor.core.publisher.Flux.fromIterable(owned)
                .filter(invocation -> accepted.contains(invocation.request().context().executionId()))
                .filterWhen(this::currentImageAccess)
                .map(invocation -> invocation.request().context().executionId())
                .collect(Collectors.toUnmodifiableSet()));
    }

    private Mono<Boolean> currentImageAccess(Invocation invocation) {
        if (invocation.request().kind() == com.arte.ai.pojo.control.CapabilityDescriptor.Kind.MEDIA) {
            if (imageAccess == null || invocation.conversation() == null) {
                return Mono.just(false);
            }
            return imageAccess.requireConversationRead(invocation.request().context(), invocation.conversation().conversationId())
                    .thenReturn(true).onErrorReturn(com.arte.ai.application.support.AdmissionException.class, false);
        }
        if (!(invocation.request().input() instanceof com.arte.ai.pojo.generation.GenerationRequest generation)
                || generation.vision() == null) {
            return Mono.just(true);
        }
        if (imageAccess == null) {
            return Mono.just(false);
        }
        return imageAccess.authorizeRead(invocation.request().context(), generation.vision()).thenReturn(true)
                .onErrorReturn(com.arte.ai.application.support.AdmissionException.class, false);
    }

    Mono<Set<String>> archived(ExecutionOwner owner, Set<String> conversationIds) {
        return archived(owner, conversationIds, Duration.ofSeconds(2));
    }

    Mono<Set<String>> archived(ExecutionOwner owner, Set<String> conversationIds, Duration timeout) {
        if (conversationIds.isEmpty()) return Mono.just(Set.of());
        return archives.findArchivedConversationIds(owner, Set.copyOf(conversationIds)).timeout(timeout,
                        Mono.error(() -> new SearchFailure(SearchFailure.Code.DEPENDENCY_UNAVAILABLE)))
                .switchIfEmpty(Mono.error(() -> new SearchFailure(SearchFailure.Code.DEPENDENCY_UNAVAILABLE)));
    }

    Mono<Map<String, ToolChatLink>> finalLinks(ExecutionOwner owner, Collection<Invocation> invocations) {
        var children = invocations.stream().filter(i -> i.conversation() == null && i.request().context().parentExecutionId() != null).toList();
        if (children.isEmpty()) return Mono.just(Map.of());
        var keys = children.stream().map(i -> key(i.request().context().parentExecutionId())).distinct().toList();
        return database.sql("""
                        SELECT r.run_key, r.version, r.state_digest, r.state_snapshot,
                               l.conversation_id, l.turn_id, l.conversation_version, l.final_invocation_id
                        FROM arte_ai_tool_chat_run r LEFT JOIN arte_ai_tool_chat_link l ON r.run_key = l.run_key
                        WHERE r.owner_key = :owner AND r.run_key IN (:runs)
                        """).bind("owner", ownerKey(owner)).bind("runs", keys).map((row, metadata) -> {
                    String payload = row.get("state_snapshot", String.class);
                    if (!CanonicalJson.sha256(payload).equals(row.get("state_digest", String.class))) {
                        throw new IllegalStateException("Run state checksum mismatch");
                    }
                    var run = codec.decode(payload, ToolChatRun.class);
                    if (!key(run.runId()).equals(row.get("run_key", String.class)) || !owner.equals(run.owner())
                            || run.version() != row.get("version", Long.class)) throw new IllegalStateException("Run projection identity mismatch");
                    String conversation = row.get("conversation_id", String.class);
                    var link = conversation == null ? null : new ToolChatLink(run.runId(), conversation, row.get("turn_id", String.class),
                            row.get("conversation_version", Long.class), row.get("final_invocation_id", String.class));
                    return new RunLink(run, link);
                }).all().collectMap(value -> value.run().runId()).map(roots -> children.stream().filter(child -> {
                    var root = roots.get(child.request().context().parentExecutionId());
                    return root != null && root.link() != null && root.run().state() == ToolChatRun.State.SUCCEEDED
                            && child.state() == Invocation.State.SUCCEEDED && root.run().result().equals(child.result())
                            && child.request().context().executionId().equals(root.link().finalInvocationId());
                }).collect(Collectors.toUnmodifiableMap(i -> i.request().context().executionId(),
                        i -> roots.get(i.request().context().parentExecutionId()).link())));
    }

    private Mono<Set<String>> activeConversations(ExecutionOwner owner, Set<String> ids, Set<String> excluded) {
        return activeSnapshots(owner, ids, excluded).map(Map::keySet);
    }

    Mono<Map<String, ActiveConversation>> activeSnapshots(ExecutionOwner owner, Set<String> ids, Set<String> excluded) {
        var allowed = ids.stream().filter(id -> !excluded.contains(id)).map(CanonicalJson::key).toList();
        if (allowed.isEmpty()) return Mono.just(Map.of());
        return database.sql("""
                        SELECT c.id_key, c.workspace_snapshot, m.title AS current_title FROM arte_ai_conversation c
                        LEFT JOIN arte_ai_conversation_metadata m ON c.id_key = m.id_key AND c.owner_key = m.owner_key
                        WHERE c.owner_key = :owner AND c.id_key IN (:ids) AND (m.active IS NULL OR m.active = TRUE)
                        """).bind("owner", ownerKey(owner)).bind("ids", allowed).map((row, metadata) -> {
                    var conversation = codec.decode(row.get("workspace_snapshot", String.class), Conversation.class);
                    if (!key(conversation.conversationId()).equals(row.get("id_key", String.class)) || !owner.equals(conversation.owner())) {
                        throw new IllegalStateException("Conversation scope mismatch");
                    }
                    var title = row.get("current_title", String.class);
                    return new ActiveConversation(conversation, title == null ? conversation.title() : title);
                }).all().filter(value -> value.conversation().state() == Conversation.State.ACTIVE)
                .collectMap(value -> value.conversation().conversationId());
    }

    Mono<Map<String, Turn>> turns(Set<String> conversations, Set<String> ids) {
        if (conversations.isEmpty() || ids.isEmpty()) return Mono.just(Map.of());
        return database.sql("""
                        SELECT id_key, conversation_key, workspace_snapshot FROM arte_ai_turn
                        WHERE conversation_key IN (:conversations) AND id_key IN (:ids)
                        """).bind("conversations", conversations.stream().map(CanonicalJson::key).toList())
                .bind("ids", ids.stream().map(CanonicalJson::key).toList()).map((row, metadata) -> {
                    var turn = codec.decode(row.get("workspace_snapshot", String.class), Turn.class);
                    if (!key(turn.turnId()).equals(row.get("id_key", String.class))
                            || !key(turn.conversationId()).equals(row.get("conversation_key", String.class))) {
                        throw new IllegalStateException("Turn scope mismatch");
                    }
                    return turn;
                }).all().collectMap(Turn::turnId);
    }

    private static boolean readable(Invocation invocation, Map<String, ToolChatLink> links, Map<String, Turn> turns) {
        var context = invocation.request().context();
        var conversation = invocation.conversation();
        if (conversation != null) {
            var turn = turns.get(conversation.turnId());
            return turn != null && conversation.conversationId().equals(turn.conversationId())
                    && turn.candidates().contains(AnswerCandidate.invocation(context.executionId()));
        }
        if (context.parentExecutionId() == null) return true;
        var link = links.get(context.executionId());
        var turn = link == null ? null : turns.get(link.turnId());
        return turn != null && link.conversationId().equals(turn.conversationId())
                && turn.candidates().contains(AnswerCandidate.run(context.parentExecutionId()));
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    /**
     * 同一快照内的活动会话及当前标题。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:31 ✾
     */
    record ActiveConversation(Conversation conversation, String title) {
    }

    /**
     * 回查根 Run 状态及当前会话关联所需的投影。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 07:23 ✾
     */
    private record RunLink(ToolChatRun run, ToolChatLink link) {
    }
}
