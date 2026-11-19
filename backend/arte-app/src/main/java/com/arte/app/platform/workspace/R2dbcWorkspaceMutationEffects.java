package com.arte.app.platform.workspace;

import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

/**
 * 在工作区业务写事务中保存关联的 Outbox 事件及强制审计。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:51 ✾
 */
final class R2dbcWorkspaceMutationEffects {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    R2dbcWorkspaceMutationEffects(DatabaseClient database, PublicTransactionRunner transactions, PublicOutboxStore outbox,
                                  PlatformIdGenerator ids, Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.outbox = outbox;
        this.ids = ids;
        this.clock = clock;
    }

    Mono<Void> append(String subject, CommandScope scope, String action, String operation, long version,
                      Map<String, String> attributes) {
        return transactions.requireWritable().then(Mono.defer(() -> {
            var metadata = new HashMap<>(attributes);
            metadata.put("operationId", operation);
            var observed = PlatformTimes.businessNow(clock);
            var event = new PublicEvent(ids.nextId(), scope, action, 1, version, observed, metadata);
            var audit = database.sql("""
                            INSERT INTO arte_platform_audit
                                (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                            VALUES (:id, :subject, :tenant, :workspace, :action, :operation, '', :sec, :nano)
                            """)
                    .bind("id", ids.nextId()).bind("subject", subject).bind("action", action).bind("operation", operation)
                    .bind("sec", observed.getEpochSecond()).bind("nano", observed.getNano());
            audit = scope.tenantId() == null ? audit.bindNull("tenant", String.class) : audit.bind("tenant", scope.tenantId());
            audit = scope.workspaceId() == null ? audit.bindNull("workspace", String.class) : audit.bind("workspace", scope.workspaceId());
            return outbox.append(event).then(audit.fetch().rowsUpdated().filter(changed -> changed == 1)
                            .switchIfEmpty(Mono.error(() -> new IllegalStateException("Mandatory audit entry was not persisted")))
                            .then())
                    .onErrorResume(failure -> transactions.markRollbackOnly().then(Mono.error(failure)));
        }));
    }
}
