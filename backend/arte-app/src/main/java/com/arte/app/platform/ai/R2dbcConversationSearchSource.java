package com.arte.app.platform.ai;

import com.arte.ainew.application.search.ConversationSearchEvidence;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.conversation.Conversation;
import com.arte.ainew.pojo.conversation.Turn;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.search.SearchIndexRecord;
import com.arte.ainew.pojo.search.SearchSync.*;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.search.ConversationSearchSource;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 以当前数据库快照和批量归档资格构造会话索引的标题、问题及回答。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 13:40 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.ai-new.enabled", "arte.ai-new-search.enabled"}, havingValue = "true")
@ConditionalOnExpression("${arte.ai-new-search.initialize-on-startup:false} || ${arte.ai-new-search.scan-enabled:false} || ${arte.ai-new-search.backfill-enabled:false} || ${arte.ai-new-search.reconcile-enabled:false}")
public final class R2dbcConversationSearchSource implements ConversationSearchSource.Reactive {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcConversationContentVisibility visibility;
    private final R2dbcExecutionResultStore results;

    public R2dbcConversationSearchSource(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                         R2dbcConversationContentVisibility visibility, R2dbcExecutionResultStore results) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.visibility = visibility;
        this.results = results;
    }

    @Override
    public Mono<List<Unit>> scan(Kind kind, String after, int size) {
        if (size < 1 || size > 100) return Mono.error(new IllegalArgumentException("Invalid source batch size"));
        return database.sql("SELECT id_key FROM " + table(kind) + " WHERE id_key > :after ORDER BY id_key LIMIT :limit")
                .bind("after", after).bind("limit", size).mapValue(String.class).all().map(id -> new Unit(kind, id)).collectList();
    }

    @Override
    public Mono<ConversationSearchSource.ReactiveBatch> batch(List<Work> work) {
        if (work.size() > 100) return Mono.error(new IllegalArgumentException("Eligibility batch exceeds limit"));
        return transactions.readOnly(() -> Flux.fromIterable(work).concatMap(item ->
                        locate(item.unit()).map(Located::scope).onErrorResume(RuntimeException.class, failure -> Mono.empty())
                                .switchIfEmpty(Mono.justOrEmpty(item.scope())), 1).collectList())
                .flatMap(scopes -> {
                    var groups = new LinkedHashMap<ExecutionOwner, Set<String>>();
                    scopes.forEach(scope -> groups.computeIfAbsent(scope.owner(), ignored -> new LinkedHashSet<>()).add(scope.conversationId()));
                    var batch = new ReadBatch(groups);
                    return batch.refreshEligibility().thenReturn(batch);
                });
    }

    /**
     * 当前工作批次的归档结果。每次发送前重新批量读取。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:40 ✾
     */
    private final class ReadBatch implements ConversationSearchSource.ReactiveBatch {
        private final Map<ExecutionOwner, Set<String>> groups;
        private Map<Scope, Boolean> decisions = Map.of();

        private ReadBatch(Map<ExecutionOwner, Set<String>> groups) {
            this.groups = groups;
        }

        @Override
        public Mono<Void> refreshEligibility() {
            return Flux.fromIterable(groups.entrySet()).concatMap(group ->
                            visibility.archived(group.getKey(), group.getValue(), Duration.ofSeconds(5))
                                    .flatMapMany(archived -> Flux.fromIterable(group.getValue()).map(id ->
                                            Map.entry(new Scope(group.getKey(), id), archived.contains(id))))
                                    .onErrorResume(RuntimeException.class, ignored -> Flux.empty()), 1)
                    .collectMap(Map.Entry::getKey, Map.Entry::getValue).doOnNext(current -> decisions = current).then();
        }

        @Override
        public Mono<Snapshot> read(Unit unit, Scope previous) {
            return transactions.readOnly(() -> locate(unit).flatMap(found -> {
                var scope = found.scope();
                if (previous != null && !previous.equals(scope))
                    return Mono.error(new IllegalStateException("Immutable source scope changed"));
                if (archived(scope)) return Mono.just(new Snapshot(unit, scope, Disposition.ARCHIVED, List.of()));
                return metadata(found.conversation()).flatMap(metadata -> {
                    if (found.conversation().state() != Conversation.State.ACTIVE || !metadata.active())
                        return Mono.just(new Snapshot(unit, scope, Disposition.REMOVED, List.of()));
                    return project(unit, found, metadata.title());
                });
            }).switchIfEmpty(Mono.defer(() -> {
                if (unit.kind() == Kind.I) return snapshot(unit.kind(), unit.key(), Invocation.class)
                        .filter(invocation -> invocation.conversation() == null)
                        .flatMap(invocation -> visibility.finalLinks(ExecutionOwners.from(invocation.request().context()), List.of(invocation)))
                        .filter(Map::isEmpty).map(ignored -> new Snapshot(unit, null, Disposition.SKIP, List.of()))
                        .switchIfEmpty(Mono.fromSupplier(() -> missing(unit, previous)));
                return Mono.fromSupplier(() -> missing(unit, previous));
            })));
        }

        private boolean archived(Scope scope) {
            var archived = decisions.get(scope);
            if (archived == null) throw new EligibilityUnavailable(scope);
            return archived;
        }

        private Snapshot missing(Unit unit, Scope scope) {
            return new Snapshot(unit, scope, scope != null && archived(scope) ? Disposition.ARCHIVED : Disposition.REMOVED, List.of());
        }
    }

    private Mono<Located> locate(Unit unit) {
        return switch (unit.kind()) {
            case C -> snapshot(Kind.C, unit.key(), Conversation.class).map(found -> {
                requireIdentity(unit.key(), found.conversationId());
                return new Located(found, found, null);
            });
            case T -> snapshot(Kind.T, unit.key(), Turn.class).flatMap(turn -> {
                requireIdentity(unit.key(), turn.turnId());
                return conversation(turn.conversationId()).map(found -> new Located(found, turn, null));
            });
            case I -> snapshot(Kind.I, unit.key(), Invocation.class).flatMap(invocation -> {
                var context = invocation.request().context();
                requireIdentity(unit.key(), context.executionId());
                var link = invocation.conversation();
                if (link != null) return conversation(link.conversationId()).map(found -> new Located(found, invocation, link.turnId()));
                return visibility.finalLinks(ExecutionOwners.from(context), List.of(invocation)).flatMap(links ->
                        Mono.justOrEmpty(links.get(context.executionId())).flatMap(current ->
                                conversation(current.conversationId()).map(found -> new Located(found, invocation, current.turnId()))));
            });
        };
    }

    private Mono<Conversation> conversation(String id) {
        return snapshot(Kind.C, key(id), Conversation.class).doOnNext(found -> requireIdentity(key(id), found.conversationId()));
    }

    private Mono<Snapshot> project(Unit unit, Located found, String title) {
        var scope = found.scope();
        var c = found.conversation();
        return switch (found.value()) {
            case Conversation ignored -> Mono.just(new Snapshot(unit, scope, Disposition.LIVE,
                    List.of(SearchIndexRecord.title(c.owner(), c.conversationId(), title, c.createdAt(), 1))));
            case Turn turn -> {
                var text = text(turn.userMessage());
                yield Mono.just(new Snapshot(unit, scope, Disposition.LIVE, text.isBlank() ? List.of()
                        : List.of(SearchIndexRecord.message(c.owner(), c.conversationId(), turn.turnId(), turn.userMessage().messageId(), null,
                        0, turn.sequence(), text, turn.createdAt(), false, 1))));
            }
            case Invocation invocation -> projectAnswer(unit, found, invocation);
            default -> Mono.error(new IllegalStateException("Unsupported source"));
        };
    }

    private Mono<Snapshot> projectAnswer(Unit unit, Located located, Invocation invocation) {
        var scope = located.scope();
        var context = invocation.request().context();
        if (!scope.owner().equals(ExecutionOwners.from(context))) return Mono.error(new IllegalStateException("Invocation owner mismatch"));
        var empty = new Snapshot(unit, scope, Disposition.LIVE, List.of());
        if (invocation.request().kind() != CapabilityDescriptor.Kind.GENERATION || located.turnId() == null) return Mono.just(empty);
        return snapshot(Kind.T, key(located.turnId()), Turn.class).flatMap(turn -> {
            requireIdentity(key(located.turnId()), turn.turnId());
            if (!turn.conversationId().equals(scope.conversationId())) return Mono.error(new IllegalStateException("Turn scope mismatch"));
            int ordinal = turn.candidates().indexOf(ConversationSearchEvidence.candidate(invocation));
            if (ordinal < 0 || !invocation.state().terminal() || invocation.result() == null
                    || invocation.request().input() instanceof GenerationRequest request && !request.sources().isEmpty()) return Mono.just(empty);
            if (!"model-result".equals(invocation.result().resultType())) return Mono.error(new IllegalStateException("Generation result type mismatch"));
            return results.searchResultEvidence(scope.owner(), List.of(invocation)).flatMap(proof -> {
                var result = proof.apply(invocation);
                if (result == null) return Mono.error(new MissingResult(scope));
                return generated(scope.conversationId(), context.executionId(), invocation.activeAttemptId()).singleOptional()
                        .map(time -> new Snapshot(unit, scope, Disposition.LIVE, result.value().outputs().stream().map(message ->
                                        Map.entry(message.messageId(), text(message))).filter(message -> !message.getValue().isBlank())
                                .map(message -> SearchIndexRecord.message(scope.owner(), scope.conversationId(), turn.turnId(), message.getKey(),
                                        context.executionId(), ordinal + 1, turn.sequence(), message.getValue(), time.orElse(null),
                                        invocation.result().partial(), 1).withSourceRef(invocation.result().resultId())).toList()));
            });
        }).defaultIfEmpty(empty);
    }

    private Mono<Instant> generated(String conversation, String invocation, String attempt) {
        return database.sql("""
                SELECT generated_micros FROM arte_ai_conversation_message_fact WHERE conversation_key = :conversation AND fact_key = :fact
                """).bind("conversation", key(conversation)).bind("fact", key("ASSISTANT", invocation, attempt))
                .map((row, metadata) -> java.util.Optional.ofNullable(row.get("generated_micros", Long.class))).one().flatMap(Mono::justOrEmpty)
                .map(micros -> Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000), Math.floorMod(micros, 1_000_000) * 1000));
    }

    private Mono<Metadata> metadata(Conversation conversation) {
        var owner = conversation.owner();
        return database.sql("""
                SELECT title, active, owner_key, conversation_id FROM arte_ai_conversation_metadata WHERE id_key = :id
                """).bind("id", key(conversation.conversationId())).map((row, metadata) -> {
            if (!key(owner.tenantId(), owner.workspaceId(), owner.subjectId()).equals(row.get("owner_key", String.class))
                    || !conversation.conversationId().equals(row.get("conversation_id", String.class))) throw new IllegalStateException("Metadata owner mismatch");
            return new Metadata(row.get("title", String.class), Boolean.TRUE.equals(row.get("active", Boolean.class)));
        }).one().defaultIfEmpty(new Metadata(conversation.title(), true));
    }

    private <T> Mono<T> snapshot(Kind kind, String id, Class<T> type) {
        return database.sql("SELECT workspace_snapshot FROM " + table(kind) + " WHERE id_key = :id")
                .bind("id", id).mapValue(String.class).one().map(body -> codec.decode(body, type));
    }

    private static String table(Kind kind) {
        return switch (kind) {
            case C -> "arte_ai_conversation";
            case T -> "arte_ai_turn";
            case I -> "arte_ai_invocation";
        };
    }

    private static void requireIdentity(String indexed, String id) {
        if (!indexed.equals(key(id))) throw new IllegalStateException("Search source identity mismatch");
    }

    private static String text(ChatMessage message) {
        return message.content().stream().filter(ChatMessage.Text.class::isInstance).map(ChatMessage.Text.class::cast)
                .map(ChatMessage.Text::text).collect(Collectors.joining("\n"));
    }

    /**
     * 已定位的来源及所属会话。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:40 ✾
     */
    private record Located(Conversation conversation, Object value, String turnId) {
        Scope scope() {
            return new Scope(conversation.owner(), conversation.conversationId());
        }
    }

    /**
     * 当前会话标题及可见状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:40 ✾
     */
    private record Metadata(String title, boolean active) {
    }
}
