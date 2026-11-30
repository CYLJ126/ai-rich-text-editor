package com.arte.app.platform.persistence;

import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandScope;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class R2dbcPlatformPersistenceIntegrationTest {

    @Test
    void initializesOnlyOneWorkspaceAndKeepsTheReceiptAcrossReplaysAndDifferentKeys() throws Exception {
        try (var fixture = new R2dbcPlatformTestFixture()) {
            var login = fixture.alice();
            var first = fixture.initialize(login);
            var replay = fixture.initialize(login);
            var other = fixture.personal.initialize(login, meta("different")).block(R2dbcPlatformTestFixture.WAIT);
            assertEquals(first.operationId(), replay.operationId());
            assertEquals(CommandDeliveryEnum.REPLAYED, replay.delivery());
            assertEquals(first.value(), replay.value());
            assertEquals(first.value().workspace().scope(), other.value().workspace().scope());
            assertState(fixture.database, 2);
            String subject = fixture.actor(login).principal().subjectId();
            var key = new CommandIdentity(subject, new CommandScope(null, null), "personal:initialize", "initialize");
            var stored = fixture.database.transactions().readOnly(() -> fixture.receipts.find(key)).block(R2dbcPlatformTestFixture.WAIT);
            assertEquals(first, stored.receipt());
        }
    }

    @Test
    void concurrentRequestsAcrossTwoServiceInstancesCreateOnlyOnePersonalWorkspace() throws Exception {
        try (var fixture = new R2dbcPlatformTestFixture()) {
            var login = fixture.alice();
            var second = fixture.independentPersonalService();
            var scopes = Flux.range(0, 12).flatMap(index -> {
                var service = index % 2 == 0 ? fixture.personal : second;
                return service.initialize(login, meta("initialize-" + index))
                        .subscribeOn(Schedulers.boundedElastic()).map(result -> result.value().workspace().scope());
            }, 4).distinct().collectList().block(R2dbcPlatformTestFixture.WAIT);
            assertEquals(1, scopes.size());
            assertState(fixture.database, 12);
        }
    }

    @Test
    void outerRollbackRemovesEveryInitializationWriteWhileKeepingTheAlreadyBoundIdentity() throws Exception {
        try (var fixture = new R2dbcPlatformTestFixture()) {
            var auth = fixture.alice();
            fixture.actor(auth);
            var db = fixture.database;
            var failure = assertThrows(IllegalStateException.class, () -> db.transactions().required(() ->
                    fixture.personal.initialize(auth, meta("rollback"))
                            .then(db.transactions().markRollbackOnly())).block(R2dbcPlatformTestFixture.WAIT));
            assertEquals("App R2DBC transaction is marked rollback-only", failure.getMessage());
            for (String suffix : List.of("tenant", "workspace", "tenant_member", "workspace_member", "tenant_policy", "workspace_policy",
                    "workspace_preference", "command", "outbox", "audit")) {
                assertEquals(0L, count(db, suffix), suffix);
            }
            assertEquals(1L, count(db, "principal_identity"));
        }
    }

    private static void assertState(AiR2dbcTestDatabase db, long receipts) {
        for (String suffix : List.of("tenant", "workspace", "workspace_preference", "outbox", "audit"))
            assertEquals(1L, count(db, suffix), suffix);
        assertEquals(receipts, count(db, "command"));
    }

    private static long count(AiR2dbcTestDatabase db, String suffix) {
        return db.scalar("SELECT COUNT(*) FROM arte_platform_" + suffix, Long.class);
    }

    private static CommandMeta meta(String key) {
        return new CommandMeta(key, "platform-fixture");
    }
}
