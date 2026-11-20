package com.arte.app.platform.ai;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.conversation.Turn;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.ToolChatBudget;
import com.arte.ainew.pojo.tool.ToolChatCommands;
import com.arte.ainew.pojo.tool.ToolChatLink;
import com.arte.ainew.pojo.tool.ToolChatRun;
import com.arte.ainew.pojo.tool.ToolChatRunEvent;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.pojo.tool.ToolChatStep;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolChatRunDigests;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolChatRunStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 响应式读取工具 Run、固定输入、步骤、会话关联及账本。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 05:42 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public final class R2dbcToolChatRunStore implements ToolChatRunStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcBudgetSettlementService budgets;
    private final ToolChatRunStore writes;

    public R2dbcToolChatRunStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                 R2dbcBudgetSettlementService budgets, @Qualifier("toolChatRunStore") ToolChatRunStore writes) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.budgets = budgets;
        this.writes = writes;
    }

    @Override
    public Mono<ToolChatRun> find(ExecutionOwner owner, String runId) {
        return state(owner, "run_key", runKey(runId));
    }

    @Override
    public Mono<ToolChatRun> accepted(ExecutionOwner owner, String idempotencyKey) {
        return state(owner, "idempotency_key", runKey(idempotencyKey));
    }

    private Mono<ToolChatRun> state(ExecutionOwner owner, String column, String id) {
        return database.sql("""
                SELECT run_key, version, state_digest, state_snapshot FROM arte_ai_tool_chat_run WHERE owner_key = :owner AND
                """ + column + " = :id").bind("owner", ownerKey(owner)).bind("id", id).map((row, metadata) ->
                new StoredState(row.get("run_key", String.class), row.get("version", Long.class),
                        row.get("state_digest", String.class), row.get("state_snapshot", String.class)))
                .one().publishOn(Schedulers.boundedElastic()).map(stored -> {
                    var run = decode(stored.payload(), stored.digest(), ToolChatRun.class);
                    if (!stored.run().equals(key(run.runId())) || !owner.equals(run.owner()) || stored.version() != run.version()) {
                        throw new IllegalStateException("Run index mismatch");
                    }
                    return run;
                });
    }

    @Override
    public Mono<ToolChatRunSnapshot> snapshot(ExecutionOwner owner, String runId) {
        return database.sql("""
                SELECT idempotency_key, submission_digest, input_digest, input_snapshot, deadline
                FROM arte_ai_tool_chat_run WHERE owner_key = :owner AND run_key = :id
                """).bind("owner", ownerKey(owner)).bind("id", runKey(runId)).map((row, metadata) ->
                new StoredInput(row.get("idempotency_key", String.class), row.get("submission_digest", String.class),
                        row.get("input_digest", String.class), row.get("input_snapshot", String.class), row.get("deadline", Long.class)))
                .one().publishOn(Schedulers.boundedElastic()).map(stored -> {
                    var input = decode(stored.payload(), stored.digest(), ToolChatRunSnapshot.class);
                    var context = input.context();
                    if (!runId.equals(context.executionId()) || !owner.equals(ExecutionOwners.from(context))
                            || !stored.command().equals(key(context.idempotencyKey())) || context.deadline().toEpochMilli() != stored.deadline()
                            || !stored.submission().equals(ToolChatRunDigests.submission(input))) {
                        throw new IllegalStateException("Run fixed input mismatch");
                    }
                    return input;
                });
    }

    @Override
    public Mono<ToolChatStep> step(ExecutionOwner owner, String runId, String childExecutionId) {
        String child = runKey(childExecutionId);
        return read(() -> ownedRun(owner, runId).flatMap(run -> database.sql("""
                SELECT child_key, payload_digest, snapshot FROM arte_ai_tool_chat_run_step WHERE run_key = :run AND child_key = :child
                """).bind("run", run).bind("child", child).map((row, metadata) -> storedStep(row)).one()
                .publishOn(Schedulers.boundedElastic()).map(row -> step(runId, row))));
    }

    @Override
    public Mono<List<ToolChatStep>> steps(ExecutionOwner owner, String runId) {
        return read(() -> find(owner, runId).flatMap(run -> database.sql("""
                        SELECT child_key, payload_digest, snapshot FROM arte_ai_tool_chat_run_step WHERE run_key = :run ORDER BY child_key LIMIT 133
                        """).bind("run", runKey(runId)).map((row, metadata) -> storedStep(row)).all()
                .publishOn(Schedulers.boundedElastic()).map(row -> step(runId, row)).collectList().doOnNext(steps -> {
                    if (steps.size() != run.modelSteps() + run.toolSteps()
                            || steps.stream().filter(s -> s.input() instanceof ToolChatStep.Model).count() != run.modelSteps()) {
                        throw new IllegalStateException("Run step count mismatch");
                    }
                })).defaultIfEmpty(List.of()));
    }

    @Override
    public Mono<ToolChatLink> link(ExecutionOwner owner, String runId) {
        return read(() -> ownedRun(owner, runId).flatMap(run -> database.sql("""
                SELECT conversation_id, turn_id, conversation_version, final_invocation_id FROM arte_ai_tool_chat_link WHERE run_key = :run
                """).bind("run", run).map((row, metadata) -> new ToolChatLink(runId, row.get("conversation_id", String.class),
                row.get("turn_id", String.class), row.get("conversation_version", Long.class), row.get("final_invocation_id", String.class))).one()));
    }

    @Override
    public Mono<List<ToolChatRunEvent>> events(ExecutionOwner owner, String runId, long after, int limit) {
        ContractChecks.range(after, "Run cursor", 0, Long.MAX_VALUE);
        ContractChecks.range(limit, "Run event limit", 1, 100);
        return read(() -> ownedRun(owner, runId).flatMap(run -> database.sql("""
                SELECT sequence_no, snapshot FROM arte_ai_tool_chat_run_event WHERE run_key = :run AND sequence_no > :after
                ORDER BY sequence_no LIMIT :size
                """).bind("run", run).bind("after", after).bind("size", limit).map((row, metadata) -> {
            var event = codec.decode(row.get("snapshot", String.class), ToolChatRunEvent.class);
            if (!runId.equals(event.runId()) || event.sequence() != row.get("sequence_no", Long.class) || event.sequence() <= after) {
                throw new IllegalStateException("Run event identity mismatch");
            }
            return event;
        }).all().collectList()).defaultIfEmpty(List.of()));
    }

    @Override
    public Mono<List<ToolChatBudget>> budgets(ExecutionOwner owner, String runId) {
        return read(() -> snapshot(owner, runId).flatMap(input -> budgets.runBudgets(runId, false).doOnNext(values -> {
            var plan = input.budgetPlan();
            if (plan == null ? !values.isEmpty() : !values.stream().map(ToolChatBudget::limit).toList().equals(plan.limits())) {
                throw new IllegalStateException("Run budget projection is missing or differs from fixed plan");
            }
        })).defaultIfEmpty(List.of()));
    }

    @Override
    public Mono<Boolean> cancellationRequested(ExecutionOwner owner, String runId) {
        return read(() -> ownedRun(owner, runId).flatMap(run -> database.sql("""
                SELECT command_key FROM arte_ai_tool_chat_run_command WHERE run_key = :run AND command_key = :command
                """).bind("run", run).bind("command", ToolChatCommands.CANCEL_MARKER).mapValue(String.class).one().hasElement()).defaultIfEmpty(false));
    }

    private Mono<String> ownedRun(ExecutionOwner owner, String runId) {
        return database.sql("SELECT run_key FROM arte_ai_tool_chat_run WHERE owner_key = :owner AND run_key = :run")
                .bind("owner", ownerKey(owner)).bind("run", runKey(runId)).mapValue(String.class).one();
    }

    private <T> Mono<T> read(Supplier<Mono<T>> query) {
        return transactions.isTransactionActive().flatMap(active -> active ? Mono.defer(query) : transactions.readOnly(query));
    }

    private static String runKey(String id) {
        return key(ContractChecks.id(id, "Run identifier"));
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    private <T> T decode(String payload, String digest, Class<T> type) {
        if (!CanonicalJson.sha256(payload).equals(digest)) throw new IllegalStateException("Run record checksum mismatch");
        return codec.decode(payload, type);
    }

    private static StoredStep storedStep(Row row) {
        return new StoredStep(row.get("child_key", String.class), row.get("payload_digest", String.class), row.get("snapshot", String.class));
    }

    private ToolChatStep step(String runId, StoredStep stored) {
        var step = decode(stored.payload(), stored.digest(), ToolChatStep.class);
        if (!runId.equals(step.runId()) || !stored.child().equals(key(step.childExecutionId()))) {
            throw new IllegalStateException("Run step identity mismatch");
        }
        return step;
    }

    @Override
    public Mono<StoreOutcome<ToolChatRun>> accept(ToolChatRunSnapshot snapshot, Consumer<ToolChatRunSnapshot> authorization) {
        return writes.accept(snapshot, authorization);
    }

    @Override
    public Mono<StoreOutcome<ToolChatRun>> acceptChat(ToolChatRunSnapshot snapshot, Turn turn, long expectedConversationVersion,
                                                     Consumer<ToolChatRunSnapshot> authorization) {
        return writes.acceptChat(snapshot, turn, expectedConversationVersion, authorization);
    }

    @Override
    public Mono<List<ToolChatCommands.Lease>> claim(String workerId, int limit, Duration leaseDuration) {
        return writes.claim(workerId, limit, leaseDuration);
    }

    @Override
    public Mono<StoreOutcome<ToolChatCommands.Lease>> renew(ToolChatCommands.Lease lease, Duration duration) {
        return writes.renew(lease, duration);
    }

    @Override
    public Mono<StoreOutcome<ToolChatCommands.Lease>> park(ToolChatCommands.Lease lease, Duration delay) {
        return writes.park(lease, delay);
    }

    @Override
    public Mono<StoreOutcome<ToolChatRun>> cancel(ExecutionOwner owner, String runId, String commandKey, Consumer<ToolChatCommands.Guard> authorization) {
        return writes.cancel(owner, runId, commandKey, authorization);
    }

    @Override
    public Mono<StoreOutcome<ToolChatCommands.Receipt>> advance(ToolChatCommands.Advance command, Consumer<ToolChatCommands.Guard> authorization) {
        return writes.advance(command, authorization);
    }

    @Override
    public Mono<StoreOutcome<ToolChatRun>> wake(ExecutionOwner owner, String runId) {
        return writes.wake(owner, runId);
    }

    /**
     * Run 索引及待校验的状态字节。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 05:42 ✾
     */
    private record StoredState(String run, long version, String digest, String payload) {
    }

    /**
     * 固定输入的索引及序列化内容。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 05:42 ✾
     */
    private record StoredInput(String command, String submission, String digest, String payload, long deadline) {
    }

    /**
     * 子步骤的索引和待校验的固定内容。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 05:42 ✾
     */
    private record StoredStep(String child, String digest, String payload) {
    }
}
