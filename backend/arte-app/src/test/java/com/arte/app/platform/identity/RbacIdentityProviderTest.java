package com.arte.app.platform.identity;

import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.enums.StatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.UserOnlineInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 JDBC、本地事务与数据库唯一约束；不依赖 Redis 或运行中的 app。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 13:35 ✾
 */
class RbacIdentityProviderTest {
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private RbacAccountReader accounts;
    private JdbcPrincipalIdentityStore store;
    private RbacIdentityProvider provider;

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE arte_rbac_user(id BIGINT PRIMARY KEY, user_name VARCHAR(64) UNIQUE, status INT, create_time TIMESTAMP NOT NULL)");
        jdbc.execute("CREATE TABLE arte_platform_principal_identity(subject_id VARCHAR(256) PRIMARY KEY, provider VARCHAR(96), "
                + "external_user_id VARCHAR(64), external_created_at TIMESTAMP NOT NULL, created_at TIMESTAMP NOT NULL, retired_at TIMESTAMP, "
                + "version BIGINT NOT NULL, UNIQUE(provider,external_user_id))");
        accounts = new RbacAccountReader(source, new RbacAccountTestConfiguration().accountQueries(source));
        store = new JdbcPrincipalIdentityStore(source, accounts);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        provider = new RbacIdentityProvider(accounts, store, tx, Clock.systemUTC());
        add(1, "alice");
    }

    private void add(long id, String name) {
        jdbc.update("INSERT INTO arte_rbac_user VALUES(?,?,1,?)", id, name, Timestamp.valueOf("2026-10-10 10:00:00"));
    }

    private String subject() {
        return provider.resolveAuthenticatedName("alice").orElseThrow().subjectId();
    }

    @Test
    void fullLongAccountIdPreservesDatabaseSubjectAndCurrentRead() {
        long accountId = Long.MAX_VALUE;
        add(accountId, "large-account");
        String subjectId = provider.resolveAuthenticatedName("large-account").orElseThrow().subjectId();
        assertEquals(Long.toString(accountId), store.findBySubjectId(subjectId).orElseThrow().externalUserId());
        var session = new JwtUserDto(new UserOnlineInfo().setId(accountId).setUserName("large-account")
                .setStatus(StatusEnum.DOING).setAccountCreatedAt(accounts.findById(accountId).orElseThrow().createdAt()));
        assertEquals(subjectId, provider.actor(new UsernamePasswordAuthenticationToken(session, null, List.of()))
                .principal().subjectId());
        tx.executeWithoutResult(status -> assertEquals(PrincipalStatusEnum.ACTIVE,
                provider.findCurrentBySubjectId(subjectId).orElseThrow().status()));
        jdbc.update("UPDATE arte_rbac_user SET status=3 WHERE id=?", accountId);
        assertEquals(PrincipalStatusEnum.SUSPENDED, provider.findBySubjectId(subjectId).orElseThrow().status());
    }

    @Test
    void allocatesOpaqueSubjectOnceAndRenamePreservesIt() {
        String id = subject();
        assertDoesNotThrow(() -> UUID.fromString(id));
        assertEquals(id, subject());
        jdbc.update("UPDATE arte_rbac_user SET user_name='renamed' WHERE id=1");
        assertTrue(provider.resolveAuthenticatedName("alice").isEmpty());
        assertEquals(id, provider.resolveAuthenticatedName("renamed").orElseThrow().subjectId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM arte_platform_principal_identity", Integer.class));
    }

    @Test
    void concurrentInitializationHasOneSubject() throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = java.util.stream.IntStream.range(0, 16).mapToObj(i -> pool.submit(this::subject)).toList();
            String first = futures.getFirst().get(10, TimeUnit.SECONDS);
            for (var future : futures) assertEquals(first, future.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM arte_platform_principal_identity", Integer.class));
    }

    @Test
    void outerRollbackAlsoRollsBackIdentityMapping() {
        tx.executeWithoutResult(status -> {
            subject();
            status.setRollbackOnly();
        });
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM arte_platform_principal_identity", Integer.class));
    }

    @Test
    void disabledAccountIsNotActiveEvenWithExistingMapping() {
        String id = subject();
        jdbc.update("UPDATE arte_rbac_user SET status=3 WHERE id=1");
        assertEquals(PrincipalStatusEnum.SUSPENDED, provider.findBySubjectId(id).orElseThrow().status());
        assertEquals(PrincipalStatusEnum.SUSPENDED, provider.resolveAuthenticatedName("alice").orElseThrow().status());
    }

    @Test
    void inactiveUnmappedAccountCannotCreateIdentity() {
        jdbc.update("UPDATE arte_rbac_user SET status=0 WHERE id=1");
        assertEquals(PlatformErrorCodeEnum.UNAUTHENTICATED, assertThrows(PlatformException.class, this::subject).getCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM arte_platform_principal_identity", Integer.class));
    }

    @Test
    void currentIdentityRequiresSameDatasourceTransactionAndSeesDatabaseState() {
        String id = subject();
        assertThrows(IllegalStateException.class, () -> provider.findCurrentBySubjectId(id));
        tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE arte_rbac_user SET status=3 WHERE id=1");
            assertEquals(PrincipalStatusEnum.SUSPENDED, provider.findCurrentBySubjectId(id).orElseThrow().status());
        });
        var other = new DriverManagerDataSource("jdbc:h2:mem:otherIdentity", "sa", "");
        new TransactionTemplate(new DataSourceTransactionManager(other)).executeWithoutResult(status ->
                assertThrows(IllegalStateException.class, () -> provider.findCurrentBySubjectId(id)));
    }

    @Test
    void retiredMappingRemainsDeletedAfterReenableAndCannotBeRebound() {
        String id = subject();
        tx.executeWithoutResult(status -> assertTrue(store.retire(id, Instant.now().plusSeconds(1), 0)));
        assertEquals(PrincipalStatusEnum.DELETED, provider.findBySubjectId(id).orElseThrow().status());
        assertEquals(PrincipalStatusEnum.DELETED, provider.resolveAuthenticatedName("alice").orElseThrow().status());
        tx.executeWithoutResult(status -> assertFalse(store.retire(id, Instant.now().plusSeconds(2), 0)));
    }

    @Test
    void sameNameNewAccountDoesNotInheritOldIdentity() {
        String old = subject();
        jdbc.update("DELETE FROM arte_rbac_user WHERE id=1");
        add(2, "alice");
        assertNotEquals(old, subject());
        assertEquals(PrincipalStatusEnum.DELETED, provider.findBySubjectId(old).orElseThrow().status());
    }

    @Test
    void reusedPrimaryKeyIsRejectedByBirthFingerprint() {
        subject();
        jdbc.update("UPDATE arte_rbac_user SET create_time='2026-10-11 00:00:00' WHERE id=1");
        assertEquals(PlatformErrorCodeEnum.IDENTITY_CONFLICT, assertThrows(PlatformException.class, this::subject).getCode());
    }

    @Test
    void httpActorRequiresAuthenticatedSessionPrimaryKeyAndName() {
        var session = new JwtUserDto(new UserOnlineInfo().setId(1L).setUserName("alice").setStatus(StatusEnum.DOING)
                .setAccountCreatedAt(accounts.findById(1L).orElseThrow().createdAt()));
        var auth = new UsernamePasswordAuthenticationToken(session, null, List.of());
        assertEquals(subject(), provider.actor(auth).principal().subjectId());
        assertThrows(PlatformException.class, () -> provider.actor(new UsernamePasswordAuthenticationToken("alice", null, List.of())));
        jdbc.update("UPDATE arte_rbac_user SET user_name='renamed' WHERE id=1");
        add(2, "alice");
        assertEquals(PlatformErrorCodeEnum.UNAUTHENTICATED, assertThrows(PlatformException.class, () -> provider.actor(auth)).getCode());
    }

    @Test
    void executionSnapshotKeepsStableIdentityButRenameRequiresTheCurrentAuthenticatedName() {
        var current = provider.resolveAuthenticatedName("alice").orElseThrow();
        var snapshot = ExecutionPrincipal.from(current, "alice");
        tx.executeWithoutResult(status -> assertEquals(current, provider.findCurrentExecutionPrincipal(snapshot).orElseThrow()));
        jdbc.update("UPDATE arte_rbac_user SET user_name='renamed' WHERE id=1");
        var renamed = provider.resolveAuthenticatedName("renamed").orElseThrow();
        assertTrue(snapshot.sameIdentityAs(renamed));
        tx.executeWithoutResult(status -> assertTrue(provider.findCurrentExecutionPrincipal(snapshot).isEmpty()));
        var fresh = ExecutionPrincipal.from(renamed, "renamed");
        tx.executeWithoutResult(status -> assertEquals(renamed, provider.findCurrentExecutionPrincipal(fresh).orElseThrow()));
        add(2, "alice");
        var replacement = provider.resolveAuthenticatedName("alice").orElseThrow();
        assertFalse(snapshot.sameIdentityAs(replacement));
        assertNotEquals(current.subjectId(), replacement.subjectId());
    }

    @Test
    void executionIdentityComparisonCannotHideCurrentAccountSuspension() {
        var current = provider.resolveAuthenticatedName("alice").orElseThrow();
        var snapshot = ExecutionPrincipal.from(current, "alice");
        jdbc.update("UPDATE arte_rbac_user SET status=3 WHERE id=1");
        tx.executeWithoutResult(status -> {
            var suspended = provider.findCurrentExecutionPrincipal(snapshot).orElseThrow();
            assertTrue(snapshot.sameIdentityAs(suspended));
            assertEquals(PrincipalStatusEnum.SUSPENDED, suspended.status());
            assertThrows(IllegalArgumentException.class, () -> ExecutionPrincipal.from(suspended, "alice"));
        });
    }
}
