package com.arte.app.platform.persistence;

import com.arte.app.api.platform.OutboxDeliveryService;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformTimePrecision;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 追加时参与调用方写事务，投递时使用独立短事务管理同库发件箱租约。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 13:06 ✾
 */
@Component
public final class R2dbcPublicOutboxStore implements PublicOutboxStore, OutboxDeliveryService {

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

    @Override
    public Mono<List<Delivery>> claim(int limit, Duration lease) {
        if (limit < 1 || limit > 100 || lease.isNegative() || lease.isZero()) {
            return Mono.error(new IllegalArgumentException("Invalid lease batch"));
        }
        return deliveryTransaction(() -> databaseTime().flatMap(now -> database.sql("""
                        SELECT event FROM arte_platform_outbox
                        WHERE available_at <= :now
                        ORDER BY available_at, id
                        LIMIT :limit FOR UPDATE SKIP LOCKED
                        """)
                .bind("now", now)
                .bind("limit", limit)
                .mapValue(String.class).all()
                .map(stored -> json.read(stored, PublicEvent.class))
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(event -> lease(event, now.plus(lease)), 1)
                .collectList()
                .map(List::copyOf)));
    }

    private Mono<Delivery> lease(PublicEvent event, LocalDateTime until) {
        String token = UUID.randomUUID().toString();
        return database.sql("""
                        UPDATE arte_platform_outbox
                        SET state = 1, lease_token = :token, available_at = :until, attempts = attempts + 1
                        WHERE id = :id AND state IN (0, 1)
                        """)
                .bind("id", event.id()).bind("token", token).bind("until", until)
                .fetch().rowsUpdated()
                .filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Outbox lease update failed")))
                .thenReturn(new Delivery(event, token));
    }

    @Override
    public Mono<Boolean> acknowledge(Delivery delivery) {
        return deliveryTransaction(() -> database.sql("""
                        UPDATE arte_platform_outbox
                        SET state = 2, lease_token = NULL, available_at = NULL, published_at = CURRENT_TIMESTAMP
                        WHERE id = :id AND state = 1 AND lease_token = :token
                        """)
                .bind("id", delivery.event().id()).bind("token", delivery.leaseToken())
                .fetch().rowsUpdated().map(changed -> changed == 1));
    }

    @Override
    public Mono<Boolean> retry(Delivery delivery, Duration delay) {
        if (delay.isNegative()) return Mono.error(new IllegalArgumentException("Negative retry delay"));
        return deliveryTransaction(() -> databaseTime().flatMap(now -> database.sql("""
                        UPDATE arte_platform_outbox
                        SET state = 0, lease_token = NULL, available_at = :availableAt
                        WHERE id = :id AND state = 1 AND lease_token = :token
                        """)
                .bind("availableAt", now.plus(delay))
                .bind("id", delivery.event().id()).bind("token", delivery.leaseToken())
                .fetch().rowsUpdated().map(changed -> changed == 1)));
    }

    private Mono<LocalDateTime> databaseTime() {
        return database.sql("SELECT CURRENT_TIMESTAMP(6)").mapValue(LocalDateTime.class).one();
    }

    private <T> Mono<T> deliveryTransaction(Supplier<Mono<T>> work) {
        return transactions.isTransactionActive().flatMap(active -> active
                ? Mono.error(new IllegalStateException("Outbox delivery requires a separate committed transaction"))
                : transactions.required(work));
    }
}
