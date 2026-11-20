package com.arte.app.platform.persistence;

import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceRef;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Objects;

import static com.arte.app.platform.persistence.PlatformJson.resourceGrantSourceKey;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;

/**
 * 在调用方持有治理锁时，核验模型与助手的当前资源 ACL。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:15 ✾
 */
public final class R2dbcResourceAcl {
    private static final int MAX_GRANTS = 10000;

    private final DatabaseClient database;
    private final PlatformJson json;
    private final Clock clock;

    public R2dbcResourceAcl(DatabaseClient database, PlatformJson json, Clock clock) {
        this.database = database;
        this.json = json;
        this.clock = clock;
    }

    public Mono<Boolean> allows(ResourceDescriptor descriptor, WorkspaceSnapshot snapshot, List<Action> actions) {
        var ref = descriptor.resource();
        var scope = snapshot.workspace().scope();
        if (!scope.tenantId().equals(ref.tenantId())
                || descriptor.ownership().workspaceId() != null && !descriptor.ownership().workspaceId().equals(scope.workspaceId())
                || actions.stream().anyMatch(action -> ResourceAclSupport.policy(action, snapshot, false) != AccessReasonEnum.ALLOWED)) {
            return Mono.just(false);
        }
        return currentAccess(descriptor).flatMap(acl -> currentGrants(ref).map(grants -> {
            var now = clock.instant();
            return actions.stream().allMatch(action -> grants.stream().anyMatch(grant -> action.equals(grant.action())
                    && grant.source() != GrantSourceEnum.COLLECTION && ResourceAclSupport.matches(grant, acl, snapshot, now)));
        })).defaultIfEmpty(false);
    }

    public Mono<ResourceAccess> currentAccess(ResourceDescriptor descriptor) {
        var ref = descriptor.resource();
        String key = resourceKey(ref);
        return database.sql("""
                SELECT resource_key, tenant_id, workspace_id, resource_id, resource_type, acl_version, payload
                FROM arte_platform_resource_access WHERE resource_key = :key FOR UPDATE
                """).bind("key", key).map((row, metadata) -> {
            var acl = json.read(row.get("payload", String.class), ResourceAccess.class);
            if (!ref.equals(acl.resource()) || !descriptor.ownership().equals(acl.ownership()) || !key.equals(row.get("resource_key", String.class))
                    || !ref.tenantId().equals(row.get("tenant_id", String.class)) || !ref.resourceId().equals(row.get("resource_id", String.class))
                    || !ref.type().value().equals(row.get("resource_type", String.class))
                    || !Objects.equals(acl.ownership().workspaceId(), row.get("workspace_id", String.class))
                    || acl.aclVersion() != row.get("acl_version", Long.class)) throw unavailable();
            return acl;
        }).one();
    }

    public Mono<List<ResourceGrant>> currentGrants(ResourceRef ref) {
        String key = resourceKey(ref);
        return database.sql("""
                SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                WHERE resource_key = :key ORDER BY id LIMIT :limit FOR UPDATE
                """).bind("key", key).bind("limit", MAX_GRANTS + 1).map((row, metadata) -> grant(ref, key, row))
                .all().collectList().map(grants -> {
            if (grants.size() > MAX_GRANTS) throw unavailable();
            return List.copyOf(grants);
        });
    }

    public Mono<ResourceGrant> currentGrant(ResourceRef ref, String id) {
        String key = resourceKey(ref);
        return database.sql("""
                        SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                        WHERE resource_key = :key AND id = :id FOR UPDATE
                        """).bind("key", key).bind("id", id).map((row, metadata) -> grant(ref, key, row)).one();
    }

    private ResourceGrant grant(ResourceRef ref, String key, Row row) {
        var grant = json.read(row.get("payload", String.class), ResourceGrant.class);
        if (!ref.equals(grant.resource()) || !key.equals(row.get("resource_key", String.class))
                || !grant.id().equals(row.get("id", String.class)) || grant.version() != row.get("version", Long.class)
                || !resourceGrantSourceKey(grant).equals(row.get("source_identity_digest", String.class))) throw unavailable();
        return grant;
    }

    public Mono<Void> revokeGrant(ResourceGrant grant) {
        var next = new ResourceGrant(grant.id(), grant.resource(), grant.target(), grant.action(), GrantStateEnum.REVOKED, grant.expiresAt(),
                grant.source(), grant.sourceOperationId(), grant.issuedBy(), grant.createdAt(), Math.incrementExact(grant.version()));
        return database.sql("""
                        UPDATE arte_platform_resource_grant SET payload = :payload, version = :next
                        WHERE resource_key = :key AND id = :id AND version = :expected
                        """).bind("key", resourceKey(grant.resource())).bind("id", grant.id()).bind("payload", json.write(next))
                .bind("next", next.version()).bind("expected", grant.version()).fetch().rowsUpdated()
                .filter(updated -> updated == 1).switchIfEmpty(Mono.error(R2dbcResourceAcl::conflict)).then();
    }

    public Mono<Long> advance(ResourceAccess old) {
        var next = new ResourceAccess(old.resource(), old.ownership(), old.visibility(), Math.incrementExact(old.aclVersion()));
        return database.sql("""
                        UPDATE arte_platform_resource_access SET payload = :payload, acl_version = :next
                        WHERE resource_key = :key AND acl_version = :expected
                        """).bind("key", resourceKey(old.resource())).bind("payload", json.write(next))
                .bind("next", next.aclVersion()).bind("expected", old.aclVersion()).fetch().rowsUpdated()
                .filter(updated -> updated == 1).switchIfEmpty(Mono.error(R2dbcResourceAcl::conflict)).thenReturn(next.aclVersion());
    }

    private static PlatformException conflict() {
        return new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, "resource-acl");
    }

    private static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "resource-acl");
    }
}
