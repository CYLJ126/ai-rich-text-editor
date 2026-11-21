package com.arte.app.platform.ai;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionPayload.Terminal;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationResult;
import com.arte.ainew.pojo.execution.ResultRef;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.ToolInvocation;
import com.arte.ainew.pojo.tool.ToolResult;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ExecutionResultStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Collection;
import java.util.function.Function;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 用原有结果键与规范摘要存储或读取 AI 结果字节，终态仍由执行事务提交。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:29 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class R2dbcExecutionResultStore implements ExecutionResultStore {
    private static final String RESULTS = """
            SELECT id_key, owner_key, invocation_key, attempt_key, result_type, schema_version, partial, payload_digest, workspace_snapshot
            FROM arte_ai_result
            """;

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcBudgetSettlementService executions;

    public R2dbcExecutionResultStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                    R2dbcBudgetSettlementService executions) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.executions = executions;
    }

    @Override
    public Mono<StoreOutcome<ResultRef>> put(ExecutionOwner owner, String invocationId, String attemptId, String resultKey, InvocationResult result) {
        Objects.requireNonNull(result, "result");
        String ownerKey = ownerKey(owner);
        String id = resultId(ownerKey, invocationId, attemptId, resultKey);
        return transactions.required(() -> database.sql("""
                        INSERT INTO arte_ai_lock (lock_key) VALUES (:key) ON DUPLICATE KEY UPDATE lock_key = lock_key
                        """).bind("key", key("result-payload", id)).then()
                .then(executions.lockInvocation(owner, invocationId))
                .flatMap(fact -> database.sql("SELECT workspace_snapshot FROM arte_ai_attempt WHERE id_key = :id")
                        .bind("id", key(attemptId)).mapValue(String.class).one().map(text -> codec.decode(text, Attempt.class))
                        .switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                        .flatMap(attempt -> put(fact.invocation(), attempt, ownerKey, id, invocationId, attemptId, resultKey, result))))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<StoreOutcome<ResultRef>> put(Invocation invocation, Attempt attempt, String ownerKey, String id, String invocationId,
                                              String attemptId, String resultKey, InvocationResult result) {
        require(attempt.invocationId().equals(invocationId) && attempt.attemptId().equals(attemptId), INVALID_STATE);
        String payload = CanonicalJson.normalize(codec.encode(result));
        ContractChecks.require(payload.getBytes(StandardCharsets.UTF_8).length <= invocation.request().options().maxOutputBytes(),
                "Result exceeds invocation byte limit");
        var reference = new ResultRef(id, result.storedType(), 1, CanonicalJson.sha256(payload), result.storedPartial());
        String invocationKey = key(invocationId);
        String attemptKey = key(attemptId);
        return findPayload(id).map(previous -> {
            verifyIntegrity(previous);
            if (!ownerKey.equals(previous.ownerKey()) || !invocationKey.equals(previous.invocationKey()) || !attemptKey.equals(previous.attemptKey())) {
                throw new IllegalStateException("Result metadata mismatch");
            }
            return reference.equals(previous.reference()) ? StoreOutcome.replayed(reference) : StoreOutcome.<ResultRef>rejected(IDEMPOTENCY_CONFLICT);
        }).switchIfEmpty(Mono.defer(() -> {
            Mono<Void> lease = invocation.request().kind() == CapabilityDescriptor.Kind.TOOL
                    ? executions.databaseTime().doOnNext(now -> require(invocation.state() == Invocation.State.RUNNING
                            && attemptId.equals(invocation.activeAttemptId()) && attempt.leaseExpiresAt().isAfter(now), LEASE_LOST)).then()
                    : Mono.empty();
            return lease.then(insertPayload(ownerKey, invocationKey, attemptKey, resultKey, reference, payload))
                    .thenReturn(StoreOutcome.applied(reference));
        }));
    }

    Mono<ResultRef> putToolOutcome(ExecutionOwner owner, Invocation invocation, Attempt attempt, String resultKey,
                                   InvocationResult.Tool result, String payload) {
        String executionId = invocation.request().context().executionId(), ownerKey = ownerKey(owner);
        require(invocation.state() == Invocation.State.UNKNOWN && attempt.state() == Attempt.State.UNKNOWN
                && attempt.invocationId().equals(executionId) && attempt.attemptId().equals(invocation.activeAttemptId()), INVALID_STATE);
        var reference = new ResultRef(resultId(ownerKey, executionId, attempt.attemptId(), resultKey), result.storedType(), 1,
                CanonicalJson.sha256(payload), result.storedPartial());
        return transactions.requireWritable().then(insertPayload(ownerKey, key(executionId), key(attempt.attemptId()), resultKey, reference, payload))
                .thenReturn(reference);
    }

    private Mono<Void> insertPayload(String ownerKey, String invocationKey, String attemptKey, String resultKey, ResultRef reference, String payload) {
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_result (id_key, owner_key, invocation_key, attempt_key, result_key, result_type,
                            schema_version, partial, payload_digest, workspace_snapshot)
                        VALUES (:id, :owner, :invocation, :attempt, :resultKey, :type, 1, :partial, :digest, :snapshot)
                        """).bind("id", reference.resultId()).bind("owner", ownerKey).bind("invocation", invocationKey).bind("attempt", attemptKey)
                .bind("resultKey", key(resultKey)).bind("type", reference.resultType()).bind("partial", reference.partial() ? 1 : 0)
                .bind("digest", reference.contentDigest()).bind("snapshot", payload));
    }

    @Override
    public Mono<InvocationResult> find(ExecutionOwner owner, String invocationId, ResultRef reference) {
        ContractChecks.id(invocationId, "invocationId");
        Objects.requireNonNull(reference, "reference");
        String ownerKey = ownerKey(owner);
        String invocationKey = key(invocationId);
        return findPayload(reference.resultId())
                .filter(row -> ownerKey.equals(row.ownerKey()) && invocationKey.equals(row.invocationKey()))
                .map(row -> verified(row, reference));
    }

    @Override
    public Mono<StagedResult> staged(ExecutionOwner owner, String invocationId, String attemptId, String resultKey) {
        String ownerKey = ownerKey(owner);
        return findPayload(resultId(ownerKey, invocationId, attemptId, resultKey)).map(row -> {
            if (!ownerKey.equals(row.ownerKey()) || !key(invocationId).equals(row.invocationKey()) || !key(attemptId).equals(row.attemptKey())) {
                throw new IllegalStateException("Staged result ownership mismatch");
            }
            var reference = row.reference();
            return new StagedResult(reference, verified(row, reference));
        });
    }

    Mono<Void> requireToolResult(ExecutionOwner owner, Invocation invocation, Attempt attempt, Terminal terminal) {
        var ref = terminal.result();
        if (ref == null) return Mono.empty();
        if (!"tool-result".equals(ref.resultType()) || ref.schemaVersion() != 1) return Mono.error(rejected(INVALID_STATE));
        String invocationKey = key(invocation.request().context().executionId());
        return findPayload(ref.resultId()).filter(row -> ownerKey(owner).equals(row.ownerKey())
                        && invocationKey.equals(row.invocationKey()) && key(attempt.attemptId()).equals(row.attemptKey())
                        && ref.equals(row.reference()))
                .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .map(row -> verified(row, ref)).doOnNext(result -> {
                    require(result instanceof InvocationResult.Tool && invocation.request().input() instanceof ToolInvocation, INVALID_STATE);
                    var value = ((InvocationResult.Tool) result).value();
                    var input = (ToolInvocation) invocation.request().input();
                    var outcome = switch (terminal.state()) {
                        case SUCCEEDED -> ToolResult.Outcome.SUCCEEDED;
                        case UNKNOWN -> ToolResult.Outcome.UNKNOWN;
                        default -> ToolResult.Outcome.FAILED;
                    };
                    require(value.callId().equals(input.callId()) && Objects.equals(value.error(), terminal.error())
                            && value.outcome() == outcome && ref.partial() == (outcome != ToolResult.Outcome.SUCCEEDED), INVALID_STATE);
                }).then();
    }

    @Override
    public Mono<Map<String, InvocationResult>> findAll(ExecutionOwner owner, Map<String, ResultRef> references) {
        var requested = Map.copyOf(references);
        ContractChecks.require(requested.size() <= 20, "Result batch exceeds limit");
        if (requested.isEmpty()) return Mono.just(Map.of());
        String ownerKey = ownerKey(owner);
        var ids = requested.values().stream().map(ResultRef::resultId).distinct().toList();
        return database.sql(RESULTS + " WHERE owner_key = :owner AND id_key IN (:ids)")
                .bind("owner", ownerKey).bind("ids", ids).map((row, metadata) -> payload(row)).all().collectMap(Payload::id)
                .map(found -> requested.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> {
                    var row = found.get(entry.getValue().resultId());
                    if (row == null || !ownerKey.equals(row.ownerKey()) || !key(entry.getKey()).equals(row.invocationKey())) {
                        throw new IllegalStateException("Committed result bytes are missing or mismatched");
                    }
                    return verified(row, entry.getValue());
                })));
    }

    Mono<Function<Invocation, InvocationResult.Generation>> searchResultEvidence(ExecutionOwner owner, Collection<Invocation> invocations) {
        var ids = invocations.stream().filter(R2dbcExecutionResultStore::hasSearchResult).map(invocation -> invocation.result().resultId())
                .distinct().toList();
        if (ids.isEmpty()) return Mono.just(ignored -> null);
        String key = ownerKey(owner);
        return database.sql(RESULTS + " WHERE owner_key = :owner AND id_key IN (:ids)")
                .bind("owner", key).bind("ids", ids).map((row, metadata) -> payload(row)).all().collectMap(Payload::id)
                .map(rows -> invocation -> {
                    if (!hasSearchResult(invocation)) return null;
                    var row = rows.get(invocation.result().resultId());
                    if (row == null) return null;
                    if (!key.equals(row.ownerKey()) || !key(invocation.request().context().executionId()).equals(row.invocationKey())
                            || invocation.activeAttemptId() == null || !key(invocation.activeAttemptId()).equals(row.attemptKey()))
                        throw new IllegalStateException("Indexed result evidence belongs to another attempt");
                    return (InvocationResult.Generation) verified(row, invocation.result());
                });
    }

    private static boolean hasSearchResult(Invocation invocation) {
        return invocation.state().terminal() && invocation.result() != null && "model-result".equals(invocation.result().resultType())
                && invocation.request().kind() == CapabilityDescriptor.Kind.GENERATION
                && (!(invocation.request().input() instanceof GenerationRequest request) || request.sources().isEmpty());
    }

    private Mono<Payload> findPayload(String id) {
        return database.sql(RESULTS + " WHERE id_key = :id").bind("id", id).map((row, metadata) -> payload(row)).one();
    }

    private static Payload payload(Row row) {
        return new Payload(row.get("id_key", String.class), row.get("owner_key", String.class), row.get("invocation_key", String.class),
                row.get("attempt_key", String.class), row.get("result_type", String.class), row.get("schema_version", Integer.class),
                row.get("partial", Integer.class), row.get("payload_digest", String.class), row.get("workspace_snapshot", String.class));
    }

    private InvocationResult verified(Payload payload, ResultRef reference) {
        verifyIntegrity(payload);
        if (!reference.equals(payload.reference())) throw new IllegalStateException("Result reference mismatch");
        var value = codec.decode(payload.snapshot(), InvocationResult.class);
        if (!value.storedType().equals(reference.resultType()) || value.storedPartial() != reference.partial()) {
            throw new IllegalStateException("Result type or completeness mismatch");
        }
        return value;
    }

    private static void verifyIntegrity(Payload payload) {
        if (payload.schemaVersion() != 1 || payload.partial() < 0 || payload.partial() > 1
                || !payload.digest().equals(CanonicalJson.sha256(payload.snapshot()))) {
            throw new IllegalStateException("Payload integrity verification failed");
        }
    }

    private static String ownerKey(ExecutionOwner owner) {
        Objects.requireNonNull(owner, "owner");
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    private static String resultId(String ownerKey, String invocationId, String attemptId, String resultKey) {
        ContractChecks.id(invocationId, "invocationId");
        ContractChecks.id(attemptId, "attemptId");
        ContractChecks.id(resultKey, "resultKey");
        return key(ownerKey, invocationId, attemptId, resultKey);
    }

    /**
     * 持久化字节的权威标识和引用元数据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 22:29 ✾
     */
    private record Payload(String id, String ownerKey, String invocationKey, String attemptKey, String type,
                           int schemaVersion, int partial, String digest, String snapshot) {
        ResultRef reference() {
            return new ResultRef(id, type, schemaVersion, digest, partial == 1);
        }
    }
}
