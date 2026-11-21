package com.arte.app.platform.persistence;

import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.platform.AuthorizationVersions;
import com.arte.core.pojo.access.GrantRecipient;
import com.arte.core.pojo.access.GrantTarget;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceAccessViews.GrantResult;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import io.r2dbc.spi.Row;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.arte.app.platform.persistence.PlatformJson.resourceGrantSourceKey;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;

/**
 * 在调用方快照或治理事务内读写资源 ACL 及其变更记录。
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

    public Mono<AccessDecision> checkInSnapshot(ResourceDescriptor descriptor, WorkspaceSnapshot snapshot, Action action,
                                                AccessReasonEnum domain) {
        return check(descriptor, snapshot, action, domain, false);
    }

    public Mono<AccessDecision> check(ResourceDescriptor descriptor, WorkspaceSnapshot snapshot, Action action,
                                      AccessReasonEnum domain, boolean lock) {
        return access(descriptor, lock).switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "resource-acl")))
                .flatMap(root -> {
                    var policy = ResourceAclSupport.policy(action, snapshot, false);
                    if (policy != AccessReasonEnum.ALLOWED) return Mono.just(decision(snapshot, descriptor, root, policy, clock.instant()));
                    return grants(descriptor.resource(), lock).map(grants -> {
                        var now = clock.instant();
                        boolean allowed = grants.stream().anyMatch(grant -> action.equals(grant.action())
                                && grant.source() != GrantSourceEnum.COLLECTION && ResourceAclSupport.matches(grant, root, snapshot, now));
                        return decision(snapshot, descriptor, root, allowed ? domain : AccessReasonEnum.ACTION_NOT_GRANTED, now);
                    });
                });
    }

    public static AccessDecision decision(WorkspaceSnapshot snapshot, ResourceDescriptor descriptor, ResourceAccess root,
                                          AccessReasonEnum reason, Instant now) {
        boolean allowed = reason == AccessReasonEnum.ALLOWED;
        var previous = snapshot.verified().versions();
        var versions = allowed ? new AuthorizationVersions(previous.tenantEpoch(), previous.workspaceEpoch(),
                previous.tenantMembershipGeneration(), previous.tenantMembershipVersion(), previous.workspaceMembershipGeneration(),
                previous.workspaceMembershipVersion(), root.aclVersion(), descriptor.version()) : null;
        return new AccessDecision(allowed, reason, versions, now);
    }

    public Mono<ResourceAccess> currentAccess(ResourceDescriptor descriptor) {
        return access(descriptor, true);
    }

    public Mono<ResourceAccess> access(ResourceDescriptor descriptor, boolean lock) {
        var ref = descriptor.resource();
        String key = resourceKey(ref);
        return database.sql("""
                SELECT resource_key, tenant_id, workspace_id, resource_id, resource_type, acl_version, payload
                FROM arte_platform_resource_access WHERE resource_key = :key
                """ + (lock ? " FOR UPDATE" : "")).bind("key", key).map((row, metadata) -> {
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
        return grants(ref, true);
    }

    public Mono<List<ResourceGrant>> grants(ResourceRef ref, boolean lock) {
        String key = resourceKey(ref);
        return database.sql("""
                SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                WHERE resource_key = :key ORDER BY id LIMIT :limit
                """ + (lock ? " FOR UPDATE" : "")).bind("key", key).bind("limit", MAX_GRANTS + 1).map((row, metadata) -> grant(ref, key, row))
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

    public Mono<GrantTarget> resolveRecipient(WorkspaceSnapshot snapshot, boolean tenantOwned, GrantRecipient recipient,
                                               Map<String, Principal> principals, Instant expiry) {
        var scope = snapshot.workspace().scope();
        Mono<GrantTarget> resolved = switch (recipient) {
            case GrantRecipient.Subject subject -> {
                var principal = principals.get(subject.subjectId());
                if (principal == null) yield Mono.error(error(PlatformErrorCodeEnum.NOT_FOUND));
                if (principal.status() != PrincipalStatusEnum.ACTIVE) yield Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                yield grantGeneration(scope, subject.subjectId(), tenantOwned).map(generation -> new GrantTarget.Subject(subject.subjectId(),
                        new CommandScope(scope.tenantId(), tenantOwned ? null : scope.workspaceId()), generation));
            }
            case GrantRecipient.SpaceRole role -> scope.equals(role.scope()) ? Mono.just(new GrantTarget.SpaceRole(scope, role.role()))
                    : Mono.error(error(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
            case GrantRecipient.Space space -> scope.equals(space.scope()) ? Mono.just(new GrantTarget.Space(scope))
                    : Mono.error(error(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
        };
        return resolved.flatMap(target -> {
            if (!snapshot.policy().rules().shareTargetKinds().contains(target.kind())
                    || !snapshot.tenant().policy().rules().shareTargetKinds().contains(target.kind())) {
                return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
            }
            if (expiry != null && !expiry.isAfter(clock.instant())) return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
            return Mono.just(target);
        });
    }

    private Mono<Long> grantGeneration(Scope scope, String subject, boolean tenantOwned) {
        var tenant = activeGeneration(database.sql("""
                        SELECT state, generation FROM arte_platform_tenant_member
                        WHERE tenant_id = :tenant AND subject_id = :subject FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("subject", subject));
        if (tenantOwned) return tenant;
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

    public Mono<Void> insertGrant(ResourceGrant grant) {
        return database.sql("""
                        INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                        VALUES (:id, :key, :source, :payload, :version)
                        """).bind("id", grant.id()).bind("key", resourceKey(grant.resource())).bind("source", resourceGrantSourceKey(grant))
                .bind("payload", json.write(grant)).bind("version", grant.version()).fetch().rowsUpdated()
                .filter(updated -> updated == 1).switchIfEmpty(Mono.error(R2dbcResourceAcl::unavailable)).then()
                .onErrorMap(DuplicateKeyException.class, ignored -> conflict());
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
        return advance(old, old.visibility());
    }

    public Mono<Long> advance(ResourceAccess old, ResourceVisibilityEnum visibility) {
        var next = new ResourceAccess(old.resource(), old.ownership(), visibility, Math.incrementExact(old.aclVersion()));
        return database.sql("""
                        UPDATE arte_platform_resource_access SET payload = :payload, acl_version = :next
                        WHERE resource_key = :key AND acl_version = :expected
                        """).bind("key", resourceKey(old.resource())).bind("payload", json.write(next))
                .bind("next", next.aclVersion()).bind("expected", old.aclVersion()).fetch().rowsUpdated()
                .filter(updated -> updated == 1).switchIfEmpty(Mono.error(R2dbcResourceAcl::conflict)).thenReturn(next.aclVersion());
    }

    public Mono<Void> publishChange(ResourceAccess root, WorkspaceSnapshot snapshot, CommandIdentity identity, String event,
                                    String operation, Instant at, long version, PlatformIdGenerator ids, PublicOutboxStore outbox) {
        var resource = root.resource();
        return publishChange(root, snapshot, identity, event, operation, at, version, ids, outbox,
                Map.of("resourceType", resource.type().value(), "resourceId", resource.resourceId(), "operationId", operation));
    }

    public Mono<Void> publishChange(ResourceAccess root, WorkspaceSnapshot snapshot, CommandIdentity identity, String event,
                                    String operation, Instant at, long version, PlatformIdGenerator ids, PublicOutboxStore outbox,
                                    Map<String, String> attributes) {
        return bumpAuthorizationEpoch(root, snapshot).then(appendChange(identity, event, operation, at, version, ids, outbox, attributes));
    }

    public Mono<Void> appendChange(CommandIdentity identity, String event, String operation, Instant at, long version,
                                   PlatformIdGenerator ids, PublicOutboxStore outbox, Map<String, String> attributes) {
        var scope = identity.scope();
        return Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), scope, event, 1, version, at, attributes)))
                .then(Mono.defer(() -> {
                    var audit = database.sql("""
                        INSERT INTO arte_platform_audit (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                        VALUES (:id, :actor, :tenant, :workspace, :action, :operation, '', :seconds, :nanos)
                        """).bind("id", ids.nextId()).bind("actor", identity.actorSubjectId()).bind("action", event).bind("operation", operation)
                            .bind("seconds", at.getEpochSecond()).bind("nanos", at.getNano());
                    audit = scope.tenantId() == null ? audit.bindNull("tenant", String.class) : audit.bind("tenant", scope.tenantId());
                    audit = scope.workspaceId() == null ? audit.bindNull("workspace", String.class) : audit.bind("workspace", scope.workspaceId());
                    return audit.then();
                }));
    }

    private Mono<Void> bumpAuthorizationEpoch(ResourceAccess root, WorkspaceSnapshot snapshot) {
        DatabaseClient.GenericExecuteSpec update;
        if (root.ownership().workspaceId() == null) {
            var tenant = snapshot.tenant().tenant();
            update = database.sql("""
                            UPDATE arte_platform_tenant SET version = version + 1, auth_epoch = auth_epoch + 1, updated_at = :time
                            WHERE id = :tenant AND version = :current
                            """).bind("tenant", tenant.id()).bind("current", tenant.version())
                    .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, tenant.updatedAt())));
        } else {
            var workspace = snapshot.workspace();
            update = database.sql("""
                            UPDATE arte_platform_workspace SET version = version + 1, auth_epoch = auth_epoch + 1, updated_at = :time
                            WHERE tenant_id = :tenant AND id = :workspace AND version = :current
                            """).bind("tenant", workspace.scope().tenantId()).bind("workspace", workspace.scope().workspaceId())
                    .bind("current", workspace.version()).bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, workspace.updatedAt())));
        }
        return update.fetch().rowsUpdated().filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(R2dbcResourceAcl::conflict)).then();
    }

    public <T> Mono<CommandReceipt<T>> saveApplied(R2dbcCommandReceiptStore receipts, CommandIdentity identity, String schema, String digest,
                                                   String operation, Instant at, T result, long version) {
        var saved = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED, result, version,
                at, PlatformTimes.notBefore(clock, at));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, schema, saved, 0)).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(R2dbcResourceAcl::conflict)).thenReturn(saved);
    }

    public static Mono<CommandReceipt<GrantResult>> replayGrant(StoredCommandReceipt stored, ResourceRef ref, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!"resource:grant:v1".equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof GrantResult value) || receipt.resultVersion() != value.aclVersion()
                || value.grants().stream().anyMatch(grant -> !ref.equals(grant.resource()))) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, value,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    public static Mono<CommandReceipt<Void>> replayRevocation(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!"resource:void:v1".equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || receipt.value() != null) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, null,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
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
