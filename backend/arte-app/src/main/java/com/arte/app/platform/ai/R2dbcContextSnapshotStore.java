package com.arte.app.platform.ai;

import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.Objects;

import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 在受理者持有的同源响应式写事务内保存不可变输入快照。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:07 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class R2dbcContextSnapshotStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;

    public R2dbcContextSnapshotStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
    }

    public Mono<StoreOutcome<ContextSnapshot>> putInCurrentTransaction(ExecutionOwner owner, ContextSnapshot snapshot) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(snapshot, "snapshot");
        String ownerKey = key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        String id = key(ownerKey, snapshot.snapshotId());
        return transactions.requireWritable().then(Mono.defer(() -> {
            String encoded = CanonicalJson.normalize(codec.encode(snapshot));
            String digest = CanonicalJson.sha256(encoded);
            return database.sql("""
                            INSERT INTO arte_ai_lock (lock_key) VALUES (:lock) ON DUPLICATE KEY UPDATE lock_key = lock_key
                            """).bind("lock", key("context-payload", id)).then()
                    .then(database.sql("""
                            SELECT owner_key, payload_digest, workspace_snapshot FROM arte_ai_context_snapshot WHERE id_key = :id FOR UPDATE
                            """).bind("id", id).map((row, metadata) -> {
                        String previous = row.get("workspace_snapshot", String.class);
                        String previousDigest = row.get("payload_digest", String.class);
                        if (!CanonicalJson.sha256(previous).equals(previousDigest)) {
                            throw new IllegalStateException("Context snapshot integrity verification failed");
                        }
                        if (!ownerKey.equals(row.get("owner_key", String.class)) || !digest.equals(previousDigest)) {
                            return StoreOutcome.<ContextSnapshot>rejected(StoreOutcome.Code.IDEMPOTENCY_CONFLICT);
                        }
                        var saved = codec.decode(previous, ContextSnapshot.class);
                        if (!snapshot.snapshotId().equals(saved.snapshotId())) {
                            throw new IllegalStateException("Snapshot identity mismatch");
                        }
                        return StoreOutcome.replayed(saved);
                    }).one())
                    .switchIfEmpty(Mono.defer(() -> writeOne(database.sql("""
                                    INSERT INTO arte_ai_context_snapshot (id_key, owner_key, payload_digest, workspace_snapshot)
                                    VALUES (:id, :owner, :digest, :payload)
                                    """).bind("id", id).bind("owner", ownerKey).bind("digest", digest).bind("payload", encoded))
                            .thenReturn(StoreOutcome.applied(snapshot))));
        }));
    }
}
