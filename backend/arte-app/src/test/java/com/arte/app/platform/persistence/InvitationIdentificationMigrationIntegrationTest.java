package com.arte.app.platform.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataAccessException;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;

import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 真实 MySQL 验证旧自动命名 CHECK 升级、重复安装及邀请历史保留。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/10 16:50 ✾
 */
@EnabledIfSystemProperty(named = "platform.test.mysql", matches = ".+")
class InvitationIdentificationMigrationIntegrationTest {
    private static final Duration WAIT = Duration.ofSeconds(10);

    @Test
    void upgradesOldConstraintWithoutLosingHistoryOrWeakeningOtherChecks() {
        String adminUrl = System.getProperty("platform.test.mysql");
        if (!adminUrl.matches("(?:r2dbc|jdbc):mysql://(127\\.0\\.0\\.1|localhost):[0-9]+/mysql(?:\\?.*)?"))
            throw new IllegalArgumentException("Expected an isolated localhost MySQL admin URL");
        String schema = "invitation_migration_" + UUID.randomUUID().toString().replace("-", "");
        String password = System.getenv().getOrDefault("ARTE_R4_MYSQL_ADMIN_PASSWORD", "platform-test");
        var admin = AiR2dbcTestDatabase.connect(AiR2dbcTestDatabase.mysql(adminUrl, "root", password));
        var connections = AiR2dbcTestDatabase.mysql(adminUrl.replaceFirst("/mysql(?=\\?|$)", "/" + schema), "root", password);
        var database = AiR2dbcTestDatabase.connect(connections);
        admin.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        try {
            new ResourceDatabasePopulator(
                    new FileSystemResource("scripts/arte-platform-identity-ddl-mysql.sql"),
                    new FileSystemResource("scripts/arte-platform-workspace-ddl-mysql.sql"),
                    new FileSystemResource("scripts/arte-platform-membership-invitation-ddl-mysql.sql"))
                    .populate(connections).block(WAIT);
            database.execute("""
                    INSERT INTO arte_platform_principal_identity (subject_id, provider, external_user_id, external_created_at, created_at)
                    VALUES ('actor', 'arte-rbac', '1', '2025-01-01', '2025-01-01')
                    """);
            database.execute("""
                    INSERT INTO arte_platform_tenant (id, name, type, state, created_by, version, auth_epoch, created_at, updated_at)
                    VALUES ('tenant', 'fixture tenant', 1, 0, 'actor', 0, 0, '2025-01-01', '2025-01-01')
                    """);
            database.execute("""
                    INSERT INTO arte_platform_workspace (tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at)
                    VALUES ('tenant', 'workspace', 'fixture workspace', '', 0, 'actor', 0, 0, '2025-01-01', '2025-01-01')
                    """);
            database.execute("ALTER TABLE arte_platform_membership_invitation DROP CHECK ck_platform_invitation_state,"
                    + " ADD CHECK (state BETWEEN 0 AND 3 AND version >= 0)");
            database.execute("""
                    INSERT INTO arte_platform_membership_invitation
                        (id, tenant_id, workspace_id, target_subject_id, issued_by, role, state, expires_at, version)
                    VALUES ('legacy', 'tenant', 'workspace', 'actor', 'actor', 2, 0, '2030-01-01', 0)
                    """);
            var invitations = database.sql("SELECT * FROM arte_platform_membership_invitation").fetch().all().collectList();
            var before = invitations.block(WAIT);
            assertEquals(1, before.size());
            var migration = new ResourceDatabasePopulator(
                    new FileSystemResource("scripts/arte-platform-membership-invitation-identification-migration-mysql.sql"));
            migration.populate(connections).then(migration.populate(connections)).block(WAIT);
            assertEquals(before, invitations.block(WAIT));
            assertEquals(1L, database.sql("UPDATE arte_platform_membership_invitation SET state=4,version=1 WHERE id='legacy'")
                    .fetch().rowsUpdated().block(WAIT));
            assertThrows(DataAccessException.class,
                    () -> database.execute("UPDATE arte_platform_membership_invitation SET state=5 WHERE id='legacy'"));
            assertThrows(DataAccessException.class,
                    () -> database.execute("UPDATE arte_platform_membership_invitation SET version=-1 WHERE id='legacy'"));
            assertThrows(DataAccessException.class,
                    () -> database.execute("UPDATE arte_platform_membership_invitation SET state=1 WHERE id='legacy'"));
        } finally {
            admin.execute("DROP DATABASE " + schema);
        }
    }
}
