package com.arte.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 按授权码摘要串行化兑换，维护 OAuth 业务授权及其独立撤销状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Component
final class OAuthGrants {
    private final JdbcClient sql;

    OAuthGrants(JdbcClient sql) {
        this.sql = sql;
    }

    String authorizationForCode(String code) {
        return sql.sql("SELECT authorization_id FROM arte_oauth_grant WHERE code_digest = :digest")
                .param("digest", digest(code)).query(String.class).optional().orElse(null);
    }

    Client client(String id, boolean lock) {
        return sql.sql("SELECT enabled, disable_epoch FROM arte_oauth_client_state WHERE client_id = :id"
                        + (lock ? " FOR SHARE" : ""))
                .param("id", id).query((row, index) -> new Client(row.getBoolean(1), row.getLong(2)))
                .optional().orElse(null);
    }

    String consentAuthorization(String state, boolean lock) {
        if (state == null || state.length() > 500) {
            return null;
        }
        return sql.sql("""
                SELECT id FROM oauth2_authorization WHERE state = :state
                AND created_at > CURRENT_TIMESTAMP(6) - INTERVAL 10 MINUTE
                """ + (lock ? " FOR UPDATE" : ""))
                .param("state", state).query(String.class).optional().orElse(null);
    }

    Grant pending(String authorization, String code, String subject, long accountEpoch, String clientId,
            long clientEpoch, String resource, AccountAuthority.Membership membership) {
        String id = UUID.randomUUID().toString();
        sql.sql("""
                INSERT INTO arte_oauth_grant (grant_id, authorization_id, code_digest, subject_id, account_epoch,
                    client_id, client_epoch, resource, granted_scope, tenant_id, workspace_id, tenant_generation,
                    workspace_generation, state, expires_at)
                VALUES (:id, :authorization, :code, :subject, :account, :client, :clientEpoch, :resource, :scope,
                    :tenant, :workspace, :tenantGeneration, :workspaceGeneration, 'PENDING', CURRENT_TIMESTAMP(6) + INTERVAL 8 HOUR)
                """).param("id", id).param("authorization", authorization).param("code", digest(code))
                .param("subject", subject).param("account", accountEpoch).param("client", clientId)
                .param("clientEpoch", clientEpoch).param("resource", resource).param("scope", AuthorizationSettings.SCOPE)
                .param("tenant", membership.tenant()).param("workspace", membership.workspace())
                .param("tenantGeneration", membership.tenantGeneration())
                .param("workspaceGeneration", membership.workspaceGeneration()).update();
        return byAuthorization(authorization);
    }

    Grant lockCode(String code) {
        return read(sql.sql("SELECT * FROM arte_oauth_grant WHERE code_digest = :value FOR UPDATE"), digest(code));
    }

    Grant byAuthorization(String authorization) {
        return read(sql.sql("SELECT * FROM arte_oauth_grant WHERE authorization_id = :value"), authorization);
    }

    private static Grant read(JdbcClient.StatementSpec query, String value) {
        return query.param("value", value).query((row, index) -> new Grant(row.getString("grant_id"),
                row.getString("authorization_id"), row.getString("subject_id"), row.getLong("account_epoch"),
                row.getString("client_id"), row.getLong("client_epoch"), row.getString("resource"),
                row.getString("granted_scope"), row.getString("tenant_id"), row.getString("workspace_id"),
                row.getLong("tenant_generation"), row.getLong("workspace_generation"), row.getString("state"),
                row.getTimestamp("expires_at").toInstant())).optional().orElse(null);
    }

    void activate(Grant grant) {
        int updated = sql.sql("""
                UPDATE arte_oauth_grant SET state = 'ACTIVE', activated_at = CURRENT_TIMESTAMP(6)
                WHERE grant_id = :id AND state = 'PENDING'
                """).param("id", grant.id()).update();
        if (updated != 1) {
            throw new IllegalStateException("OAuth grant was not pending");
        }
    }

    boolean revoke(String id, String subject, String reason) {
        return sql.sql("""
                UPDATE arte_oauth_grant SET state = 'REVOKED', revoked_at = CURRENT_TIMESTAMP(6), revoke_reason = :reason
                WHERE grant_id = :id AND subject_id = :subject AND state <> 'REVOKED'
                """).param("id", id).param("subject", subject).param("reason", reason).update() == 1;
    }

    List<String> activeGrantIds(String subject) {
        return sql.sql("""
                SELECT grant_id FROM arte_oauth_grant WHERE subject_id = :subject AND state = 'ACTIVE'
                AND expires_at > CURRENT_TIMESTAMP(6) ORDER BY created_at DESC
                """).param("subject", subject).query(String.class).list();
    }

    private static String digest(String code) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    record Client(boolean enabled, long epoch) {}

    record Grant(String id, String authorization, String subject, long accountEpoch, String client, long clientEpoch,
                 String resource, String scope, String tenant, String workspace, long tenantGeneration,
                 long workspaceGeneration, String state, Instant expires) {
        boolean holds(AccountAuthority.Membership membership) {
            return membership != null && tenant.equals(membership.tenant()) && workspace.equals(membership.workspace())
                    && tenantGeneration == membership.tenantGeneration() && workspaceGeneration == membership.workspaceGeneration();
        }
    }
}
