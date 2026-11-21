package com.arte.app.platform.ai;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.execution.GatewayCall;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.pojo.tool.ToolInvocation;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolApprovalReadStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 按调用归属或审批参与者索引响应式读取审批，保留字节完整性和待办游标。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:42 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public final class R2dbcToolApprovalReadStore implements ToolApprovalReadStore {
    private static final String APPROVALS = """
            SELECT a.invocation_key, a.owner_key, a.approval_key, a.state, a.version_no, a.expires_at, a.payload_digest, a.snapshot
            FROM arte_ai_tool_approval a
            """;
    private static final String AUDIENCE = """
            JOIN arte_ai_tool_approval_audience p ON p.invocation_key = a.invocation_key WHERE p.actor_key = :actor
            """;
    private final DatabaseClient database;
    private final ExecutionRecordCodec codec;
    private final R2dbcToolDispatchPreparation dispatch;

    public R2dbcToolApprovalReadStore(DatabaseClient database, ExecutionRecordCodec codec, R2dbcToolDispatchPreparation dispatch) {
        this.database = database;
        this.codec = codec;
        this.dispatch = dispatch;
    }

    @Override
    public Mono<Void> requireApproved(GatewayCall<ToolInvocation> call) {
        return dispatch.verifyApprovedDispatch(call);
    }

    @Override
    public Mono<ToolApproval> find(ExecutionOwner owner, String invocationId) {
        ContractChecks.id(invocationId, "invocationId");
        return database.sql(APPROVALS + "WHERE a.invocation_key = :id AND a.owner_key = :owner")
                .bind("id", key(invocationId)).bind("owner", ownerKey(owner)).map((row, metadata) -> decode(row, codec)).one();
    }

    Mono<ToolApproval> byKey(String invocationKey, boolean lock) {
        return database.sql(APPROVALS + "WHERE a.invocation_key = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", invocationKey).map((row, metadata) -> decode(row, codec)).one();
    }

    @Override
    public Mono<ToolApproval> visible(ExecutionOwner actor, String approvalId, String invocationId) {
        ContractChecks.require((approvalId == null) != (invocationId == null), "Exactly one approval locator required");
        ContractChecks.optionalId(approvalId, "approvalId");
        ContractChecks.optionalId(invocationId, "invocationId");
        String column = approvalId == null ? "a.invocation_key" : "a.approval_key";
        return database.sql(APPROVALS + AUDIENCE + " AND " + column + " = :id").bind("actor", ownerKey(actor))
                .bind("id", key(approvalId == null ? invocationId : approvalId)).map((row, metadata) -> decode(row, codec)).one();
    }

    @Override
    public Mono<Inbox> inbox(ExecutionOwner actor, String cursor, int limit) {
        ContractChecks.range(limit, "approval inbox limit", 1, 50);
        if (cursor != null) ContractChecks.digest(cursor, "approval cursor");
        var query = database.sql(APPROVALS + AUDIENCE + " AND p.pending = TRUE AND a.state = 'PENDING'"
                + (cursor == null ? "" : " AND p.invocation_key > :cursor") + " ORDER BY p.invocation_key LIMIT :limit")
                .bind("actor", ownerKey(actor)).bind("limit", limit + 1);
        if (cursor != null) query = query.bind("cursor", cursor);
        return query.map((row, metadata) -> decode(row, codec)).all().collectList().map(rows -> {
            boolean exhausted = rows.size() <= limit;
            var records = rows.stream().limit(limit).toList();
            return new Inbox(records, exhausted ? null : key(records.getLast().invocationId()), exhausted);
        });
    }

    static ToolApproval decode(Row row, ExecutionRecordCodec codec) {
        String snapshot = row.get("snapshot", String.class);
        if (!CanonicalJson.sha256(snapshot).equals(row.get("payload_digest", String.class))) {
            throw new IllegalStateException("Approval snapshot bytes are corrupt");
        }
        var approval = codec.decode(snapshot, ToolApproval.class);
        if (!key(approval.invocationId()).equals(row.get("invocation_key", String.class))
                || !ownerKey(approval.owner()).equals(row.get("owner_key", String.class))
                || !key(approval.approvalId()).equals(row.get("approval_key", String.class))
                || !approval.state().name().equals(row.get("state", String.class))
                || approval.version() != row.get("version_no", Long.class)
                || approval.plan().expiresAt().toEpochMilli() != row.get("expires_at", Long.class)) {
            throw new IllegalStateException("Approval snapshot projections mismatch");
        }
        return approval;
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
