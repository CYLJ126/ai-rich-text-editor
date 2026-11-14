package com.arte.ainew.persistence.mybatis;

import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.conversation.Conversation;
import com.arte.ainew.pojo.entry.ChatCommands.*;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.core.enums.ResultCodeEnum.*;

/**
 * The conversation row serializes registration, both admission paths and definitive closure.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 19:12 ✾
 */
public final class JdbcChatCommandStore {

    private static final int RECENT_LIMIT = 10;
    private static final String COLUMNS = "operation_key,state,accepted_ms,reason,payload";
    private final DataSource source;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ExecutionRecordCodec codec;
    private final Scheduler scheduler;
    private final RowMapper<Record> recordMapper;

    public JdbcChatCommandStore(DataSource source, ExecutionRecordCodec codec, Scheduler scheduler) {
        this.source = source;
        this.jdbc = new JdbcTemplate(source);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        this.tx.setTimeout(30);
        this.codec = codec;
        this.scheduler = scheduler;
        this.recordMapper = (rs, row) -> {
            var payload = codec.decode(rs.getString("payload"), Registered.class);
            State state = State.valueOf(rs.getString("state"));
            Long accepted = rs.getObject("accepted_ms", Long.class);
            return new Record(payload, new Status(payload.conversationId(), rs.getString("operation_key"),
                    state, payload.deadline(), payload.kind(), accepted == null ? null : payload.executionId(),
                    accepted == null ? null : payload.turnId(), accepted == null ? null : Instant.ofEpochMilli(accepted), rs.getString("reason")));
        };
    }

    public record Record(Registered command, Status status) {
    }

    public Mono<Defaults> defaults(Conversation conversation) {
        return io(() -> defaults(conversation, false));
    }

    public Mono<Defaults> appliedDefaults(Conversation c, String operation, ApplyDefaults request) {
        return io(() -> appliedDefaultsLocked(commandKey(c, "defaults", operation), CanonicalJson.digest(request)));
    }

    public Mono<Defaults> applyDefaults(Conversation c, String operation, ApplyDefaults request, Runnable requireAuthorization) {
        return write(() -> {
            requireAuthorization.run();
            var current = gate(c).conversation();
            String id = commandKey(c, "defaults", operation);
            String digest = CanonicalJson.digest(request);
            var replay = appliedDefaultsLocked(id, digest);
            if (replay != null) return replay;
            check(current.state() == Conversation.State.ACTIVE, AI_CONVERSATION_NOT_ACTIVE);
            var prior = defaults(current, true);
            check(request.expectedVersion() == prior.version(), AI_VERSION_CONFLICT);
            var updated = new Defaults(prior.version() + 1, request.settings());
            String payload = codec.encode(updated);
            if (prior.version() == 0)
                jdbc.update("INSERT INTO arte_ai_chat_defaults (conversation_key,payload) VALUES (?,?)", key(c.conversationId()), payload);
            else
                jdbc.update("UPDATE arte_ai_chat_defaults SET payload=? WHERE conversation_key=?", payload, key(c.conversationId()));
            jdbc.update("INSERT INTO arte_ai_chat_defaults_receipt (command_key,request_digest,payload) VALUES (?,?,?)", id, digest, payload);
            return updated;
        });
    }

    public void initializeDefaults(Conversation conversation, Settings settings) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(source))
            throw new IllegalStateException("Initial chat defaults require the conversation transaction");
        jdbc.update("INSERT INTO arte_ai_chat_defaults (conversation_key,payload) VALUES (?,?)",
                key(conversation.conversationId()), codec.encode(new Defaults(1, settings)));
    }

    private Defaults appliedDefaultsLocked(String id, String digest) {
        return one(jdbc.query("SELECT request_digest,payload FROM arte_ai_chat_defaults_receipt WHERE command_key=?",
                (rs, index) -> {
                    check(digest.equals(rs.getString(1)), AI_IDEMPOTENCY_CONFLICT);
                    return codec.decode(rs.getString(2), Defaults.class);
                }, id));
    }

    public Mono<Ticket> saveTicket(Conversation c, String ticketId, Plan plan, Instant limit) {
        return io(() -> {
            Instant expires = now().plusSeconds(120);
            if (limit.isBefore(expires)) expires = limit;
            check(expires.isAfter(now()), AI_DEADLINE_EXCEEDED);
            var ticket = new Ticket(ownerKey(c.owner()), plan, expires, scope(c, false).version());
            jdbc.update("INSERT INTO arte_ai_chat_confirmation (ticket_key,expires_ms,payload) VALUES (?,?,?)",
                    key(ticketId), expires.toEpochMilli(), codec.encode(ticket));
            return ticket;
        });
    }

    public Mono<Ticket> ticket(Conversation c, String ticketId) {
        ContractChecks.id(ticketId, "confirmation");
        return io(() -> {
            var ticket = one(jdbc.query("SELECT payload FROM arte_ai_chat_confirmation WHERE ticket_key=? AND expires_ms>?",
                    (rs, i) -> codec.decode(rs.getString(1), Ticket.class), key(ticketId), now().toEpochMilli()));
            check(ticket != null && ticket.ownerKey().equals(ownerKey(c.owner()))
                    && ticket.plan().intent().conversationId().equals(c.conversationId()), AI_VERSION_CONFLICT);
            return ticket;
        });
    }

    public Mono<Record> read(Conversation c, String operation) {
        return io(() -> operation != null ? byKey(commandKey(c, "send", operation), false) : one(jdbc.query(
                "SELECT " + COLUMNS + " FROM arte_ai_chat_command WHERE active_key=?", recordMapper, key(c.conversationId()))));
    }

    public Mono<List<Status>> recent(Conversation c) {
        return io(() -> jdbc.query("SELECT " + COLUMNS + """
                 FROM arte_ai_chat_command WHERE conversation_key=?
                 ORDER BY registered_ms DESC,command_key DESC LIMIT ?
                """, recordMapper, key(c.conversationId()), RECENT_LIMIT).stream().map(Record::status).toList());
    }

    public Mono<Record> register(Conversation c, String operation, String digest, String confirmation, Ticket ticket, Confirmation mode, ExecutionContext context,
                                 Runnable requireAuthorization) {
        return write(() -> {
            requireAuthorization.run();
            var locked = gate(c);
            String id = commandKey(c, "send", operation);
            var previous = byKey(id, true);
            if (previous != null) {
                check(previous.command().requestDigest().equals(digest), AI_IDEMPOTENCY_CONFLICT);
                return previous;
            }
            var intent = ticket.plan().intent();
            var current = locked.conversation();
            Instant now = now();
            check(now.isBefore(ticket.expiresAt()), AI_VERSION_CONFLICT);
            check(current.state() == Conversation.State.ACTIVE, AI_CONVERSATION_NOT_ACTIVE);
            check(current.version() == intent.conversationVersion()
                    && defaults(current, true).version() == intent.defaultsVersion(), AI_VERSION_CONFLICT);
            check(locked.activeExecution() == null && !hasPending(c), AI_CONVERSATION_BUSY);
            Instant deadline = now.plusSeconds(intent.timeoutSeconds());
            if (context.deadline().isBefore(deadline)) deadline = context.deadline();
            if (ticket.plan().kind() == AcceptedExecution.Kind.RUN) {
                var runDeadline = now.plus(intent.toolLimits().timeout());
                if (runDeadline.isBefore(deadline)) deadline = runDeadline;
            }
            check(deadline.isAfter(now), AI_DEADLINE_EXCEEDED);
            int claimed = jdbc.update("""
                    UPDATE arte_ai_chat_confirmation SET claimed_by=?
                    WHERE ticket_key=? AND claimed_by IS NULL AND expires_ms>?
                    """, id, key(confirmation), now.toEpochMilli());
            check(claimed == 1, AI_VERSION_CONFLICT);
            if (mode != Confirmation.ONCE) {
                var scope = scope(c, true);
                check(scope.version() == ticket.scopeVersion(), AI_VERSION_CONFLICT);
                var plan = ticket.plan();
                check(plan.reusableScopeDigest() != null, AI_CHAT_SELECTION_NOT_SUPPORTED);
                if (mode == Confirmation.REUSE) {
                    check(matching(scope.confirmed(), plan), AI_VERSION_CONFLICT);
                } else {
                    var confirmed = new ConfirmedScope(scope.version() + 1, plan.reusableScopeDigest(), plan.settings(),
                            plan.intent().binding(), plan.fees(), plan.accountRefs(), now);
                    saveScope(c, scope.version(), confirmed.version(), codec.encode(confirmed));
                }
            }
            var registered = new Registered(c.conversationId(), ticket.plan().kind(), ticket.plan(), digest, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                    key("public-chat-admission-v1", id, UUID.randomUUID().toString()), context.releaseRef(), deadline);
            String conversationKey = key(c.conversationId());
            jdbc.update("""
                    INSERT INTO arte_ai_chat_command
                      (command_key,conversation_key,active_key,execution_key,operation_key,expires_ms,registered_ms,state,payload)
                    VALUES (?,?,?,?,?,?,?,'PENDING',?)
                    """, id, conversationKey, conversationKey, key(registered.executionId()), operation, deadline.toEpochMilli(), now.toEpochMilli(), codec.encode(registered));
            return byKey(id, true);
        });
    }

    /**
     * Called inside the existing admission's physical transaction with the conversation row already locked.
     * The receipt, execution, outbox and transfer of the conversation gate commit or roll back together.
     */
    void acceptInCurrentTransaction(Conversation c, ExecutionContext execution, String turnId,
                                    AcceptedExecution.Kind kind, Instant acceptedAt) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(source))
            throw new IllegalStateException("Chat command gate requires its physical transaction");
        var row = one(jdbc.query("SELECT " + COLUMNS + " FROM arte_ai_chat_command WHERE conversation_key=? AND execution_key=? FOR UPDATE",
                recordMapper, key(c.conversationId()), key(execution.executionId())));
        if (row == null) {
            check(!hasPending(c), AI_CONVERSATION_BUSY);
            check(defaults(c, true).settings().equals(legacy(c)), AI_CONVERSATION_CONFIGURATION_NOT_SUPPORTED);
            return;
        }
        var plan = row.command();
        check(row.status().conversationId().equals(c.conversationId()) && plan.turnId().equals(turnId)
                && plan.downstreamKey().equals(execution.idempotencyKey()) && plan.kind() == kind, AI_IDEMPOTENCY_CONFLICT);
        check(row.status().state() == State.PENDING && now().isBefore(plan.deadline()), AI_DEADLINE_EXCEEDED);
        jdbc.update("UPDATE arte_ai_chat_command SET state='ACCEPTED',accepted_ms=?,active_key=NULL,payload=? WHERE execution_key=?",
                acceptedAt.toEpochMilli(), codec.encode(plan.withoutInput()), key(execution.executionId()));
    }

    public Mono<Record> close(Conversation conversation, String operation, String reason, boolean onlyExpired) {
        return close(conversation, operation, reason, onlyExpired, () -> {
        });
    }

    public Mono<Record> close(Conversation conversation, String operation, String reason, boolean onlyExpired,
                              Runnable requireAuthorization) {
        return write(() -> {
            requireAuthorization.run();
            gate(conversation);
            return closeLocked(commandKey(conversation, "send", operation), reason, onlyExpired);
        });
    }

    public Mono<Integer> expire(int batch) {
        // Each row has its own transaction; concurrent sweepers can observe the same candidate but only one closes it.
        return io(() -> {
            long time = now().toEpochMilli();
            var overdue = jdbc.query("""
                    SELECT conversation_key,command_key FROM arte_ai_chat_command
                    WHERE state='PENDING' AND expires_ms<=? ORDER BY expires_ms,command_key LIMIT ?
                    """, (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, time, batch);
            for (var item : overdue)
                tx.executeWithoutResult(status -> {
                    lockConversation(item[0]);
                    closeLocked(item[1], AI_DEADLINE_EXCEEDED.name(), true);
                });
            var expiredTickets = jdbc.queryForList("""
                    SELECT ticket_key FROM arte_ai_chat_confirmation WHERE expires_ms<=? ORDER BY expires_ms,ticket_key LIMIT ?
                    """, String.class, time, batch);
            for (String ticket : expiredTickets)
                jdbc.update("DELETE FROM arte_ai_chat_confirmation WHERE ticket_key=? AND expires_ms<=?", ticket, time);
            return overdue.size();
        });
    }

    public void verifySchema() {
        jdbc.queryForList("SELECT payload FROM arte_ai_chat_defaults WHERE 1=0");
        jdbc.queryForList("SELECT request_digest,payload FROM arte_ai_chat_defaults_receipt WHERE 1=0");
        jdbc.queryForList("SELECT payload,claimed_by,expires_ms FROM arte_ai_chat_confirmation WHERE 1=0");
        jdbc.queryForList("SELECT version_no,payload FROM arte_ai_chat_confirmation_scope WHERE 1=0");
        jdbc.queryForList("SELECT " + COLUMNS + ",registered_ms,expires_ms,active_key,execution_key FROM arte_ai_chat_command WHERE 1=0");
    }

    private Record closeLocked(String id, String reason, boolean onlyExpired) {
        var current = byKey(id, true);
        if (current == null || current.status().state() != State.PENDING) return current;
        if (onlyExpired && now().isBefore(current.command().deadline())) return current;
        jdbc.update("UPDATE arte_ai_chat_command SET state='NOT_ACCEPTED',reason=?,active_key=NULL,payload=? WHERE command_key=?",
                reason, codec.encode(current.command().withoutInput()), id);
        return byKey(id, true);
    }

    private Record byKey(String id, boolean lock) {
        return one(jdbc.query("SELECT " + COLUMNS + " FROM arte_ai_chat_command WHERE command_key=?" + (lock ? " FOR UPDATE" : ""),
                recordMapper, id));
    }

    private boolean hasPending(Conversation conversation) {
        return !jdbc.queryForList("SELECT active_key FROM arte_ai_chat_command WHERE active_key=? FOR UPDATE",
                String.class, key(conversation.conversationId())).isEmpty();
    }

    private record Gate(Conversation conversation, String activeExecution) {
    }

    private Gate lockConversation(String conversationKey) {
        return one(jdbc.query("SELECT workspace_snapshot,active_invocation FROM arte_ai_conversation_new WHERE id_key=? FOR UPDATE",
                (rs, i) -> new Gate(codec.decode(rs.getString(1), Conversation.class), rs.getString(2)), conversationKey));
    }

    private Gate gate(Conversation c) {
        var gate = lockConversation(key(c.conversationId()));
        check(gate != null && gate.conversation().owner().equals(c.owner()), AI_CONVERSATION_NOT_FOUND);
        return gate;
    }

    public Mono<ConfirmedScope> confirmedScope(Conversation c) {
        return io(() -> scope(c, false).confirmed());
    }

    public Mono<Boolean> revokeScope(Conversation c, long expectedVersion, Runnable requireAuthorization) {
        return write(() -> {
            requireAuthorization.run();
            gate(c);
            var prior = scope(c, true);
            if (prior.confirmed() == null) return true;
            check(prior.version() == expectedVersion, AI_VERSION_CONFLICT);
            saveScope(c, prior.version(), prior.version() + 1, null);
            return true;
        });
    }

    private record ScopeRow(long version, ConfirmedScope confirmed) {
    }

    private ScopeRow scope(Conversation c, boolean lock) {
        var row = one(jdbc.query("SELECT version_no,payload FROM arte_ai_chat_confirmation_scope WHERE conversation_key=?"
                + (lock ? " FOR UPDATE" : ""), (rs, i) -> {
            String payload = rs.getString("payload");
            return new ScopeRow(rs.getLong("version_no"), payload == null ? null : codec.decode(payload, ConfirmedScope.class));
        }, key(c.conversationId())));
        return row == null ? new ScopeRow(0, null) : row;
    }

    private void saveScope(Conversation c, long previous, long version, String payload) {
        if (previous == 0)
            jdbc.update("INSERT INTO arte_ai_chat_confirmation_scope (conversation_key,version_no,payload) VALUES (?,?,?)",
                    key(c.conversationId()), version, payload);
        else
            jdbc.update("UPDATE arte_ai_chat_confirmation_scope SET version_no=?,payload=? WHERE conversation_key=?",
                    version, payload, key(c.conversationId()));
    }

    public static boolean matching(ConfirmedScope scope, Plan plan) {
        return scope != null && scope.scopeDigest().equals(plan.reusableScopeDigest())
                && plan.fees().stream().allMatch(fee -> scope.fees().stream().anyMatch(allowed ->
                allowed.currency().equals(fee.currency()) && allowed.amount().compareTo(fee.amount()) >= 0));
    }

    private Defaults defaults(Conversation c, boolean lock) {
        var saved = one(jdbc.query("SELECT payload FROM arte_ai_chat_defaults WHERE conversation_key=?" + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> codec.decode(rs.getString(1), Defaults.class), key(c.conversationId())));
        return saved == null ? new Defaults(0, legacy(c)) : saved;
    }

    private static Settings legacy(Conversation c) {
        return new Settings(c.chatProfile(), List.of());
    }

    private Instant now() {
        return Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class)).toInstant();
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    private static String commandKey(Conversation c, String domain, String operation) {
        return key("public-chat-v1", domain, ownerKey(c.owner()), c.conversationId(), ContractChecks.id(operation, "operationKey"));
    }

    private static <T> T one(List<T> rows) {
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private <T> Mono<T> io(Supplier<T> work) {
        return Mono.fromCallable(work::get).subscribeOn(scheduler);
    }

    private <T> Mono<T> write(Supplier<T> work) {
        return io(() -> tx.execute(status -> work.get()));
    }

    private static void check(boolean condition, ResultCodeEnum code) {
        if (!condition) throw new AdmissionException(code);
    }
}
