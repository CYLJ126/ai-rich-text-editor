package com.arte.app.platform.identity;

import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Objects;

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

    public R2dbcRbacAccountService(DatabaseClient database, PublicTransactionRunner transactions) {
        this.database = database;
        this.transactions = transactions;
    }

    public Mono<Boolean> deactivate(Authentication authentication, String targetName) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof JwtUserDto(UserOnlineInfo online))
                || online == null || online.getId() == null || online.getId() <= 0
                || online.getUserName() == null || online.getUserName().isBlank()
                || online.getAccountCreatedAt() == null
                || !Objects.equals(authentication.getName(), online.getUserName())
                || authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                        .noneMatch(authority -> "admin".equals(authority) || "user:delete".equals(authority))) {
            return Mono.error(denied());
        }
        long actorId = online.getId();
        String actorName = online.getUserName();
        LocalDateTime actorCreatedAt = online.getAccountCreatedAt();
        return transactions.required(() -> database.sql("""
                        SELECT user_name, status, create_time
                        FROM arte_rbac_user
                        WHERE id = :actorId
                        FOR UPDATE
                        """)
                .bind("actorId", actorId)
                .map((row, metadata) -> actorName.equals(row.get("user_name", String.class))
                        && StatusEnum.DOING.getValue().toString().equals(row.get("status", String.class))
                        && actorCreatedAt.equals(row.get("create_time", LocalDateTime.class)))
                .one()
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(R2dbcRbacAccountService::denied))
                .then(database.sql("""
                                UPDATE arte_rbac_user
                                SET status = :status, update_by = :actorName, update_time = CURRENT_TIMESTAMP
                                WHERE user_name = :targetName
                                """)
                        .bind("status", StatusEnum.CLOSED.getValue().toString())
                        .bind("actorName", actorName)
                        .bind("targetName", targetName)
                        .fetch().rowsUpdated())
                .map(updated -> updated > 0L));
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Account is unavailable or lacks permission to deactivate users");
    }
}
