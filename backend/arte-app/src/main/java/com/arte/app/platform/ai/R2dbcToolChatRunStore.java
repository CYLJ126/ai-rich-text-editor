package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.binding.ToolBindingConstraints;
import com.arte.ainew.application.tool.chat.ToolChatRunTransition;
import com.arte.ainew.application.tool.schema.ToolSchemaValidator;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.ainew.pojo.budget.Money;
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
import com.arte.ainew.serialization.ToolCatalogDigests;
import com.arte.ainew.serialization.ToolChatRunDigests;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolChatRunStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.IDEMPOTENCY_CONFLICT;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.LEASE_LOST;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.OWNER_MISMATCH;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.VERSION_CONFLICT;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 响应式存储工具 Run、固定输入、停止命令及工作信号。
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
    private final R2dbcExecutionOutboxStore locks;
    private final R2dbcConversationAdmission conversations;
    private final ToolSchemaValidator schemas = new ToolSchemaValidator();

    public R2dbcToolChatRunStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                 R2dbcBudgetSettlementService budgets,
                                 Optional<R2dbcExecutionOutboxStore> locks,
                                 @Value("${arte.ai-new-chat-command.gate-enabled:false}") boolean commandGateEnabled) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.budgets = budgets;
        this.locks = locks.orElse(null);
        this.conversations = locks.map(outbox -> new R2dbcConversationAdmission(database, codec, budgets, outbox, commandGateEnabled)).orElse(null);
    }

    @Override
    public Mono<ToolChatRun> find(ExecutionOwner owner, String runId) {
        return state(owner, "run_key", runKey(runId), false);
    }

    @Override
    public Mono<ToolChatRun> accepted(ExecutionOwner owner, String idempotencyKey) {
        return state(owner, "idempotency_key", runKey(idempotencyKey), false);
    }

    private Mono<ToolChatRun> state(ExecutionOwner owner, String column, String id, boolean lock) {
        return database.sql("""
                SELECT run_key, version, state_digest, state_snapshot FROM arte_ai_tool_chat_run WHERE owner_key = :owner AND
                """ + column + " = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("owner", ownerKey(owner)).bind("id", id).map((row, metadata) -> storedState(row))
                .one().publishOn(Schedulers.boundedElastic()).map(stored -> state(owner, stored));
    }

    @Override
    public Mono<ToolChatRunSnapshot> snapshot(ExecutionOwner owner, String runId) {
        return database.sql("""
                SELECT idempotency_key, submission_digest, input_digest, input_snapshot, deadline
                FROM arte_ai_tool_chat_run WHERE owner_key = :owner AND run_key = :id
                """).bind("owner", ownerKey(owner)).bind("id", runKey(runId)).map((row, metadata) -> storedInput(row))
                .one().publishOn(Schedulers.boundedElastic()).map(stored -> input(owner, runId, stored));
    }

    private Mono<ToolChatCommands.Guard> guard(ExecutionOwner owner, String runId, boolean lock) {
        return guard(owner, "run_key", runKey(runId), lock);
    }

    private Mono<ToolChatCommands.Guard> guard(ExecutionOwner owner, String column, String id, boolean lock) {
        return database.sql("""
                SELECT run_key, version, state_digest, state_snapshot,
                       idempotency_key, submission_digest, input_digest, input_snapshot, deadline
                FROM arte_ai_tool_chat_run WHERE owner_key = :owner AND
                """ + column + " = :id" + (lock ? " FOR UPDATE" : "")).bind("owner", ownerKey(owner)).bind("id", id)
                .map((row, metadata) -> Tuples.of(storedInput(row), storedState(row))).one()
                .publishOn(Schedulers.boundedElastic())
                .map(stored -> {
                    var run = state(owner, stored.getT2());
                    return new ToolChatCommands.Guard(input(owner, run.runId(), stored.getT1()), run);
                });
    }

    private static StoredState storedState(Row row) {
        return new StoredState(row.get("run_key", String.class), row.get("version", Long.class),
                row.get("state_digest", String.class), row.get("state_snapshot", String.class));
    }

    private static StoredInput storedInput(Row row) {
        return new StoredInput(row.get("idempotency_key", String.class), row.get("submission_digest", String.class),
                row.get("input_digest", String.class), row.get("input_snapshot", String.class), row.get("deadline", Long.class));
    }

    private ToolChatRun state(ExecutionOwner owner, StoredState stored) {
        var run = state(stored);
        if (!owner.equals(run.owner())) throw new IllegalStateException("Run owner mismatch");
        return run;
    }

    private ToolChatRun state(StoredState stored) {
        var run = decode(stored.payload(), stored.digest(), ToolChatRun.class);
        if (!stored.run().equals(key(run.runId())) || stored.version() != run.version()) {
            throw new IllegalStateException("Run index mismatch");
        }
        return run;
    }

    private ToolChatRunSnapshot input(ExecutionOwner owner, String runId, StoredInput stored) {
        var input = decode(stored.payload(), stored.digest(), ToolChatRunSnapshot.class);
        var context = input.context();
        if (!runId.equals(context.executionId()) || !owner.equals(ExecutionOwners.from(context))
                || !stored.command().equals(key(context.idempotencyKey())) || context.deadline().toEpochMilli() != stored.deadline()
                || !stored.submission().equals(ToolChatRunDigests.submission(input))) {
            throw new IllegalStateException("Run fixed input mismatch");
        }
        return input;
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
        return read(() -> find(owner, runId).flatMap(run -> steps(run, false)).defaultIfEmpty(List.of()));
    }

    private Mono<List<ToolChatStep>> steps(ToolChatRun run, boolean lock) {
        return database.sql("""
                SELECT child_key, payload_digest, snapshot FROM arte_ai_tool_chat_run_step WHERE run_key = :run ORDER BY child_key LIMIT 133
                """ + (lock ? " FOR UPDATE" : "")).bind("run", runKey(run.runId())).map((row, metadata) -> storedStep(row)).all()
                .publishOn(Schedulers.boundedElastic()).map(row -> step(run.runId(), row)).collectList().doOnNext(steps -> {
                    if (steps.size() != run.modelSteps() + run.toolSteps()
                            || steps.stream().filter(s -> s.input() instanceof ToolChatStep.Model).count() != run.modelSteps()) {
                        throw new IllegalStateException("Run step count mismatch");
                    }
                });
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
        return read(() -> ownedRun(owner, runId).flatMap(run -> markerExists(run, false)).defaultIfEmpty(false));
    }

    private Mono<Boolean> markerExists(String run, boolean lock) {
        return database.sql("""
                SELECT command_key FROM arte_ai_tool_chat_run_command WHERE run_key = :run AND command_key = :command
                """ + (lock ? " FOR UPDATE" : ""))
                .bind("run", run).bind("command", ToolChatCommands.CANCEL_MARKER).mapValue(String.class).one().hasElement();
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
        return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
    }

    @Override
    public Mono<StoreOutcome<ToolChatRun>> acceptChat(ToolChatRunSnapshot snapshot, Turn turn, long expectedConversationVersion,
                                                     Consumer<ToolChatRunSnapshot> authorization) {
        return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
    }

    @Override
    public boolean supportsReactiveAdmission() {
        return locks != null;
    }

    @Override
    public Mono<StoreOutcome<ToolChatRun>> acceptReactive(ToolChatRunSnapshot snapshot, Function<ToolChatRunSnapshot, Mono<Void>> authorization) {
        return admit(snapshot, null, 0, authorization);
    }

    @Override
    public Mono<StoreOutcome<ToolChatRun>> acceptChatReactive(ToolChatRunSnapshot snapshot, Turn turn, long expectedConversationVersion,
                                                             Function<ToolChatRunSnapshot, Mono<Void>> authorization) {
        Objects.requireNonNull(turn);
        ContractChecks.range(expectedConversationVersion, "conversation version", 0, Long.MAX_VALUE - 1);
        return admit(snapshot, turn, expectedConversationVersion, authorization);
    }

    private Mono<StoreOutcome<ToolChatRun>> admit(ToolChatRunSnapshot snapshot, Turn turn, long version,
                                                 Function<ToolChatRunSnapshot, Mono<Void>> authorization) {
        if (!supportsReactiveAdmission()) return Mono.error(new IllegalStateException("Run admission is unavailable"));
        var context = snapshot.context();
        var owner = ExecutionOwners.from(context);
        String idem = runKey(context.idempotencyKey());
        String run = runKey(context.executionId());
        return Mono.fromCallable(() -> {
            validateTools(snapshot);
            return encode(snapshot);
        }).subscribeOn(Schedulers.boundedElastic()).flatMap(payload -> {
            String digest = ToolChatRunDigests.submission(snapshot);
            String chatDigest = turn == null ? null : key(Long.toString(version), encode(turn));
            return transactions.required(() -> authorization.apply(snapshot)
                    .then(locks.lockKey(key("tool-chat-accept", ownerKey(owner), idem)))
                    .then(guard(owner, "idempotency_key", idem, true))
                    .flatMap(prior -> authorization.apply(prior.snapshot()).then(Mono.defer(() -> {
                        if (!digest.equals(ToolChatRunDigests.submission(prior.snapshot()))) return Mono.error(() -> rejected(IDEMPOTENCY_CONFLICT));
                        return database.sql("SELECT request_digest FROM arte_ai_tool_chat_link WHERE run_key = :run")
                                .bind("run", runKey(prior.run().runId())).mapValue(String.class).one()
                                .map(previous -> Objects.equals(previous, chatDigest)).defaultIfEmpty(chatDigest == null)
                                .flatMap(same -> same ? Mono.just(StoreOutcome.replayed(prior.run())) : Mono.error(() -> rejected(IDEMPOTENCY_CONFLICT)));
                    })))
                    .switchIfEmpty(Mono.defer(() -> database.sql("SELECT run_key FROM arte_ai_tool_chat_run WHERE run_key = :run FOR UPDATE")
                            .bind("run", run).mapValue(String.class).one().hasElement().flatMap(present -> {
                                if (present) return Mono.error(() -> rejected(IDEMPOTENCY_CONFLICT));
                                return authorization.apply(snapshot).then(budgets.databaseTime()).flatMap(now -> {
                                    if (!now.isBefore(context.deadline())) return Mono.error(() -> rejected(INVALID_STATE));
                                    return insertRun(snapshot, turn, version, chatDigest, owner, run, idem, digest, payload, now)
                                            .flatMap(created -> budgets.databaseTime().flatMap(at -> at.isBefore(context.deadline())
                                                    ? Mono.just(StoreOutcome.applied(created)) : Mono.error(() -> rejected(INVALID_STATE))));
                                });
                            }))));
        }).onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<ToolChatRun> insertRun(ToolChatRunSnapshot input, Turn turn, long version, String chatDigest, ExecutionOwner owner,
                                       String run, String idem, String digest, String payload, Instant now) {
        var context = input.context();
        var created = new ToolChatRun(context.executionId(), owner, ToolChatRun.State.ACCEPTED, 0,
                new ToolChatRun.Checkpoint(0, ToolChatRun.Phase.READY_MODEL, List.of()), 0, 0, null, null, now, now);
        String state = encode(created);
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_tool_chat_run (run_key, owner_key, idempotency_key, submission_digest,
                            input_digest, input_snapshot, state_digest, state_snapshot, version, deadline)
                        VALUES (:run, :owner, :idem, :digest, :inputDigest, :input, :stateDigest, :state, 0, :deadline)
                        """).bind("run", run).bind("owner", ownerKey(owner)).bind("idem", idem).bind("digest", digest)
                        .bind("inputDigest", CanonicalJson.sha256(payload)).bind("input", payload)
                        .bind("stateDigest", CanonicalJson.sha256(state)).bind("state", state).bind("deadline", context.deadline().toEpochMilli()))
                .then(writeOne(database.sql("""
                        INSERT INTO arte_ai_tool_chat_run_work (run_key, available_at, enabled, worker_id, lease_until, fence, signal_version)
                        VALUES (:run, :now, TRUE, '', 0, 0, 0)
                        """).bind("run", run).bind("now", now.toEpochMilli())))
                .then(initializeBudget(input, run))
                .then(turn == null ? Mono.empty() : conversations.claimRun(input, created, turn, version)
                        .then(writeOne(database.sql("""
                                INSERT INTO arte_ai_tool_chat_link (run_key, conversation_id, turn_id, conversation_version, request_digest)
                                VALUES (:run, :conversation, :turn, :version, :digest)
                                """).bind("run", run).bind("conversation", turn.conversationId()).bind("turn", turn.turnId())
                                .bind("version", version).bind("digest", chatDigest))))
                .then(notifyRun(created, run)).thenReturn(created);
    }

    private Mono<Void> initializeBudget(ToolChatRunSnapshot input, String run) {
        if (input.budgetPlan() == null) return Mono.empty();
        return Flux.fromIterable(input.budgetPlan().limits()).concatMap(limit -> {
            var zero = new Money(BigDecimal.ZERO, limit.currency());
            String payload = encode(new ToolChatBudget(input.context().executionId(), limit, zero, zero, false, 0));
            return writeOne(database.sql("""
                    INSERT INTO arte_ai_tool_chat_budget (run_key, currency, version, digest, snapshot)
                    VALUES (:run, :currency, 0, :digest, :payload)
                    """).bind("run", run).bind("currency", limit.currency().getCurrencyCode())
                    .bind("digest", CanonicalJson.sha256(payload)).bind("payload", payload));
        }, 1).then();
    }

    private Mono<Void> notifyRun(ToolChatRun run, String hash) {
        var event = ToolChatRunEvent.of(run);
        var owner = run.owner();
        return writeOne(database.sql("INSERT INTO arte_ai_tool_chat_run_event (run_key, sequence_no, snapshot) VALUES (:run, :seq, :payload)")
                .bind("run", hash).bind("seq", event.sequence()).bind("payload", encode(event)))
                .then(writeOne(database.sql("""
                        INSERT INTO arte_ai_outbox (message_key, invocation_key, invocation_id, owner_tenant, owner_workspace, owner_subject,
                            kind, sequence_no, worker_id, token, lease_until, delivered)
                        VALUES (:message, :hash, :run, :tenant, :workspace, :subject, 'RUN_EVENT', :seq, NULL, 0, 0, FALSE)
                        """).bind("message", key(run.runId(), "RUN_EVENT", Long.toString(event.sequence()))).bind("hash", hash)
                        .bind("run", run.runId()).bind("tenant", owner.tenantId()).bind("workspace", owner.workspaceId())
                        .bind("subject", owner.subjectId()).bind("seq", event.sequence())));
    }

    private void validateTools(ToolChatRunSnapshot snapshot) {
        for (var entry : snapshot.tools().entries()) {
            var binding = entry.binding();
            var tool = binding.tool().tool();
            var schema = entry.inputSchema();
            ContractChecks.require(tool.checksum().equals(ToolCatalogDigests.tool(tool)), "Run tool checksum mismatch");
            ContractChecks.require(ToolBindingConstraints.intersect(binding.effectivePolicy(), entry.policy()).equals(entry.policy()),
                    "Run policy cannot loosen binding");
            ContractChecks.require(schema.checksum().equals(ToolCatalogDigests.schema(schema.document())), "Run schema checksum mismatch");
            ContractChecks.require(binding.configurationDigest().equals(ToolCatalogDigests.configuration(binding.effectiveConfiguration())),
                    "Run configuration checksum mismatch");
            schemas.compile(schema.definition(), schema.document(), ToolSchemaValidator.Purpose.INPUT);
        }
    }

    private String encode(Object value) {
        String payload = codec.encode(value);
        ContractChecks.require(payload.getBytes(StandardCharsets.UTF_8).length <= 8 * 1024 * 1024, "Run record exceeds byte limit");
        return payload;
    }

    @Override
    public Mono<List<ToolChatCommands.Lease>> claim(String workerId, int limit, Duration leaseDuration) {
        ContractChecks.id(workerId, "Run worker");
        ContractChecks.range(limit, "claim limit", 1, 32);
        long millis = leaseMillis(leaseDuration);
        // 候选按到期顺序选取，取得多个根行锁时始终按主键顺序。
        return transactions.required(() -> budgets.databaseTime().flatMapMany(now -> database.sql("""
                        SELECT run_key FROM arte_ai_tool_chat_run_work WHERE enabled = TRUE
                          AND available_at <= :now AND lease_until <= :now
                        ORDER BY available_at, run_key LIMIT :limit
                        """).bind("now", now.toEpochMilli()).bind("limit", limit).mapValue(String.class).all())
                .collectSortedList().flatMapMany(Flux::fromIterable)
                .concatMap(run -> claim(run, workerId, millis), 1).collectList().map(List::copyOf));
    }

    private Mono<ToolChatCommands.Lease> claim(String run, String worker, long millis) {
        return database.sql("""
                SELECT run_key, owner_key, version, state_digest, state_snapshot
                FROM arte_ai_tool_chat_run WHERE run_key = :run FOR UPDATE
                """).bind("run", run).map((row, metadata) -> Tuples.of(row.get("owner_key", String.class), storedState(row)))
                .one().flatMap(root -> work(run).flatMap(work -> budgets.databaseTime().flatMap(now -> {
                    long time = now.toEpochMilli();
                    if (!work.enabled() || work.availableAt() > time || work.leaseUntil() > time) return Mono.empty();
                    return Mono.fromCallable(() -> state(root.getT2())).subscribeOn(Schedulers.boundedElastic()).flatMap(current -> {
                        if (!root.getT1().equals(ownerKey(current.owner()))) throw new IllegalStateException("Run owner mismatch");
                        if (current.state().terminal()) throw new IllegalStateException("Terminal Run has enabled work");
                        long fence = Math.incrementExact(work.fence());
                        Instant until = Instant.ofEpochMilli(Math.addExact(time, millis));
                        var lease = new ToolChatCommands.Lease(current.runId(), current.owner(), worker, fence, work.signalVersion(), until);
                        return writeOne(database.sql("""
                                UPDATE arte_ai_tool_chat_run_work SET worker_id = :worker, lease_until = :until, fence = :fence
                                WHERE run_key = :run
                                """).bind("worker", worker).bind("until", until.toEpochMilli()).bind("fence", fence).bind("run", run))
                                .thenReturn(lease);
                    });
                })));
    }

    @Override
    public Mono<StoreOutcome<ToolChatCommands.Lease>> renew(ToolChatCommands.Lease lease, Duration duration) {
        long millis = leaseMillis(duration);
        return useLease(lease, locked -> {
            long until = Math.max(locked.work().leaseUntil(), Math.addExact(locked.now(), millis));
            var renewed = new ToolChatCommands.Lease(lease.runId(), lease.owner(), lease.workerId(), lease.fence(), lease.signalVersion(),
                    Instant.ofEpochMilli(until));
            if (until == locked.work().leaseUntil()) return Mono.just(renewed);
            return writeOne(database.sql("UPDATE arte_ai_tool_chat_run_work SET lease_until = :until WHERE run_key = :run")
                    .bind("until", until).bind("run", runKey(lease.runId()))).thenReturn(renewed);
        });
    }

    @Override
    public Mono<StoreOutcome<ToolChatCommands.Lease>> park(ToolChatCommands.Lease lease, Duration delay) {
        ContractChecks.require(!delay.isNegative() && delay.compareTo(Duration.ofMinutes(1)) <= 0, "Invalid Run park delay");
        return useLease(lease, locked -> {
            long due = locked.work().signalVersion() > lease.signalVersion() ? locked.now()
                    : Math.min(locked.deadline(), Math.addExact(locked.now(), delay.toMillis()));
            return writeOne(database.sql("""
                    UPDATE arte_ai_tool_chat_run_work SET available_at = :due, worker_id = '', lease_until = 0 WHERE run_key = :run
                    """).bind("due", due).bind("run", runKey(lease.runId()))).thenReturn(lease);
        });
    }

    private Mono<StoreOutcome<ToolChatCommands.Lease>> useLease(ToolChatCommands.Lease lease,
                                                               Function<LockedLease, Mono<ToolChatCommands.Lease>> operation) {
        String run = runKey(lease.runId());
        return transactions.required(() -> database.sql("""
                        SELECT deadline FROM arte_ai_tool_chat_run WHERE run_key = :run AND owner_key = :owner FOR UPDATE
                        """).bind("run", run).bind("owner", ownerKey(lease.owner())).mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                .flatMap(deadline -> work(run).switchIfEmpty(Mono.error(() -> rejected(LEASE_LOST)))
                        .flatMap(work -> budgets.databaseTime().flatMap(now -> {
                            long time = now.toEpochMilli();
                            if (!holds(work, lease, time)) return Mono.error(() -> rejected(LEASE_LOST));
                            return operation.apply(new LockedLease(work, deadline, time));
                        }))).map(StoreOutcome::applied))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<Work> work(String run) {
        return database.sql("""
                SELECT enabled, available_at, lease_until, worker_id, fence, signal_version
                FROM arte_ai_tool_chat_run_work WHERE run_key = :run FOR UPDATE
                """).bind("run", run).map((row, metadata) -> new Work(Boolean.TRUE.equals(row.get("enabled", Boolean.class)),
                        row.get("available_at", Long.class), row.get("lease_until", Long.class), row.get("worker_id", String.class),
                        row.get("fence", Long.class), row.get("signal_version", Long.class))).one();
    }

    private static boolean holds(Work work, ToolChatCommands.Lease lease, long now) {
        return work.enabled() && work.fence() == lease.fence() && work.workerId().equals(lease.workerId())
                && lease.signalVersion() <= work.signalVersion() && work.leaseUntil() > now;
    }

    private static long leaseMillis(Duration duration) {
        ContractChecks.require(duration.compareTo(Duration.ofMillis(1)) >= 0 && duration.compareTo(Duration.ofMinutes(1)) <= 0,
                "Run lease must be within 1 ms and 1 minute");
        return duration.toMillis();
    }

    @Override
    public Mono<StoreOutcome<ToolChatRun>> cancel(ExecutionOwner owner, String runId, String commandKey, Consumer<ToolChatCommands.Guard> authorization) {
        return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
    }

    @Override
    public boolean supportsReactiveCancellation() {
        return true;
    }

    @Override
    public Mono<StoreOutcome<ToolChatRun>> cancelReactive(ExecutionOwner owner, String runId, String commandKey,
                                                         Function<ToolChatCommands.Guard, Mono<Void>> authorization) {
        String runKey = runKey(runId);
        String command = key("tool-chat-cancel-command-v1", ContractChecks.id(commandKey, "Run cancellation command"));
        return transactions.required(() -> authorizeAndLock(owner, runId, authorization)
                .flatMap(locked -> cancelLocked(locked.run(), runKey, command)))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<ToolChatCommands.Guard> authorizeAndLock(ExecutionOwner owner, String runId,
                                                           Function<ToolChatCommands.Guard, Mono<Void>> authorization) {
        // 公共授权锁先于根 Run，根 Run 行锁持有期间再次校验固定输入与当前状态。
        return guard(owner, runId, false).switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND))).flatMap(authorization)
                .then(guard(owner, runId, true).switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND))))
                .flatMap(locked -> authorization.apply(locked).thenReturn(locked));
    }

    private Mono<Tuple2<String, ToolChatCommands.Receipt>> receipt(String run, String command) {
        return database.sql("""
                SELECT request_digest, payload_digest, snapshot FROM arte_ai_tool_chat_run_command
                WHERE run_key = :run AND command_key = :command FOR UPDATE
                """).bind("run", run).bind("command", command).map((row, metadata) -> Tuples.of(row.get("request_digest", String.class),
                        row.get("snapshot", String.class), row.get("payload_digest", String.class))).one()
                .publishOn(Schedulers.boundedElastic()).map(stored -> Tuples.of(stored.getT1(),
                        decode(stored.getT2(), stored.getT3(), ToolChatCommands.Receipt.class)));
    }

    private Mono<StoreOutcome<ToolChatRun>> cancelLocked(ToolChatRun run, String runKey, String command) {
        return receipt(runKey, command).map(stored -> {
                    var receipt = stored.getT2();
                    if (!run.runId().equals(receipt.run().runId()) || !run.owner().equals(receipt.run().owner())) {
                        throw rejected(OWNER_MISMATCH);
                    }
                    return StoreOutcome.replayed(receipt.run());
                }).switchIfEmpty(Mono.defer(() -> {
                    String payload = encode(new ToolChatCommands.Receipt(run, List.of()));
                    var persist = insertReceipt(runKey, command, command, payload);
                    if (!run.state().terminal()) {
                        persist = persist.then(markerExists(runKey, true).flatMap(marked -> marked ? Mono.empty()
                                : insertReceipt(runKey, ToolChatCommands.CANCEL_MARKER, command, payload))).then(signal(runKey));
                    }
                    return persist.thenReturn(StoreOutcome.applied(run));
                }));
    }

    private Mono<Void> insertReceipt(String run, String command, String requestDigest, String payload) {
        return writeOne(database.sql("""
                INSERT INTO arte_ai_tool_chat_run_command (run_key, command_key, request_digest, payload_digest, snapshot)
                VALUES (:run, :command, :request, :digest, :payload)
                """).bind("run", run).bind("command", command).bind("request", requestDigest)
                .bind("digest", CanonicalJson.sha256(payload)).bind("payload", payload));
    }

    @Override
    public Mono<StoreOutcome<ToolChatCommands.Receipt>> advance(ToolChatCommands.Advance command, Consumer<ToolChatCommands.Guard> authorization) {
        return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
    }

    @Override
    public boolean supportsReactiveAdvancement() {
        return conversations != null;
    }

    @Override
    public Mono<StoreOutcome<ToolChatCommands.Receipt>> advanceReactive(ToolChatCommands.Advance command,
                                                                        Function<ToolChatCommands.Guard, Mono<Void>> authorization) {
        if (!supportsReactiveAdvancement()) return Mono.error(new IllegalStateException("Run advancement is unavailable"));
        var lease = command.lease();
        String hash = runKey(lease.runId());
        String commandKey = key(command.commandKey());
        return Mono.fromCallable(() -> ToolChatRunDigests.advance(command)).subscribeOn(Schedulers.boundedElastic())
                .flatMap(digest -> transactions.required(() -> authorizeAndLock(lease.owner(), lease.runId(), authorization).flatMap(guard -> {
                    require(!commandKey.equals(ToolChatCommands.CANCEL_MARKER), INVALID_STATE);
                    return receipt(hash, commandKey).map(stored -> {
                        require(digest.equals(stored.getT1()), IDEMPOTENCY_CONFLICT);
                        var prior = stored.getT2();
                        if (!prior.run().runId().equals(guard.run().runId()) || !prior.run().owner().equals(guard.run().owner())) {
                            throw new IllegalStateException("Run receipt identity mismatch");
                        }
                        return StoreOutcome.replayed(prior);
                    }).switchIfEmpty(Mono.defer(() -> advanceLocked(command, guard, hash, commandKey, digest)));
                }))).onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<StoreOutcome<ToolChatCommands.Receipt>> advanceLocked(ToolChatCommands.Advance command, ToolChatCommands.Guard guard,
                                                                      String hash, String commandKey, String digest) {
        var run = guard.run();
        var lease = command.lease();
        Instant deadline = guard.snapshot().context().deadline();
        var target = command.state();
        boolean stopping = target == ToolChatRun.State.CANCELLED || target == ToolChatRun.State.TIMED_OUT;
        return work(hash).switchIfEmpty(Mono.error(() -> rejected(LEASE_LOST))).flatMap(work -> budgets.databaseTime().flatMap(now -> {
            require(holds(work, lease, now.toEpochMilli()), LEASE_LOST);
            require(run.version() == command.expectedVersion(), VERSION_CONFLICT);
            require(!run.state().terminal() && (now.isBefore(deadline) || stopping), INVALID_STATE);
            require(target != ToolChatRun.State.TIMED_OUT || !now.isBefore(deadline), INVALID_STATE);
            return markerExists(hash, true).flatMap(cancelled -> {
                require(!cancelled || stopping, INVALID_STATE);
                return steps(run, true);
            }).flatMap(steps -> {
                var transition = ToolChatRunTransition.plan(command, guard.snapshot(), run, steps, now, schemas);
                require(transition.successful(), transition.code());
                var result = transition.value();
                return conversations.finishRun(guard, result.run(), steps, hash)
                        .then(saveCheckpoint(command, result, work, hash, commandKey, digest, deadline, now))
                        .then(budgets.databaseTime()).map(at -> {
                            require(holds(work, lease, at.toEpochMilli()), LEASE_LOST);
                            require(at.isBefore(deadline) || stopping, INVALID_STATE);
                            return StoreOutcome.applied(result);
                        });
            });
        }));
    }

    private Mono<Void> saveCheckpoint(ToolChatCommands.Advance command, ToolChatCommands.Receipt receipt, Work work, String hash,
                                      String commandKey, String digest, Instant deadline, Instant now) {
        var next = receipt.run();
        String state = encode(next);
        long availableAt = deadline.toEpochMilli();
        if (work.signalVersion() > command.lease().signalVersion()) availableAt = now.toEpochMilli();
        else if (command.nextWakeAt() != null) {
            availableAt = Math.min(availableAt, Math.max(now.toEpochMilli(), command.nextWakeAt().toEpochMilli()));
        }
        return Flux.fromIterable(receipt.steps()).concatMap(step -> {
            String payload = encode(step);
            return writeOne(database.sql("""
                    INSERT INTO arte_ai_tool_chat_run_step (child_key, run_key, payload_digest, snapshot)
                    VALUES (:child, :run, :digest, :payload)
                    """).bind("child", runKey(step.childExecutionId())).bind("run", hash)
                    .bind("digest", CanonicalJson.sha256(payload)).bind("payload", payload));
        }, 1).then(writeOne(database.sql("""
                UPDATE arte_ai_tool_chat_run SET version = :version, state_digest = :digest, state_snapshot = :snapshot
                WHERE run_key = :run AND version = :previous
                """).bind("version", next.version()).bind("digest", CanonicalJson.sha256(state)).bind("snapshot", state)
                .bind("run", hash).bind("previous", command.expectedVersion())))
                .then(writeOne(database.sql("""
                        UPDATE arte_ai_tool_chat_run_work SET available_at = :due, enabled = :enabled, worker_id = '', lease_until = 0
                        WHERE run_key = :run
                        """).bind("due", availableAt).bind("enabled", !next.state().terminal()).bind("run", hash)))
                .then(insertReceipt(hash, commandKey, digest, encode(receipt))).then(notifyRun(next, hash));
    }

    @Override
    public Mono<StoreOutcome<ToolChatRun>> wake(ExecutionOwner owner, String runId) {
        String run = runKey(runId);
        return transactions.required(() -> state(owner, "run_key", run, true)
                .switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                .flatMap(current -> current.state().terminal() ? Mono.just(StoreOutcome.replayed(current))
                        : signal(run).thenReturn(StoreOutcome.applied(current))))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<Void> signal(String run) {
        return budgets.databaseTime().flatMap(now -> writeOne(database.sql("""
                UPDATE arte_ai_tool_chat_run_work SET available_at = :now, enabled = TRUE, signal_version = signal_version + 1
                WHERE run_key = :run
                """).bind("now", now.toEpochMilli()).bind("run", run)));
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

    /**
     * 根 Run 行锁下读取的待办、租约及唤醒信号。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 06:10 ✾
     */
    private record Work(boolean enabled, long availableAt, long leaseUntil, String workerId, long fence, long signalVersion) {
    }

    /**
     * 写事务内复核后的工作租约及数据库时间边界。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 06:12 ✾
     */
    private record LockedLease(Work work, long deadline, long now) {
    }
}
