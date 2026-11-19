package com.arte.app.platform.identity;

import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.enums.StatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.PrincipalIdentity;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;

/**
 * 使用当前事务的账户锁和稳定主体关联复核既有登录会话。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:06 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.identity", name = "enabled", havingValue = "true")
public final class R2dbcRbacIdentityService {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final RbacIdentityProvider rules;
    private final Clock clock;

    public R2dbcRbacIdentityService(DatabaseClient database, PublicTransactionRunner transactions, RbacIdentityProvider rules) {
        this.database = database;
        this.transactions = transactions;
        this.rules = rules;
        this.clock = Clock.systemUTC();
    }

    public Mono<CurrentActor> requireCurrentActor(Authentication authentication) {
        final Authentication snapshot;
        try {
            snapshot = PlatformAuthenticatedExecutor.capture(authentication);
        } catch (PlatformException rejected) {
            return Mono.error(rejected);
        }
        var online = ((JwtUserDto) snapshot.getPrincipal()).userOnlineInfo();
        return transactions.requireWritable()
                .then(database.sql("""
                                SELECT id, user_name, status, create_time
                                FROM arte_rbac_user WHERE id = :id FOR UPDATE
                                """).bind("id", online.getId())
                        .map((row, metadata) -> new RbacAccountReader.Account(row.get("id", Long.class),
                                row.get("user_name", String.class),
                                StatusEnum.DOING.getValue().toString().equals(row.get("status", String.class))
                                        ? StatusEnum.DOING : null,
                                row.get("create_time", LocalDateTime.class))).one())
                .filter(account -> account.active() && account.name().equals(snapshot.getName())
                        && account.createdAt().equals(online.getAccountCreatedAt()))
                .switchIfEmpty(Mono.error(() -> RbacIdentityProvider.failure(PlatformErrorCodeEnum.UNAUTHENTICATED)))
                .flatMap(this::resolveLocked);
    }

    private Mono<CurrentActor> resolveLocked(RbacAccountReader.Account account) {
        return database.sql("""
                        SELECT subject_id, provider, external_user_id, external_created_at, created_at, retired_at, version
                        FROM arte_platform_principal_identity
                        WHERE provider = :provider AND external_user_id = :accountId FOR UPDATE
                        """)
                .bind("provider", JdbcPrincipalIdentityStore.PROVIDER)
                .bind("accountId", Long.toString(account.id()))
                .map((row, metadata) -> new JdbcPrincipalIdentityStore.AccountBinding(
                        new PrincipalIdentity(row.get("subject_id", String.class), row.get("provider", String.class),
                                row.get("external_user_id", String.class), row.get("created_at", Instant.class),
                                row.get("retired_at", Instant.class), row.get("version", Long.class)),
                        row.get("external_created_at", LocalDateTime.class)))
                .one()
                .map(binding -> {
                    rules.validateBinding(binding, account);
                    return actor(binding.identity(), account);
                })
                .switchIfEmpty(Mono.defer(() -> bindLocked(account)));
    }

    private Mono<CurrentActor> bindLocked(RbacAccountReader.Account account) {
        var identity = new PrincipalIdentity(rules.candidate(account), JdbcPrincipalIdentityStore.PROVIDER,
                Long.toString(account.id()), clock.instant(), null, 0);
        return database.sql("""
                        INSERT INTO arte_platform_principal_identity
                            (subject_id, provider, external_user_id, external_created_at, created_at, retired_at, version)
                        VALUES (:subject, :provider, :accountId, :birth, :created, NULL, 0)
                        """)
                .bind("subject", identity.subjectId()).bind("provider", identity.provider())
                .bind("accountId", identity.externalUserId()).bind("birth", account.createdAt())
                .bind("created", identity.createdAt()).fetch().rowsUpdated()
                .filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> RbacIdentityProvider.failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class,
                        failure -> RbacIdentityProvider.failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT))
                .map(changed -> actor(identity, account));
    }

    private CurrentActor actor(PrincipalIdentity identity, RbacAccountReader.Account account) {
        var principal = RbacIdentityProvider.principal(identity, account);
        if (principal.status() != PrincipalStatusEnum.ACTIVE) {
            throw RbacIdentityProvider.failure(PlatformErrorCodeEnum.UNAUTHENTICATED);
        }
        return new CurrentActor(new TrustedActor(principal, clock.instant()), account.name());
    }

    /**
     * 已在本事务锁定的主体和当前 RBAC 账号名。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 15:06 ✾
     */
    public record CurrentActor(TrustedActor actor, String accountName) {
    }
}
