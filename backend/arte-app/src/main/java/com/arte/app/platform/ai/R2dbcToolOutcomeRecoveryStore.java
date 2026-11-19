package com.arte.app.platform.ai;

import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolOutcomeRecoveryStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 按原恢复游标为工具 UNKNOWN 调用补建核对工作，保留原 Attempt 的有效窗口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:54 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled", "ai-new-tool-outcome.enabled"}, havingValue = "true")
public final class R2dbcToolOutcomeRecoveryStore implements ToolOutcomeRecoveryStore {
    private static final int BATCH_SIZE = 32;
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcToolOutcomeRegistration registration;
    private volatile boolean completed;

    public R2dbcToolOutcomeRecoveryStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                        R2dbcBudgetSettlementService executions, R2dbcToolOutcomeRegistration registration) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.executions = executions;
        this.registration = registration;
    }

    @Override
    public Mono<Integer> recoverUnknownBatch() {
        return Mono.defer(() -> completed ? Mono.just(0) : transactions.required(() -> database.sql("""
                        INSERT INTO arte_ai_tool_outcome_scan (scan_key, after_key, completed) VALUES ('v1', '', FALSE)
                        ON DUPLICATE KEY UPDATE scan_key = scan_key
                        """).then().then(database.sql("""
                        SELECT after_key, completed FROM arte_ai_tool_outcome_scan WHERE scan_key = 'v1' FOR UPDATE
                        """).map((row, metadata) -> new Cursor(row.get("after_key", String.class),
                                Boolean.TRUE.equals(row.get("completed", Boolean.class)))).one())
                .flatMap(cursor -> cursor.completed() ? rememberCompletion().thenReturn(0) : scan(cursor.after()))));
    }

    private Mono<Integer> scan(String after) {
        return database.sql("SELECT id_key FROM arte_ai_invocation WHERE id_key > :after ORDER BY id_key LIMIT :limit")
                .bind("after", after).bind("limit", BATCH_SIZE).mapValue(String.class).all().collectList().flatMap(ids -> {
                    boolean finished = ids.size() < BATCH_SIZE;
                    String next = ids.isEmpty() ? after : ids.getLast();
                    return Flux.fromIterable(ids).concatMap(this::recover).filter(Boolean::booleanValue).count()
                            .flatMap(count -> writeOne(database.sql("""
                                            UPDATE arte_ai_tool_outcome_scan SET after_key = :after, completed = :completed WHERE scan_key = 'v1'
                                            """).bind("after", next).bind("completed", finished))
                                    .then(finished ? rememberCompletion() : Mono.empty()).thenReturn(Math.toIntExact(count)));
                });
    }

    private Mono<Boolean> recover(String id) {
        return database.sql("SELECT workspace_snapshot FROM arte_ai_invocation WHERE id_key = :id FOR UPDATE")
                .bind("id", id).mapValue(String.class).one().map(payload -> codec.decode(payload, Invocation.class))
                .filter(invocation -> invocation.state() == Invocation.State.UNKNOWN && invocation.request().kind() == CapabilityDescriptor.Kind.TOOL
                        && invocation.activeAttemptId() != null)
                .flatMap(invocation -> {
                    if (!id.equals(key(invocation.request().context().executionId()))) throw new IllegalStateException("Tool outcome invocation identity mismatch");
                    return registration.register(invocation, () -> executions.lockAttempt(invocation.activeAttemptId()));
                });
    }

    private Mono<Void> rememberCompletion() {
        return TransactionSynchronizationManager.forCurrentTransaction().doOnNext(state -> state.registerSynchronization(new TransactionSynchronization() {
            @Override
            public Mono<Void> afterCommit() {
                return Mono.fromRunnable(() -> completed = true);
            }
        })).then();
    }

    /**
     * 当前事务锁住的核对扫描进度。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 00:54 ✾
     */
    private record Cursor(String after, boolean completed) {}
}
