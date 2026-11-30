package com.arte.app.platform.persistence;

import io.r2dbc.spi.R2dbcException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 真实 MySQL 验证空库初始化后的成员邀请约束。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/10 16:50 ✾
 */
@EnabledIfSystemProperty(named = "platform.test.mysql", matches = ".+")
class MembershipInvitationSchemaIntegrationTest {
    private static final Duration WAIT = Duration.ofSeconds(10);

    @Test
    void freshSchemaAcceptsDeclineAndRejectsInvalidStateVersionAndAcceptance() throws Exception {
        String adminUrl = System.getProperty("platform.test.mysql");
        if (!adminUrl.matches("r2dbc:mysql://(127\\.0\\.0\\.1|localhost):[0-9]+/mysql(?:\\?.*)?"))
            throw new IllegalArgumentException("Expected an isolated localhost MySQL admin URL");
        try (var schema = new R2dbcMySqlTestSchema(adminUrl)) {
            var connections = schema.connections();
            var database = schema.database();
            new ResourceDatabasePopulator(
                    AppSchemaSql.IDENTITY.resource(),
                    AppSchemaSql.WORKSPACE.resource(),
                    AppSchemaSql.MEMBERSHIP_INVITATION.resource())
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
            database.execute("""
                    INSERT INTO arte_platform_membership_invitation
                        (id, tenant_id, workspace_id, target_subject_id, issued_by, role, state, expires_at, version)
                    VALUES ('invitation', 'tenant', 'workspace', 'actor', 'actor', 2, 0, '2030-01-01', 0)
                    """);
            assertEquals(1L, database.sql("UPDATE arte_platform_membership_invitation SET state=4,version=1 WHERE id='invitation'")
                    .fetch().rowsUpdated().block(WAIT));
            assertCheckViolation(database, "UPDATE arte_platform_membership_invitation SET state=5 WHERE id='invitation'");
            assertCheckViolation(database, "UPDATE arte_platform_membership_invitation SET version=-1 WHERE id='invitation'");
            assertCheckViolation(database, "UPDATE arte_platform_membership_invitation SET state=1 WHERE id='invitation'");
        }
    }

    private static void assertCheckViolation(AiR2dbcTestDatabase database, String sql) {
        var failure = assertThrows(DataAccessException.class, () -> database.execute(sql));
        assertEquals(3819, assertInstanceOf(R2dbcException.class, failure.getRootCause()).getErrorCode());
    }
}
