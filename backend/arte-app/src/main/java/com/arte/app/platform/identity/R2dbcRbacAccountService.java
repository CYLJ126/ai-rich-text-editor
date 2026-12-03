package com.arte.app.platform.identity;

import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * 复核登录账号并在同一 R2DBC 事务内停用目标账号。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:20 ✾
 */
@Service
public class R2dbcRbacAccountService {

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final PublicOutboxStore outbox;
    private final AccountSecurityEvents accountSecurity;

    public R2dbcRbacAccountService(DatabaseClient database, PublicTransactionRunner transactions, PublicOutboxStore outbox,
            AccountSecurityEvents accountSecurity) {
        this.database = database;
        this.transactions = transactions;
        this.outbox = outbox;
        this.accountSecurity = accountSecurity;
    }

    public Mono<Boolean> deactivate(Authentication authentication, String targetName, String operationId) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof JwtUserDto(UserOnlineInfo online))
                || online == null || online.getId() == null || online.getId() <= 0
                || online.getUserName() == null || online.getUserName().isBlank()
                || online.getAccountCreatedAt() == null || online.getSecurityEpoch() == null || online.getSecurityEpoch() < 0
                || !Objects.equals(authentication.getName(), online.getUserName())) {
            return Mono.error(denied());
        }
        long actorId = online.getId();
        String actorName = online.getUserName();
        LocalDateTime actorCreatedAt = online.getAccountCreatedAt();
        return transactions.required(() -> database.sql("""
                        SELECT user_name, status, create_time, security_epoch
                        FROM arte_rbac_user
                        WHERE id = :actorId
                        FOR UPDATE
                        """)
                .bind("actorId", actorId)
                .map((row, metadata) -> actorName.equals(row.get("user_name", String.class))
                        && StatusEnum.DOING.getValue().toString().equals(row.get("status", String.class))
                        && online.getSecurityEpoch().equals(row.get("security_epoch", Long.class))
                        && actorCreatedAt.equals(row.get("create_time", LocalDateTime.class)))
                .one()
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(R2dbcRbacAccountService::denied))
                .then(requireDeactivatePermission(actorName))
                .then(accountSecurity.lock(targetName))
                .flatMap(target -> {
                    String closed = StatusEnum.CLOSED.getValue().toString();
                    if (closed.equals(target.status())) return Mono.just(true);
                    long epoch = target.afterStatus(closed, operationId);
                    return accountSecurity.actor(authentication).flatMap(subject -> database.sql("""
                                    UPDATE arte_rbac_user
                                    SET status = :status, security_epoch = :epoch, update_by = :actorName, update_time = CURRENT_TIMESTAMP
                                    WHERE id = :id
                                    """).bind("status", closed).bind("epoch", epoch).bind("actorName", actorName).bind("id", target.id())
                            .fetch().rowsUpdated().flatMap(updated -> updated != 1L ? Mono.just(false)
                                    : accountSecurity.record(subject, "rbac.account.deactivated", operationId, target, epoch)
                                            .then(appendCacheInvalidation(targetName)).thenReturn(true)));
                }).defaultIfEmpty(false));
    }

    private Mono<Void> appendCacheInvalidation(String targetName) {
        return database.sql("SELECT row_version FROM arte_rbac_user WHERE user_name = :targetName")
                .bind("targetName", targetName).mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Deactivated account version missing")))
                .flatMap(version -> outbox.append(PublicEvent.cacheInvalidation(UUID.randomUUID().toString(),
                        CacheTypeEnum.USER.getCacheName(), version, Instant.now().truncatedTo(ChronoUnit.MICROS))));
    }

    private Mono<Void> requireDeactivatePermission(String actorName) {
        var direct = database.sql("""
                        SELECT target FROM arte_rbac_relation
                        WHERE source = :actorName AND binding_type = 'user_to_operation'
                          AND target IN ('admin', 'user:delete')
                        FOR UPDATE
                        """).bind("actorName", actorName).mapValue(String.class).all()
                .reduce(false, (allowed, permission) -> allowed || canDeactivate(permission));
        return direct.flatMap(allowed -> {
            if (allowed) return Mono.empty();
            return database.sql("""
                            SELECT grants.target
                            FROM arte_rbac_relation membership
                            JOIN arte_rbac_role assigned_role
                              ON assigned_role.role_code = membership.target AND assigned_role.status = '1'
                            JOIN arte_rbac_relation grants
                              ON grants.source = assigned_role.role_code AND grants.binding_type = 'role_to_operation'
                            WHERE membership.source = :actorName AND membership.binding_type = 'user_to_role'
                              AND grants.target IN ('admin', 'user:delete')
                            FOR UPDATE
                            """).bind("actorName", actorName).mapValue(String.class).all()
                    .reduce(false, (allowedByRole, permission) -> allowedByRole || canDeactivate(permission))
                    .flatMap(inherited -> inherited ? Mono.empty() : Mono.error(denied()));
        });
    }

    private static boolean canDeactivate(String authority) {
        return "admin".equals(authority) || "user:delete".equals(authority);
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Account is unavailable or lacks permission to deactivate users");
    }
}
