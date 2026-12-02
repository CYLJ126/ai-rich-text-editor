package com.arte.app.platform.ai;

import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.pojo.entry.ChatCommands.ConfirmedScope;
import com.arte.ai.pojo.entry.ChatCommands.Ticket;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;
import static com.arte.core.enums.ResultCodeEnum.AI_VERSION_CONFLICT;

/**
 * 保存发送确认票据和作用域，按数据库时间领取与清理，并保存范围版本。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 13:39 ✾
 */
final class R2dbcChatConfirmationStore {
    private final DatabaseClient database;
    private final ExecutionRecordCodec codec;

    R2dbcChatConfirmationStore(DatabaseClient database, ExecutionRecordCodec codec) {
        this.database = database;
        this.codec = codec;
    }

    Mono<Void> save(String ticketId, Ticket ticket) {
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_chat_confirmation (ticket_key, expires_ms, payload) VALUES (:id, :expires, :payload)
                        """).bind("id", key(ticketId)).bind("expires", ticket.expiresAt().toEpochMilli()).bind("payload", codec.encode(ticket)));
    }

    Mono<Ticket> ticket(String ticketId, Instant now) {
        return database.sql("""
                        SELECT payload FROM arte_ai_chat_confirmation WHERE ticket_key = :id AND expires_ms > :now
                        """).bind("id", key(ticketId)).bind("now", now.toEpochMilli()).mapValue(String.class).one()
                .map(payload -> codec.decode(payload, Ticket.class));
    }

    Mono<ConfirmationScope> scope(String conversation, boolean lock) {
        return database.sql("SELECT version_no, payload FROM arte_ai_chat_confirmation_scope WHERE conversation_key = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", key(conversation)).map((row, metadata) -> {
                    String payload = row.get("payload", String.class);
                    return new ConfirmationScope(row.get("version_no", Long.class), payload == null ? null : codec.decode(payload, ConfirmedScope.class));
                }).one().defaultIfEmpty(new ConfirmationScope(0, null));
    }

    /**
     * 发送确认范围及撤销后仍保留的版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 04:43 ✾
     */
    record ConfirmationScope(long version, ConfirmedScope confirmed) {
    }

    Mono<Void> claim(String command, String confirmation, Instant now) {
        return database.sql("""
                UPDATE arte_ai_chat_confirmation SET claimed_by = :command
                WHERE ticket_key = :ticket AND claimed_by IS NULL AND expires_ms > :now
                """).bind("command", command).bind("ticket", key(confirmation)).bind("now", now.toEpochMilli())
                .fetch().rowsUpdated().filter(updated -> updated == 1)
                .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_VERSION_CONFLICT))).then();
    }

    Mono<Void> writeScope(String conversation, long previous, ConfirmedScope confirmed) {
        String sql = previous == 0 ? """
                INSERT INTO arte_ai_chat_confirmation_scope (conversation_key, version_no, payload) VALUES (:id, :next, :payload)
                """ : """
                UPDATE arte_ai_chat_confirmation_scope SET version_no = :next, payload = :payload
                WHERE conversation_key = :id AND version_no = :previous
                """;
        DatabaseClient.GenericExecuteSpec query = database.sql(sql).bind("id", key(conversation)).bind("next", Math.incrementExact(previous));
        if (previous != 0) {
            query = query.bind("previous", previous);
        }
        return writeOne(confirmed == null ? query.bindNull("payload", String.class) : query.bind("payload", codec.encode(confirmed)));
    }

    Mono<Void> expireTickets(Instant now, int batch) {
        return database.sql("""
                        SELECT ticket_key FROM arte_ai_chat_confirmation WHERE expires_ms <= :now ORDER BY expires_ms, ticket_key LIMIT :batch
                        """).bind("now", now.toEpochMilli()).bind("batch", batch).mapValue(String.class).all().collectList()
                .filter(ids -> !ids.isEmpty()).flatMap(ids -> database.sql("""
                        DELETE FROM arte_ai_chat_confirmation WHERE ticket_key IN (:ids) AND expires_ms <= :now
                        """).bind("ids", ids).bind("now", now.toEpochMilli()).then()).then();
    }
}
