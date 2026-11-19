package com.arte.app.platform.persistence;

import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformTimePrecision;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 在现有 R2DBC 写事务内追加公共事件，沿用同库发件箱存储格式。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 13:06 ✾
 */
@Component
public final class R2dbcPublicOutboxStore implements PublicOutboxStore {

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final PlatformJson json = new PlatformJson();

    public R2dbcPublicOutboxStore(DatabaseClient database, PublicTransactionRunner transactions) {
        this.database = database;
        this.transactions = transactions;
    }

    @Override
    public Mono<Void> append(PublicEvent event) {
        return transactions.requireWritable().then(Mono.defer(() -> {
            PlatformTimePrecision.requireMicros(event.occurredAt());
            return database.sql("""
                            INSERT INTO arte_platform_outbox
                                (id, event_type, event, occurred_sec, occurred_nano, state, attempts, available_at)
                            VALUES (:id, :type, :event, :sec, :nano, 0, 0, CURRENT_TIMESTAMP)
                            """)
                    .bind("id", event.id())
                    .bind("type", event.eventType())
                    .bind("event", json.write(event))
                    .bind("sec", event.occurredAt().getEpochSecond())
                    .bind("nano", event.occurredAt().getNano())
                    .fetch().rowsUpdated()
                    .filter(rows -> rows == 1)
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException("Outbox insert affected no rows")))
                    .then()
                    .onErrorResume(DuplicateKeyException.class, duplicate -> confirmExisting(event));
        }).onErrorResume(failure -> transactions.markRollbackOnly().then(Mono.error(failure))));
    }

    private Mono<Void> confirmExisting(PublicEvent event) {
        return database.sql("SELECT event FROM arte_platform_outbox WHERE id = :id FOR UPDATE")
                .bind("id", event.id())
                .mapValue(String.class).one()
                .filter(existing -> event.equals(json.read(existing, PublicEvent.class)))
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Outbox event ID conflict")))
                .then();
    }
}
