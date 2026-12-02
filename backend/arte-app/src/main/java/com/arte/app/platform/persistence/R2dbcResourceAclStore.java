package com.arte.app.platform.persistence;

import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.Tenant;
import com.arte.core.pojo.workspace.Workspace;
import io.r2dbc.spi.Row;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static com.arte.app.platform.persistence.PlatformJson.resourceGrantSourceKey;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;

/**
 * 在调用方的快照或写事务中读取并验证 ACL 投影，保存授权、权限代次与审计。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:39 ✾
 */
final class R2dbcResourceAclStore {
    private static final int MAX_GRANTS = 10000;

    private final DatabaseClient database;
    private final PlatformJson json;
    private final Clock clock;

    R2dbcResourceAclStore(DatabaseClient database, PlatformJson json, Clock clock) {
        this.database = database;
        this.json = json;
        this.clock = clock;
    }

    Mono<ResourceAccess> access(ResourceDescriptor descriptor, boolean lock) {
        ResourceRef ref = descriptor.resource();
        String key = resourceKey(ref);
        return database.sql("""
                SELECT resource_key, tenant_id, workspace_id, resource_id, resource_type, acl_version, payload
                FROM arte_platform_resource_access WHERE resource_key = :key
                """ + (lock ? " FOR UPDATE" : "")).bind("key", key).map((row, metadata) -> {
            ResourceAccess acl = json.read(row.get("payload", String.class), ResourceAccess.class);
            if (!ref.equals(acl.resource()) || !descriptor.ownership().equals(acl.ownership()) || !key.equals(row.get("resource_key", String.class))
                    || !ref.tenantId().equals(row.get("tenant_id", String.class)) || !ref.resourceId().equals(row.get("resource_id", String.class))
                    || !ref.type().value().equals(row.get("resource_type", String.class))
                    || !Objects.equals(acl.ownership().workspaceId(), row.get("workspace_id", String.class))
                    || acl.aclVersion() != row.get("acl_version", Long.class)) {
                throw unavailable();
            }
            return acl;
        }).one();
    }

    Mono<List<ResourceGrant>> grants(ResourceRef ref, boolean lock) {
        String key = resourceKey(ref);
        return database.sql("""
                SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                WHERE resource_key = :key ORDER BY id LIMIT :limit
                """ + (lock ? " FOR UPDATE" : "")).bind("key", key).bind("limit", MAX_GRANTS + 1).map((row, metadata) -> grant(ref, key, row))
                .all().collectList().map(grants -> {
            if (grants.size() > MAX_GRANTS) {
                throw unavailable();
            }
            return List.copyOf(grants);
        });
    }

    Mono<ResourceGrant> currentGrant(ResourceRef ref, String id) {
        String key = resourceKey(ref);
        return database.sql("""
                        SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                        WHERE resource_key = :key AND id = :id FOR UPDATE
                        """).bind("key", key).bind("id", id).map((row, metadata) -> grant(ref, key, row)).one();
    }

    Mono<Long> grantGeneration(Scope scope, String subject, boolean tenantOwned) {
        Mono<Long> tenant = activeGeneration(database.sql("""
                        SELECT state, generation FROM arte_platform_tenant_member
                        WHERE tenant_id = :tenant AND subject_id = :subject FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("subject", subject));
        if (tenantOwned) {
            return tenant;
        }
        return tenant.then(activeGeneration(database.sql("""
                        SELECT state, generation FROM arte_platform_workspace_member
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("subject", subject)));
    }

    private static Mono<Long> activeGeneration(DatabaseClient.GenericExecuteSpec query) {
        return query.map((row, metadata) -> {
            if (!MembershipStateEnum.ACTIVE.getValue().equals(row.get("state", Integer.class))) {
                throw error(PlatformErrorCodeEnum.ACCESS_DENIED);
            }
            return row.get("generation", Long.class);
        }).one().switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    Mono<Void> insertGrant(ResourceGrant grant) {
        return database.sql("""
                        INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                        VALUES (:id, :key, :source, :payload, :version)
                        """).bind("id", grant.id()).bind("key", resourceKey(grant.resource())).bind("source", resourceGrantSourceKey(grant))
                .bind("payload", json.write(grant)).bind("version", grant.version()).fetch().rowsUpdated()
                .filter(updated -> updated == 1).switchIfEmpty(Mono.error(R2dbcResourceAclStore::unavailable)).then()
                .onErrorMap(DuplicateKeyException.class, ignored -> conflict());
    }

    private ResourceGrant grant(ResourceRef ref, String key, Row row) {
        ResourceGrant grant = json.read(row.get("payload", String.class), ResourceGrant.class);
        if (!ref.equals(grant.resource()) || !key.equals(row.get("resource_key", String.class))
                || !grant.id().equals(row.get("id", String.class)) || grant.version() != row.get("version", Long.class)
                || !resourceGrantSourceKey(grant).equals(row.get("source_identity_digest", String.class))) {
            throw unavailable();
        }
        return grant;
    }

    Mono<Void> revokeGrant(ResourceGrant grant) {
        ResourceGrant next = new ResourceGrant(grant.id(), grant.resource(), grant.target(), grant.action(), GrantStateEnum.REVOKED, grant.expiresAt(),
                grant.source(), grant.sourceOperationId(), grant.issuedBy(), grant.createdAt(), Math.incrementExact(grant.version()));
        return database.sql("""
                        UPDATE arte_platform_resource_grant SET payload = :payload, version = :next
                        WHERE resource_key = :key AND id = :id AND version = :expected
                        """).bind("key", resourceKey(grant.resource())).bind("id", grant.id()).bind("payload", json.write(next))
                .bind("next", next.version()).bind("expected", grant.version()).fetch().rowsUpdated()
                .filter(updated -> updated == 1).switchIfEmpty(Mono.error(R2dbcResourceAclStore::conflict)).then();
    }

    Mono<Long> advance(ResourceAccess old, ResourceVisibilityEnum visibility) {
        ResourceAccess next = new ResourceAccess(old.resource(), old.ownership(), visibility, Math.incrementExact(old.aclVersion()));
        return database.sql("""
                        UPDATE arte_platform_resource_access SET payload = :payload, acl_version = :next
                        WHERE resource_key = :key AND acl_version = :expected
                        """).bind("key", resourceKey(old.resource())).bind("payload", json.write(next))
                .bind("next", next.aclVersion()).bind("expected", old.aclVersion()).fetch().rowsUpdated()
                .filter(updated -> updated == 1).switchIfEmpty(Mono.error(R2dbcResourceAclStore::conflict)).thenReturn(next.aclVersion());
    }

    Mono<Void> appendAudit(CommandIdentity identity, String event, String operation, Instant at, String auditId) {
        CommandScope scope = identity.scope();
        DatabaseClient.GenericExecuteSpec audit = database.sql("""
            INSERT INTO arte_platform_audit (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
            VALUES (:id, :actor, :tenant, :workspace, :action, :operation, '', :seconds, :nanos)
            """).bind("id", auditId).bind("actor", identity.actorSubjectId()).bind("action", event).bind("operation", operation)
                .bind("seconds", at.getEpochSecond()).bind("nanos", at.getNano());
        audit = scope.tenantId() == null ? audit.bindNull("tenant", String.class) : audit.bind("tenant", scope.tenantId());
        audit = scope.workspaceId() == null ? audit.bindNull("workspace", String.class) : audit.bind("workspace", scope.workspaceId());
        return audit.then();
    }

    Mono<Void> bumpAuthorizationEpoch(ResourceAccess root, WorkspaceSnapshot snapshot) {
        DatabaseClient.GenericExecuteSpec update;
        if (root.ownership().workspaceId() == null) {
            Tenant tenant = snapshot.tenant().tenant();
            update = database.sql("""
                            UPDATE arte_platform_tenant SET version = version + 1, auth_epoch = auth_epoch + 1, updated_at = :time
                            WHERE id = :tenant AND version = :current
                            """).bind("tenant", tenant.id()).bind("current", tenant.version())
                    .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, tenant.updatedAt())));
        } else {
            Workspace workspace = snapshot.workspace();
            update = database.sql("""
                            UPDATE arte_platform_workspace SET version = version + 1, auth_epoch = auth_epoch + 1, updated_at = :time
                            WHERE tenant_id = :tenant AND id = :workspace AND version = :current
                            """).bind("tenant", workspace.scope().tenantId()).bind("workspace", workspace.scope().workspaceId())
                    .bind("current", workspace.version()).bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, workspace.updatedAt())));
        }
        return update.fetch().rowsUpdated().filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(R2dbcResourceAclStore::conflict)).then();
    }

    private static PlatformException conflict() {
        return error(PlatformErrorCodeEnum.VERSION_CONFLICT);
    }

    private static PlatformException unavailable() {
        return error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-acl");
    }
}
