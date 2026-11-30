package com.arte.app.platform.persistence;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.workspace.R2dbcPersonalWorkspaceService;
import com.arte.app.platform.workspace.R2dbcWorkspaceWriteService;
import com.arte.core.application.workspace.DefaultWorkspacePolicies;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.WorkspaceViews.PersonalWorkspaceView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.utils.ContentDigests;
import io.r2dbc.spi.Connection;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Isolated platform schema and services for integration tests using the production R2DBC transaction boundary.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/13 17:22 ✾
 */
final class R2dbcPlatformTestFixture implements AutoCloseable {
    static final Duration WAIT = Duration.ofSeconds(10);
    private static final LocalDateTime ACCOUNT_CREATED_AT = LocalDateTime.of(2026, 10, 10, 10, 0);
    final PlatformJson json = new PlatformJson();
    final AiR2dbcTestDatabase database;
    final R2dbcRbacIdentityService identities;
    final R2dbcPublicOutboxStore outbox;
    final R2dbcCommandReceiptStore receipts;
    final R2dbcPersonalWorkspaceService personal;
    final Clock clock = Clock.systemUTC();
    private final R2dbcMySqlTestSchema mysql;
    private Connection ddl;

    R2dbcPlatformTestFixture() throws IOException {
        String url = System.getProperty("platform.test.mysql");
        mysql = url == null ? null : new R2dbcMySqlTestSchema(url);
        database = mysql == null ? AiR2dbcTestDatabase.connect(AiR2dbcTestDatabase.h2(
                "mem:platform_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "")) : mysql.database();
        var client = database.client();
        var tx = database.transactions();
        identities = new R2dbcRbacIdentityService(client, tx);
        outbox = new R2dbcPublicOutboxStore(client, tx);
        receipts = new R2dbcCommandReceiptStore(client, tx, json);
        personal = personalService(database, identities, receipts, outbox);
        try {
            ddl = Mono.from(client.getConnectionFactory().create()).block(WAIT);
            installSchema(AppSchemaSql.IDENTITY, AppSchemaSql.WORKSPACE,
                    AppSchemaSql.MEMBERSHIP_INVITATION, AppSchemaSql.PERSONAL_POLICY_TEMPLATE);
            if (mysql == null) {
                database.execute("ALTER TABLE arte_platform_principal_identity ALTER COLUMN created_at TIMESTAMP(6) WITH TIME ZONE");
                database.execute("ALTER TABLE arte_platform_principal_identity ALTER COLUMN retired_at TIMESTAMP(6) WITH TIME ZONE");
            }
            database.execute("""
                    CREATE TABLE arte_rbac_user (
                        id BIGINT PRIMARY KEY, user_name VARCHAR(64) UNIQUE, status CHAR(1), create_time DATETIME(6) NOT NULL)
                    """);
            database.execute("INSERT INTO arte_rbac_user VALUES (1, 'alice', '1', ?)", ACCOUNT_CREATED_AT);
        } catch (IOException | RuntimeException failure) {
            try {
                close();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    void installSchema(AppSchemaSql... sections) throws IOException {
        for (AppSchemaSql section : sections) {
            installSql(section.read());
        }
    }

    void installDdl(String path) throws IOException {
        installSql(Files.readString(Path.of(path)));
    }

    private void installSql(String sql) {
        if (mysql == null) {
            sql = sql.replaceAll("(?i)CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+", "")
                    .replaceAll("(?i)ENGINE\\s*=\\s*InnoDB", "").replaceAll("(?im)^SET\\s+[^;]*;", "");
        }
        new ResourceDatabasePopulator(new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8))).populate(ddl).block(WAIT);
    }

    Authentication alice() {
        return ManagementHttpHarness.login(database, 1L, "alice");
    }

    Authentication addMember(Scope scope, long accountId, String accountName) {
        database.execute("INSERT INTO arte_rbac_user VALUES (?, ?, '1', ?)", accountId, accountName, ACCOUNT_CREATED_AT);
        var auth = ManagementHttpHarness.login(database, accountId, accountName);
        String subject = actor(auth).principal().subjectId();
        database.execute("""
                INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                VALUES (?, ?, ?, 2, 0, 0, 0)
                """, UUID.randomUUID().toString(), scope.tenantId(), subject);
        database.execute("""
                INSERT INTO arte_platform_workspace_member (id, tenant_id, workspace_id, subject_id, subject_digest,
                    workspace_created_at, role, state, generation, version)
                SELECT ?, tenant_id, id, ?, ?, created_at, 2, 0, 0, 0 FROM arte_platform_workspace
                WHERE tenant_id = ? AND id = ?
                """, UUID.randomUUID().toString(), subject, ContentDigests.sha256(subject), scope.tenantId(), scope.workspaceId());
        return auth;
    }

    TrustedActor actor(Authentication auth) {
        return database.transactions().required(() -> identities.requireCurrentActor(auth)).block(WAIT).actor();
    }

    CommandReceipt<PersonalWorkspaceView> initialize(Authentication auth) {
        return personal.initialize(auth, new CommandMeta("initialize", "platform-fixture")).block(WAIT);
    }

    R2dbcPersonalWorkspaceService independentPersonalService() {
        var peer = AiR2dbcTestDatabase.connect(database.client().getConnectionFactory());
        var client = peer.client();
        var tx = peer.transactions();
        return personalService(peer, new R2dbcRbacIdentityService(client, tx),
                new R2dbcCommandReceiptStore(client, tx, json), new R2dbcPublicOutboxStore(client, tx));
    }

    private R2dbcPersonalWorkspaceService personalService(AiR2dbcTestDatabase data, R2dbcRbacIdentityService identity,
                                                          R2dbcCommandReceiptStore receiptStore, R2dbcPublicOutboxStore events) {
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var defaults = DefaultWorkspacePolicies.conservativePersonalDefaults();
        var writes = new R2dbcWorkspaceWriteService(data.client(), data.transactions(), identity, receiptStore, events, json, ids, clock,
                defaults, List.of());
        return new R2dbcPersonalWorkspaceService(data.client(), data.transactions(), identity, receiptStore, writes, events, defaults, json, ids, clock);
    }

    @Override
    public void close() {
        try {
            if (ddl != null) Mono.from(ddl.close()).block(WAIT);
        } finally {
            if (mysql != null) mysql.close();
            else database.execute("DROP ALL OBJECTS");
        }
    }
}
