package com.arte.ainew.persistence.jdbc;

import com.arte.ainew.api.entry.ActionConfigurations.Active;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.execution.ExecutionOptions;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.Optional;

import static com.arte.core.enums.ResultCodeEnum.AI_CONTEXT_EXPIRED_OR_INVALID;
import static com.arte.core.enums.ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT;

/**
 * Action 受理准备 JDBC 持久化
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
public final class JdbcPreparedActionStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;
    private final ExecutionRecordCodec codec;

    public enum Purpose {TEMPLATE_TRIAL}

    public record Plan(Active action, DefinitionRef capability, DefinitionRef binding, String budgetRef,
                       String releaseRef,
                       ExecutionOptions options, String contentDigest, DefinitionRef schema, int maxCharacters,
                       boolean repeat,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Integer candidateCount,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Purpose purpose,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String variantDigest) {

        public Plan(Active action, DefinitionRef capability, DefinitionRef binding, String budgetRef, String releaseRef,
                    ExecutionOptions options, String contentDigest, DefinitionRef schema, int maxCharacters, boolean repeat,
                    Integer candidateCount) {
            this(action, capability, binding, budgetRef, releaseRef, options, contentDigest, schema, maxCharacters, repeat,
                    candidateCount, null, null);
        }

        public boolean trial() {
            return purpose == Purpose.TEMPLATE_TRIAL;
        }
    }

    public record Ticket(Plan plan, Instant expiry, String operationHash, ContextSnapshot snapshot) {
    }

    public JdbcPreparedActionStore(DataSource source, ExecutionRecordCodec codec) {
        this.jdbc = new JdbcTemplate(source);
        this.codec = codec;
    }

    public void insert(ExecutionOwner owner, ContextSnapshot snapshot, Instant expiry, Plan plan) {
        jdbc.update("""
                INSERT INTO arte_ai_action_preparation (prepare_id, owner_hash, expires_ms, plan_json, snapshot_json)
                VALUES (?, ?, ?, ?, ?)
                """, snapshot.snapshotId(), ownerHash(owner), expiry.toEpochMilli(), JSON.writeValueAsString(plan), codec.encode(snapshot));
    }

    /**
     * 有界清理。已受理的凭证保留原操作绑定和固定的结果契约。
     */
    public void pruneExpired(Instant now) {
        var ids = jdbc.queryForList("""
                SELECT prepare_id FROM arte_ai_action_preparation
                WHERE operation_hash IS NULL AND expires_ms <= ? ORDER BY expires_ms, prepare_id LIMIT 32
                """, String.class, now.toEpochMilli());
        if (ids.isEmpty()) return;
        jdbc.batchUpdate("""
                DELETE FROM arte_ai_action_preparation
                WHERE prepare_id = ? AND operation_hash IS NULL AND expires_ms <= ?
                """, ids.stream().map(id -> new Object[]{id, now.toEpochMilli()}).toList());
    }

    public Optional<Ticket> find(ExecutionOwner owner, String id) {
        return jdbc.query("""
                SELECT expires_ms, plan_json, operation_hash, snapshot_json
                FROM arte_ai_action_preparation WHERE prepare_id = ? AND owner_hash = ?
                """, (rs, row) -> {
            String encoded = rs.getString("snapshot_json");
            return new Ticket(JSON.readValue(rs.getString("plan_json"), Plan.class), Instant.ofEpochMilli(rs.getLong("expires_ms")),
                    rs.getString("operation_hash"), encoded == null ? null : codec.decode(encoded, ContextSnapshot.class));
        }, id, ownerHash(owner)).stream().findFirst();
    }

    public void claim(ExecutionOwner owner, String id, String operationKey, Instant now) {
        var rows = jdbc.query("""
                        SELECT expires_ms, operation_hash FROM arte_ai_action_preparation
                        WHERE prepare_id = ? AND owner_hash = ? FOR UPDATE
                        """, (rs, row) -> new Claim(Instant.ofEpochMilli(rs.getLong("expires_ms")), rs.getString("operation_hash")),
                id, ownerHash(owner));
        var ticket = rows.stream().findFirst().orElseThrow(() -> new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID));
        if (ticket.operationHash() != null) throw new AdmissionException(AI_IDEMPOTENCY_CONFLICT);
        if (!ticket.expiry().isAfter(now)) throw new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID);
        jdbc.update("""
                        UPDATE arte_ai_action_preparation SET operation_hash = ?, snapshot_json = NULL
                        WHERE prepare_id = ? AND owner_hash = ?
                        """,
                operationHash(operationKey), id, ownerHash(owner));
    }

    public static String operationHash(String operationKey) {
        return CanonicalJson.key("action-operation", operationKey);
    }

    private record Claim(Instant expiry, String operationHash) {
    }

    private static String ownerHash(ExecutionOwner owner) {
        return CanonicalJson.key("action-preparation", owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
