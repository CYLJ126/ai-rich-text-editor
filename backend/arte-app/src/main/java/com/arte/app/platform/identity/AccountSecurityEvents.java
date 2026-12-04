package com.arte.app.platform.identity;

import com.arte.core.enums.StatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.serialize.SerializerFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * 在调用方的 MySQL 事务中锁定账号安全状态并写入审计记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 04:24 ✾
 */
@Slf4j
@Component
public final class AccountSecurityEvents {

    private static final tools.jackson.databind.json.JsonMapper JSON = SerializerFactory.buildJsonMapperWithoutTypeProperty();
    private static final String LOCK_ACCOUNT = """
            SELECT id, user_name, status, security_epoch, UNIX_TIMESTAMP(create_time) AS created_sec
            FROM arte_rbac_user WHERE
            """;
    private final DatabaseClient database;
    private final R2dbcRbacIdentityService identities;

    public AccountSecurityEvents(DatabaseClient database, R2dbcRbacIdentityService identities) {
        this.database = database;
        this.identities = identities;
    }

    public Mono<Account> lock(long accountId) {
        return read(database.sql(LOCK_ACCOUNT + " id = :id FOR UPDATE").bind("id", accountId));
    }

    public Mono<Account> lock(String accountName) {
        return read(database.sql(LOCK_ACCOUNT + " user_name = :name FOR UPDATE").bind("name", accountName));
    }

    private static Mono<Account> read(DatabaseClient.GenericExecuteSpec query) {
        return query.map((row, metadata) -> new Account(row.get("id", Long.class), row.get("user_name", String.class), row.get("status", String.class),
                row.get("security_epoch", Long.class), Instant.ofEpochSecond(row.get("created_sec", Long.class)))).one();
    }

    public Mono<String> actor(Authentication authentication) {
        return identities.requireCurrentActor(authentication).map(current -> current.actor().principal().subjectId());
    }

    public Mono<Void> record(String actor, String action, String operationId, Account target, long after) {
        return record(actor, action, operationId, Map.of(
                "targetAccountId", Long.toString(target.id()), "targetAccountCreatedAt", target.created().toString(),
                "securityEpochBefore", Long.toString(target.epoch()), "securityEpochAfter", Long.toString(after),
                "result", "SUCCESS"));
    }

    public Mono<Void> recordRename(String actor, String operationId, Account target, String newName, long after) {
        return record(actor, "rbac.account.renamed", operationId, Map.of(
                "targetAccountId", Long.toString(target.id()), "targetAccountCreatedAt", target.created().toString(),
                "oldUserName", target.name(), "newUserName", newName,
                "securityEpochBefore", Long.toString(target.epoch()), "securityEpochAfter", Long.toString(after),
                "result", "SUCCESS"));
    }

    public Mono<Void> record(String actor, String action, String operationId, Map<String, ?> details) {
        Instant occurred = Instant.now();
        return database.sql("""
                        INSERT INTO arte_platform_audit
                          (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason,
                           occurred_sec, occurred_nano, details)
                        VALUES (:id, :subject, NULL, NULL, :action, :operation, :action, :sec, :nano, CAST(:details AS JSON))
                        """).bind("id", UUID.randomUUID().toString()).bind("subject", actor).bind("action", action)
                .bind("operation", operationId).bind("sec", occurred.getEpochSecond()).bind("nano", occurred.getNano())
                .bind("details", JSON.writeValueAsString(details))
                .fetch().rowsUpdated()
                .flatMap(rows -> rows == 1 ? Mono.empty()
                        : Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, operationId)));
    }

    public record Account(long id, String name, String status, long epoch, Instant created) {
        public long afterStatus(String next, String operationId) {
            String active = StatusEnum.DOING.getValue().toString();
            return active.equals(status) && !active.equals(next) ? incrementEpoch(operationId) : epoch;
        }

        public long incrementEpoch(String operationId) {
            if (epoch == Long.MAX_VALUE) {
                log.error("Account security epoch exhausted, traceId={}", operationId);
                throw new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, operationId);
            }
            return epoch + 1;
        }
    }
}
