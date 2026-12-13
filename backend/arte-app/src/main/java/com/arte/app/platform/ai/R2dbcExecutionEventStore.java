package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionEvent;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.execution.Attempt;
import com.arte.ai.pojo.execution.ExecutionCommands.Append;
import com.arte.ai.pojo.execution.ExecutionPayload;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.ai.pojo.generation.GenerationEvent;
import com.arte.ai.spi.persistence.ExecutionEventStore;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.ExecutionFact;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static com.arte.ai.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 使用 R2DBC 保存模型输出、重放事件及推进安全裁剪游标。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:36 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcExecutionEventStore implements ExecutionEventStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcExecutionAttemptStore attempts;

    public R2dbcExecutionEventStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                    R2dbcBudgetSettlementService executions, R2dbcExecutionAttemptStore attempts) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.executions = executions;
        this.attempts = attempts;
    }

    @Override
    public Mono<StoreOutcome<List<ExecutionEvent<?>>>> appendBatch(Append command) {
        var guard = command.guard();
        var target = guard.invocation();
        String operation = key("append", command.batchKey());
        return outcome(() -> transactions.required(() -> executions.lockInvocation(target.owner(), target.invocationId()).flatMap(fact -> {
            String digest = appendDigest(command, fact.executionId());
            return database.sql("""
                    SELECT digest, first_sequence, event_count FROM arte_ai_operation WHERE invocation_key = :id AND operation_key = :operation FOR UPDATE
                    """).bind("id", key(fact.executionId())).bind("operation", operation).map((row, metadata) -> {
                require(digest.equals(row.get("digest", String.class)), IDEMPOTENCY_CONFLICT);
                long first = row.get("first_sequence", Long.class);
                int count = row.get("event_count", Integer.class);
                return page(fact.executionId(), first - 1, count).map(events -> {
                    require(events.size() == count && !events.isEmpty() && events.getFirst().sequence() == first, CURSOR_EXPIRED);
                    return StoreOutcome.replayed(events);
                });
            }).one().flatMap(replay -> replay).switchIfEmpty(Mono.defer(() ->
                    attempts.guardedAttempt(fact, guard).flatMap(attempt -> saveBatch(command, fact, attempt, operation, digest))));
        })));
    }

    private String appendDigest(Append command, String execution) {
        var evidence = new ArrayList<String>(command.batches().size() + 1);
        evidence.add(command.guard().attemptId());
        for (var batch : command.batches()) {
            evidence.add(codec.encode(output(execution, command.guard().attemptId(), 1, Instant.EPOCH, batch)));
        }
        return key(evidence.toArray(String[]::new));
    }

    private Mono<StoreOutcome<List<ExecutionEvent<?>>>> saveBatch(Append command, ExecutionFact fact, Attempt attempt, String operation, String digest) {
        require(!fact.invocation().state().terminal() && attempt.state() == Attempt.State.RUNNING
                && attempt.dispatch() != Attempt.Dispatch.NOT_STARTED, INVALID_STATE);
        var owner = command.guard().invocation().owner();
        return database.sql("SELECT purpose FROM arte_ai_attempt WHERE id_key = :id FOR UPDATE")
                .bind("id", key(attempt.attemptId())).mapValue(String.class).one().filter("EXECUTE"::equals)
                .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).then(executions.databaseTime()).flatMap(now -> {
                    require(attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
                    List<ExecutionEvent<?>> events = new ArrayList<>(command.batches().size());
                    List<String> snapshots = new ArrayList<>(command.batches().size());
                    long sequence = fact.nextSequence();
                    long bytes = 0L;
                    for (var batch : command.batches()) {
                        sequence = Math.incrementExact(sequence);
                        var event = output(fact.executionId(), attempt.attemptId(), sequence, now, batch);
                        String encoded = codec.encode(event);
                        bytes = Math.addExact(bytes, encoded.getBytes(StandardCharsets.UTF_8).length);
                        events.add(event);
                        snapshots.add(encoded);
                    }
                    require(bytes <= fact.invocation().request().options().maxOutputBytes() - fact.writtenBytes(), INVALID_STATE);
                    String invocationKey = key(fact.executionId());
                    return Flux.range(0, events.size()).concatMap(i -> executions.persistEvent(owner, events.get(i), snapshots.get(i))).then()
                            .then(assistantMessage(fact.invocation(), owner, events))
                            .then(writeOne(database.sql("UPDATE arte_ai_invocation SET written_bytes = written_bytes + :bytes WHERE id_key = :id")
                                    .bind("bytes", bytes).bind("id", invocationKey)))
                            .then(writeOne(database.sql("""
                                    INSERT INTO arte_ai_operation (invocation_key, operation_key, digest, first_sequence, event_count)
                                    VALUES (:id, :operation, :digest, :first, :count)
                                    """).bind("id", invocationKey).bind("operation", operation).bind("digest", digest)
                                    .bind("first", events.getFirst().sequence()).bind("count", events.size())))
                            .thenReturn(StoreOutcome.applied(List.copyOf(events)));
                });
    }

    private Mono<Void> assistantMessage(Invocation invocation, ExecutionOwner owner, List<ExecutionEvent<?>> events) {
        if (invocation.conversation() == null) return Mono.empty();
        var visible = events.stream().filter(event -> event.payload() instanceof ExecutionPayload.OutputBatch batch
                && batch.events().stream().anyMatch(GenerationEvent.TextDelta.class::isInstance)).findFirst();
        if (visible.isEmpty()) return Mono.empty();
        var event = visible.get();
        String conversation = key(invocation.conversation().conversationId());
        String fact = key("ASSISTANT", event.executionId(), event.attemptId());
        long micros = Math.addExact(Math.multiplyExact(event.occurredAt().getEpochSecond(), 1_000_000L), event.occurredAt().getNano() / 1000);
        String ownerKey = key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        return messageFact(database, conversation, fact, false).hasElement().flatMap(alreadyRecorded -> {
            if (alreadyRecorded) return Mono.empty();
            return database.sql("SELECT owner_key FROM arte_ai_conversation WHERE id_key = :id FOR UPDATE")
                    .bind("id", conversation).mapValue(String.class).one().filter(ownerKey::equals)
                    .flatMap(ignored -> recordAssistantMessage(database, conversation, ownerKey, fact, micros));
        });
    }

    static Mono<Void> recordAssistantMessage(DatabaseClient database, String conversation, String owner, String fact, long micros) {
        return database.sql("""
                SELECT id_key FROM arte_ai_conversation_metadata WHERE id_key = :id AND owner_key = :owner FOR UPDATE
                """).bind("id", conversation).bind("owner", owner).mapValue(String.class).one()
                .flatMap(ignored -> messageFact(database, conversation, fact, true).hasElement().flatMap(found -> {
                    if (found) return Mono.empty();
                    return writeOne(database.sql("""
                                INSERT INTO arte_ai_conversation_message_fact (conversation_key, fact_key, message_role, generated_micros)
                                VALUES (:id, :fact, 'ASSISTANT', :at)
                                """).bind("id", conversation).bind("fact", fact).bind("at", micros))
                            .then(database.sql("""
                                        UPDATE arte_ai_conversation_metadata
                                        SET sort_micros = GREATEST(COALESCE(last_message_micros, :at), :at),
                                            last_message_micros = GREATEST(COALESCE(last_message_micros, :at), :at)
                                        WHERE id_key = :id
                                        """).bind("at", micros).bind("id", conversation).then());
                }));
    }

    private static Mono<Long> messageFact(DatabaseClient database, String conversation, String fact, boolean lock) {
        return database.sql("""
                SELECT generated_micros FROM arte_ai_conversation_message_fact WHERE conversation_key = :id AND fact_key = :fact
                """ + (lock ? " FOR UPDATE" : "")).bind("id", conversation).bind("fact", fact).mapValue(Long.class).one();
    }

    @Override
    public Mono<StoreOutcome<Page>> replay(ExecutionOwner owner, ExecutionEvent.Cursor cursor, int limit) {
        ContractChecks.range(limit, "limit", 1, 256);
        return outcome(() -> read(() -> database.sql("""
                SELECT workspace_snapshot, retained_after FROM arte_ai_invocation WHERE id_key = :id
                """).bind("id", key(cursor.executionId())).map((row, metadata) -> {
            var invocation = codec.decode(row.get("workspace_snapshot", String.class), Invocation.class);
            require(owner.equals(ExecutionOwners.from(invocation.request().context())), OWNER_MISMATCH);
            require(cursor.executionId().equals(invocation.request().context().executionId()), INVALID_STATE);
            long retained = row.get("retained_after", Long.class);
            require(cursor.afterSequence() >= retained, CURSOR_EXPIRED);
            return retained;
        }).one().switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND))).flatMap(retained -> page(cursor.executionId(), cursor.afterSequence(), limit)
                .map(events -> StoreOutcome.applied(new Page(events, new ExecutionEvent.Cursor(cursor.executionId(),
                        events.isEmpty() ? cursor.afterSequence() : events.getLast().sequence()), retained))))));
    }

    @Override
    public Mono<Boolean> hasEventsAfter(ExecutionOwner owner, ExecutionEvent.Cursor cursor) {
        var ownerKey = key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        return read(() -> database.sql("""
                SELECT next_sequence FROM arte_ai_invocation WHERE id_key = :id AND owner_key = :owner
                """).bind("id", key(cursor.executionId())).bind("owner", ownerKey)
                .mapValue(Long.class).one().switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                .map(sequence -> sequence > cursor.afterSequence()));
    }

    @Override
    public Mono<StoreOutcome<ExecutionEvent.Cursor>> discardThrough(ExecutionOwner owner, String invocationId, long throughSequence) {
        ContractChecks.range(throughSequence, "throughSequence", 0, Long.MAX_VALUE);
        return outcome(() -> transactions.required(() -> executions.lockInvocation(owner, invocationId).flatMap(fact -> {
            require(fact.invocation().state().terminal() && fact.invocation().state() != Invocation.State.UNKNOWN, INVALID_STATE);
            String id = key(invocationId);
            return database.sql("SELECT retained_after FROM arte_ai_invocation WHERE id_key = :id FOR UPDATE").bind("id", id).mapValue(Long.class).one()
                    .flatMap(retained -> {
                        require(throughSequence >= retained && throughSequence <= fact.nextSequence(), VERSION_CONFLICT);
                        return database.sql("""
                                SELECT message_key FROM arte_ai_outbox WHERE invocation_key = :id AND kind = 'EVENT'
                                    AND sequence_no <= :through AND delivered = 0 LIMIT 1
                                """).bind("id", id).bind("through", throughSequence).mapValue(String.class).one().hasElement();
                    }).flatMap(undelivered -> {
                        require(!undelivered, INVALID_STATE);
                        return database.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id AND sequence_no <= :through")
                                .bind("id", id).bind("through", throughSequence).then()
                                .then(database.sql("UPDATE arte_ai_invocation SET retained_after = :through WHERE id_key = :id")
                                        .bind("through", throughSequence).bind("id", id).then())
                                .thenReturn(StoreOutcome.applied(new ExecutionEvent.Cursor(invocationId, throughSequence)));
                    });
        })));
    }

    private Mono<List<ExecutionEvent<?>>> page(String execution, long after, int limit) {
        return database.sql("""
                SELECT sequence_no, workspace_snapshot FROM arte_ai_event WHERE invocation_key = :id AND sequence_no > :after
                ORDER BY sequence_no LIMIT :limit
                """).bind("id", key(execution)).bind("after", after).bind("limit", limit)
                .<ExecutionEvent<?>>map((row, metadata) -> {
                    var event = codec.decode(row.get("workspace_snapshot", String.class), ExecutionEvent.class);
                    if (!execution.equals(event.executionId()) || event.sequence() != row.get("sequence_no", Long.class)) {
                        throw new IllegalStateException("Execution event identity mismatch");
                    }
                    return event;
                }).all().collectList().map(List::copyOf);
    }

    private static ExecutionEvent<ExecutionPayload.OutputBatch> output(String execution, String attempt, long sequence,
                                                                        Instant now, ExecutionPayload.OutputBatch batch) {
        return new ExecutionEvent<>(1, execution, attempt, sequence, ExecutionEvent.Kind.OUTPUT, now, "output-batch", 1, batch);
    }

    private <T> Mono<T> read(Supplier<Mono<T>> work) {
        return transactions.isTransactionActive().flatMap(active -> active ? Mono.defer(work) : transactions.readOnly(work));
    }

    private <T> Mono<StoreOutcome<T>> outcome(Supplier<Mono<StoreOutcome<T>>> work) {
        return Mono.defer(work).onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }
}
