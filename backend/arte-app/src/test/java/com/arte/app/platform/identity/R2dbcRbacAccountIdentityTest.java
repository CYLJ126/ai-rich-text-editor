package com.arte.app.platform.identity;

import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.UserOnlineInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class R2dbcRbacAccountIdentityTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final LocalDateTime BIRTH = LocalDateTime.of(2026, 10, 10, 10, 0);
    private AiR2dbcTestDatabase database;
    private R2dbcRbacIdentityService identities;

    @BeforeEach
    void setup() {
        database = newDatabase();
        // 只建身份事实列。读取身份的 SQL 若引用密码列，测试会失败。
        database.execute("""
                CREATE TABLE arte_rbac_user(id BIGINT PRIMARY KEY, user_name VARCHAR(64) UNIQUE,
                    status VARCHAR(4), create_time TIMESTAMP NOT NULL)
                """);
        database.execute("""
                CREATE TABLE arte_platform_principal_identity(subject_id VARCHAR(256) PRIMARY KEY,
                    provider VARCHAR(96) NOT NULL, external_user_id VARCHAR(64) NOT NULL,
                    external_created_at TIMESTAMP NOT NULL, created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    retired_at TIMESTAMP WITH TIME ZONE, version BIGINT NOT NULL, UNIQUE(provider, external_user_id))
                """);
        insert(1L, "alice");
        identities = new R2dbcRbacIdentityService(database.client(), database.transactions());
    }

    @AfterEach
    void cleanup() {
        database.execute("DROP ALL OBJECTS");
    }

    @Test
    void currentSessionUsesTheSameAccountAndRejectsOldBirthOrDifferentName() {
        var account = current(1, "alice", BIRTH);
        assertEquals("alice", account.accountName());
        assertEquals(account.actor().principal(), database.transactions().readOnly(() ->
                identities.findAuthenticatedActorInSnapshot("alice")).block(WAIT).actor().principal());
        assertNull(database.transactions().required(() ->
                identities.resolveAuthenticatedName("alice' OR '1'='1")).block(WAIT));
        assertUnauthenticated(() -> current(1, "alice", BIRTH.minusDays(1)));
        assertUnauthenticated(() -> current(1, "other", BIRTH));
    }

    @Test
    void currentReadSeesUncommittedAccountChangesAndRollbackRestoresTheIdentity() {
        long id = Long.MAX_VALUE;
        insert(id, "large-account");
        var account = current(id, "large-account", BIRTH);
        assertEquals(Long.toString(id), database.scalar("SELECT external_user_id FROM arte_platform_principal_identity", String.class));
        var rollback = assertThrows(IllegalStateException.class, () -> database.transactions().required(() ->
                database.sql("UPDATE arte_rbac_user SET status='3' WHERE id=?", id).then()
                        .then(expectUnauthenticated(identities.requireCurrentActor(login(id, "large-account", BIRTH))))
                        .then(database.sql("DELETE FROM arte_rbac_user WHERE id=?", id).then())
                        .then(expectUnauthenticated(identities.requireCurrentActor(login(id, "large-account", BIRTH))))
                        .then(database.transactions().markRollbackOnly())).block(WAIT));
        assertEquals("App R2DBC transaction is marked rollback-only", rollback.getMessage());
        assertEquals(account.actor().principal(), current(id, "large-account", BIRTH).actor().principal());
    }

    @Test
    void currentReadHoldsAccountLockUntilTheCallerTransactionFinishes() {
        current(1, "alice", BIRTH);
        var update = database.sql("UPDATE arte_rbac_user SET status='3' WHERE id=1").fetch().rowsUpdated();
        database.transactions().required(() -> identities.requireCurrentActor(login(1, "alice", BIRTH))
                .then(update.contextWrite(ignored -> Context.empty())
                        .flatMap(changed -> Mono.<Void>error(new AssertionError("A concurrent update acquired the account lock")))
                        .onErrorResume(DataAccessException.class, locked -> Mono.empty()))).block(WAIT);
        assertEquals(1L, update.block(WAIT));
        assertUnauthenticated(() -> current(1, "alice", BIRTH));
    }

    @Test
    void currentReadRejectsMissingReadOnlyAndForeignTransactions() {
        var current = identities.requireCurrentActor(login(1, "alice", BIRTH));
        assertThrows(IllegalStateException.class, () -> current.block(WAIT));
        assertThrows(IllegalStateException.class, () -> database.transactions().readOnly(() -> current).block(WAIT));
        var other = newDatabase();
        try {
            assertThrows(IllegalStateException.class, () -> other.transactions().required(() -> current).block(WAIT));
        } finally {
            other.execute("DROP ALL OBJECTS");
        }
    }

    @Test
    void missingAndUnknownStatusesNeverGrantAnActiveAccount() {
        current(1, "alice", BIRTH);
        database.execute("UPDATE arte_rbac_user SET status=NULL WHERE id=1");
        assertUnauthenticated(() -> current(1, "alice", BIRTH));
        database.execute("UPDATE arte_rbac_user SET status='99' WHERE id=1");
        assertUnauthenticated(() -> current(1, "alice", BIRTH));
    }

    private static AiR2dbcTestDatabase newDatabase() {
        return AiR2dbcTestDatabase.connect(AiR2dbcTestDatabase.h2("mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=200", "sa", ""));
    }

    private void insert(long id, String name) {
        database.execute("INSERT INTO arte_rbac_user VALUES(?,?,'1',?)", id, name, BIRTH);
    }

    private R2dbcRbacIdentityService.CurrentActor current(long id, String name, LocalDateTime birth) {
        return database.transactions().required(() -> identities.requireCurrentActor(login(id, name, birth))).block(WAIT);
    }

    private static Authentication login(long id, String name, LocalDateTime birth) {
        var online = new UserOnlineInfo().setId(id).setUserName(name).setAccountCreatedAt(birth);
        return UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(online), null, List.of());
    }

    private static Mono<Void> expectUnauthenticated(Mono<R2dbcRbacIdentityService.CurrentActor> actor) {
        return actor.flatMap(current -> Mono.<Void>error(new AssertionError("Account should be unavailable")))
                .onErrorResume(PlatformException.class, failure -> {
                    assertEquals(PlatformErrorCodeEnum.UNAUTHENTICATED, failure.getCode());
                    return Mono.empty();
                });
    }

    private static void assertUnauthenticated(org.junit.jupiter.api.function.Executable work) {
        assertEquals(PlatformErrorCodeEnum.UNAUTHENTICATED, assertThrows(PlatformException.class, work).getCode());
    }
}
