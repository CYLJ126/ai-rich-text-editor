package com.arte.app.platform.identity;

import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class R2dbcRbacAuthorizationReadsTest {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String DIRECT = "aiTool:invoke";
    private static final String INHERITED = "aiTool:approve";
    private AiR2dbcTestDatabase database;
    private R2dbcCurrentOperations operations;

    @BeforeEach
    void setup() {
        database = AiR2dbcTestDatabase.connect(AiR2dbcTestDatabase.h2("mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=200", "sa", ""));
        database.execute("""
                CREATE TABLE arte_rbac_relation(source VARCHAR(64),binding_type VARCHAR(32),target VARCHAR(64),
                    PRIMARY KEY(source,binding_type,target))
                """);
        database.execute("CREATE TABLE arte_rbac_role(role_code VARCHAR(64) PRIMARY KEY,status VARCHAR(4))");
        database.execute("INSERT INTO arte_rbac_role VALUES ('reviewers','1')");
        database.execute("INSERT INTO arte_rbac_relation VALUES ('alice','user_to_operation',?),"
                + "('alice','user_to_role','reviewers'),('reviewers','role_to_operation',?)", DIRECT, INHERITED);
        operations = new R2dbcCurrentOperations(database.client());
    }

    @AfterEach
    void cleanup() {
        database.execute("DROP ALL OBJECTS");
    }

    @Test
    void repeatedCurrentChecksSeeRevocationAndRoleStatusWithinTheSameTransaction() {
        var result = database.transactions().required(() -> operations.current("alice").doOnNext(values ->
                        assertEquals(Set.of(DIRECT, INHERITED), values))
                .then(revokeDirect()).then(database.sql("UPDATE arte_rbac_role SET status='3' WHERE role_code='reviewers'").then())
                .then(operations.current("alice"))).block(WAIT);
        assertEquals(Set.of(), result);
        assertFalse(database.transactions().readOnly(() -> operations.permittedInSnapshot("alice", DIRECT)).block(WAIT));
    }

    @Test
    void independentSnapshotReadsCommittedGrantsAndCannotReplaceTheCurrentRead() {
        var rollback = new IllegalStateException("permission fixture rollback");
        assertSame(rollback, assertThrows(IllegalStateException.class, () -> database.transactions().required(() ->
                revokeDirect().then(database.transactions().readOnly(() -> operations.permittedInSnapshot("alice", DIRECT))
                                .contextWrite(ignored -> Context.empty()))
                        .doOnNext(allowed -> assertTrue(allowed, "Separate transaction sees the committed grant"))
                        .then(operations.current("alice"))
                        .doOnNext(values -> assertEquals(Set.of(INHERITED), values))
                        .then(Mono.error(rollback))).block(WAIT)));
        assertTrue(database.transactions().required(() -> operations.permitted("alice", DIRECT)).block(WAIT));
    }

    @Test
    void lockedPermissionReadBlocksConcurrentRevocationUntilCallerFinishes() {
        database.transactions().required(() -> operations.current("alice")
                .doOnNext(values -> assertTrue(values.contains(DIRECT)))
                .then(revokeDirect().contextWrite(ignored -> Context.empty())
                        .then(Mono.<Void>error(new AssertionError("Permission update should wait for the caller lock")))
                        .onErrorResume(DataAccessException.class, locked -> Mono.empty()))).block(WAIT);
        revokeDirect().block(WAIT);
        assertEquals(Set.of(INHERITED), database.transactions().required(() -> operations.current("alice")).block(WAIT));
    }

    @Test
    void oversizedPermissionRelationCannotAuthorizeFromATruncatedSet() {
        database.execute("INSERT INTO arte_rbac_relation SELECT 'alice','user_to_operation',CONCAT('generated:',X) FROM SYSTEM_RANGE(1,256)");
        assertThrows(AccessDeniedException.class, () -> database.transactions().required(() ->
                operations.permitted("alice", DIRECT)).block(WAIT));
    }

    private Mono<Void> revokeDirect() {
        return database.sql("DELETE FROM arte_rbac_relation WHERE source='alice' AND binding_type='user_to_operation'").then();
    }
}
