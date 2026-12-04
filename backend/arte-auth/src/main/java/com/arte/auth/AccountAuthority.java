package com.arte.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 只读复用平台 BCrypt 凭据、稳定主体及账号与成员资格代次。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Component
final class AccountAuthority {
    private static final String EPOCH = "ARTE_ACCOUNT_EPOCH_";
    private static final Duration SESSION_LIFETIME = Duration.ofHours(8);
    private static final String ACCOUNT = """
            FROM arte_rbac_user u JOIN arte_platform_principal_identity p
              ON p.provider = 'arte-rbac' AND u.id = CAST(p.external_user_id AS UNSIGNED)
             AND p.external_user_id = CAST(u.id AS CHAR CHARACTER SET ascii)
             AND p.external_created_at = CONVERT_TZ(u.create_time, @@session.time_zone, :rbacZone)
            WHERE u.status = '1' AND p.retired_at IS NULL
            """;
    private static final String MEMBERSHIPS = """
            SELECT w.tenant_id, w.id, w.name, tm.generation AS tenant_generation, wm.generation AS workspace_generation
            FROM arte_platform_workspace_member wm
            JOIN arte_platform_workspace w ON w.tenant_id = wm.tenant_id AND w.id = wm.workspace_id
            JOIN arte_platform_tenant t ON t.id = wm.tenant_id
            JOIN arte_platform_tenant_member tm ON tm.tenant_id = wm.tenant_id AND tm.subject_id = wm.subject_id
            WHERE wm.subject_id = :subject AND wm.state = 0 AND tm.state = 0 AND w.state = 0 AND t.state = 0
            """;
    private final JdbcClient sql;
    private final PasswordEncoder passwords;
    private final String dummyHash;
    private final String rbacZone;

    AccountAuthority(JdbcClient sql, PasswordEncoder passwords, AuthorizationSettings settings) {
        this.sql = sql;
        this.passwords = passwords;
        this.rbacZone = settings.rbacSessionZone().getRules().isFixedOffset()
                ? offsetForMysql(settings.rbacSessionZone().getRules().getOffset(Instant.EPOCH).getId())
                : settings.rbacSessionZone().getId();
        this.dummyHash = passwords.encode(java.util.UUID.randomUUID().toString());
    }

    void verifyTimeZone() {
        boolean valid = sql.sql("""
                SELECT @@session.time_zone IN ('+00:00', 'UTC', 'Etc/UTC')
                       AND CONVERT_TZ(UTC_TIMESTAMP(), '+00:00', :rbacZone) IS NOT NULL
                """)
                .param("rbacZone", rbacZone).query(Boolean.class).single();
        if (!valid) {
            throw new IllegalStateException("OAuth JDBC requires UTC and MySQL must recognize the RBAC time zone");
        }
    }

    private static String offsetForMysql(String offset) {
        return "Z".equals(offset) ? "+00:00" : offset;
    }

    Authentication login(Authentication attempt) {
        String username = attempt.getName();
        Object presented = attempt.getCredentials();
        if (username.length() > 64 || !(presented instanceof String password) || password.length() > 256) {
            throw new BadCredentialsException("登录失败");
        }
        Login row = sql.sql("SELECT p.subject_id, u.security_epoch, u.password " + ACCOUNT
                        + " AND u.user_name = :name AND CAST(u.user_name AS BINARY) = CAST(:name AS BINARY)")
                .param("name", username).param("rbacZone", rbacZone)
                .query((rs, index) -> new Login(rs.getString(1), rs.getLong(2), rs.getString(3)))
                .optional().orElse(null);
        if (!passwords.matches(password, row == null ? dummyHash : row.hash()) || row == null
                || !current(row.subject(), row.epoch(), false)) {
            throw new BadCredentialsException("登录失败");
        }
        return UsernamePasswordAuthenticationToken.authenticated(row.subject(), null,
                List.of(new SimpleGrantedAuthority(EPOCH + row.epoch())));
    }

    boolean current(String subject, long epoch, boolean lock) {
        return sql.sql("SELECT u.security_epoch " + ACCOUNT + " AND p.subject_id = :subject" + (lock ? " FOR SHARE" : ""))
                .param("subject", subject).param("rbacZone", rbacZone).query(Long.class).optional()
                .filter(value -> value == epoch).isPresent();
    }

    long epoch(Authentication principal) {
        if (principal != null && principal.isAuthenticated()) {
            for (GrantedAuthority authority : principal.getAuthorities()) {
                if (authority.getAuthority().startsWith(EPOCH)) {
                    return Long.parseLong(authority.getAuthority().substring(EPOCH.length()));
                }
            }
        }
        return -1;
    }

    boolean freshSession(long createdMillis) {
        return Instant.now().isBefore(Instant.ofEpochMilli(createdMillis).plus(SESSION_LIFETIME));
    }

    List<Membership> workspaces(String subject) {
        return sql.sql(MEMBERSHIPS + " ORDER BY w.name, w.id").param("subject", subject)
                .query(AccountAuthority::membership).list();
    }

    Membership lockWorkspace(String subject, String workspace) {
        return sql.sql(MEMBERSHIPS + " AND w.id = :workspace FOR SHARE")
                .param("subject", subject).param("workspace", workspace)
                .query(AccountAuthority::membership).optional().orElse(null);
    }

    private static Membership membership(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Membership(row.getString(1), row.getString(2), row.getString(3), row.getLong(4), row.getLong(5));
    }

    private record Login(String subject, long epoch, String hash) {}

    record Membership(String tenant, String workspace, String name, long tenantGeneration, long workspaceGeneration) {}
}
