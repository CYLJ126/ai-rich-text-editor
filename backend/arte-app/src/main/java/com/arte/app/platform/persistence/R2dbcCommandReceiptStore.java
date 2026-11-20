package com.arte.app.platform.persistence;

import com.arte.app.pojo.platform.PlatformCommandDto;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformTimePrecision;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 使用业务写事务连接读取和保存幂等回执，验证回执 JSON 与索引字段一致。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:06 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.persistence", name = "enabled", havingValue = "true")
public final class R2dbcCommandReceiptStore {
    private static final String SELECT = """
            SELECT operation_id, identity_digest, actor_id, tenant_id, workspace_id, command_type, operation_key,
                   request_digest, result_schema, receipt, version FROM arte_platform_command
            """;

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final PlatformJson json;

    public R2dbcCommandReceiptStore(DatabaseClient database, PublicTransactionRunner transactions, PlatformJson json) {
        this.database = database;
        this.transactions = transactions;
        this.json = json;
    }

    public Mono<StoredCommandReceipt> findCurrent(CommandIdentity identity) {
        return transactions.requireWritable().then(find(identity, true));
    }

    public Mono<StoredCommandReceipt> find(CommandIdentity identity) {
        return transactions.requireActive().then(find(identity, false));
    }

    private Mono<StoredCommandReceipt> find(CommandIdentity identity, boolean lock) {
        return database.sql(SELECT + " WHERE identity_digest = :identity" + (lock ? " FOR UPDATE" : ""))
                .bind("identity", PlatformJson.commandIdentityDigest(identity))
                .map((row, metadata) -> read(row)).one()
                .doOnNext(stored -> {
                    if (!stored.identity().equals(identity)) throw new IllegalStateException("Command identity digest collision");
                });
    }

    public Mono<StoredCommandReceipt> findWorkspaceLifecycleReceipt(String operationId) {
        return findByOperationId(operationId, List.of("workspace:archive", "workspace:restore", "workspace:close"));
    }

    public Mono<StoredCommandReceipt> findByOperationId(String operationId, List<String> commandTypes) {
        return transactions.requireWritable().then(database.sql(SELECT + """
                 WHERE operation_id = :operation AND command_type IN (:types)
                """).bind("operation", operationId).bind("types", commandTypes).map((row, metadata) -> read(row)).one())
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcCommandReceiptStore::receiptUnavailable);
    }

    public Mono<StoredCommandReceipt> lockUnchanged(StoredCommandReceipt located) {
        return findCurrent(located.identity()).switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "command-receipt")))
                .map(stored -> {
                    if (!stored.equals(located)) throw new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "command-receipt");
                    return stored;
                }).onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcCommandReceiptStore::receiptUnavailable);
    }

    private static PlatformException receiptUnavailable(Throwable cause) {
        var failure = new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "command-receipt");
        failure.initCause(cause);
        return failure;
    }

    public Mono<Boolean> insertIfAbsent(StoredCommandReceipt receipt) {
        return transactions.requireWritable().then(Mono.defer(() -> {
            PlatformTimePrecision.requireMicros(receipt.receipt().acceptedAt());
            if (receipt.receipt().completedAt() != null) {
                PlatformTimePrecision.requireMicros(receipt.receipt().completedAt());
            }
            var row = json.commandReceiptRow(receipt);
            var insert = database.sql("""
                            INSERT INTO arte_platform_command
                                (operation_id, identity_digest, actor_id, tenant_id, workspace_id, command_type,
                                 operation_key, request_digest, result_schema, receipt, version)
                            VALUES (:id, :identity, :actor, :tenant, :workspace, :type, :operationKey,
                                    :request, :schema, :receipt, :version)
                            """)
                    .bind("id", row.getOperationId()).bind("identity", row.getIdentityDigest()).bind("actor", row.getActorId())
                    .bind("type", row.getCommandType()).bind("operationKey", row.getOperationKey())
                    .bind("request", row.getRequestDigest()).bind("schema", row.getResultSchema())
                    .bind("receipt", row.getReceipt()).bind("version", row.getVersion());
            insert = row.getTenantId() == null ? insert.bindNull("tenant", String.class) : insert.bind("tenant", row.getTenantId());
            insert = row.getWorkspaceId() == null ? insert.bindNull("workspace", String.class) : insert.bind("workspace", row.getWorkspaceId());
            return insert.fetch().rowsUpdated().map(changed -> changed == 1)
                    .onErrorResume(DuplicateKeyException.class, failure -> verifyConflict(receipt));
        }));
    }

    private Mono<Boolean> verifyConflict(StoredCommandReceipt receipt) {
        return findCurrent(receipt.identity()).then(database.sql(SELECT + " WHERE operation_id = :id FOR UPDATE")
                        .bind("id", receipt.receipt().operationId()).map((row, metadata) -> read(row)).one())
                .doOnNext(stored -> {
                    if (!stored.identity().equals(receipt.identity())) throw new IllegalStateException("Operation ID conflict");
                })
                .thenReturn(false);
    }

    private StoredCommandReceipt read(Row row) {
        var dto = new PlatformCommandDto();
        dto.setOperationId(row.get("operation_id", String.class));
        dto.setIdentityDigest(row.get("identity_digest", String.class));
        dto.setActorId(row.get("actor_id", String.class));
        dto.setTenantId(row.get("tenant_id", String.class));
        dto.setWorkspaceId(row.get("workspace_id", String.class));
        dto.setCommandType(row.get("command_type", String.class));
        dto.setOperationKey(row.get("operation_key", String.class));
        dto.setRequestDigest(row.get("request_digest", String.class));
        dto.setResultSchema(row.get("result_schema", String.class));
        dto.setReceipt(row.get("receipt", String.class));
        dto.setVersion(row.get("version", Long.class));
        return json.readCommandReceipt(dto);
    }
}
