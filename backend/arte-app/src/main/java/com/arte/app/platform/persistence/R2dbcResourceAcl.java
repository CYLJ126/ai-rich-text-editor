package com.arte.app.platform.persistence;

import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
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
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 在调用方快照或治理事务内读写资源 ACL 及其变更记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:15 ✾
 */
public final class R2dbcResourceAcl {
    private final R2dbcResourceAclStore store;
    private final Clock clock;

    public R2dbcResourceAcl(DatabaseClient database, PlatformJson json, Clock clock) {
        this.store = new R2dbcResourceAclStore(database, json, clock);
        this.clock = clock;
    }

    public Mono<Boolean> allows(ResourceDescriptor descriptor, WorkspaceSnapshot snapshot, List<Action> actions) {
        return allowedAccess(descriptor, snapshot, actions).hasElement();
    }

    /** Return the locked ACL root used to grant access, or empty for denied access. */
    public Mono<ResourceAccess> allowedAccess(ResourceDescriptor descriptor, WorkspaceSnapshot snapshot, List<Action> actions) {
        var ref = descriptor.resource();
        var scope = snapshot.workspace().scope();
        if (!scope.tenantId().equals(ref.tenantId())
                || descriptor.ownership().workspaceId() != null && !descriptor.ownership().workspaceId().equals(scope.workspaceId())
                || actions.stream().anyMatch(action -> ResourceAclSupport.policy(action, snapshot, false) != AccessReasonEnum.ALLOWED)) {
            return Mono.empty();
        }
        return currentAccess(descriptor).filterWhen(root -> currentGrants(ref).map(grants -> {
            var now = clock.instant();
            return actions.stream().allMatch(action -> grants.stream().anyMatch(grant -> action.equals(grant.action())
                    && grant.source() != GrantSourceEnum.COLLECTION && ResourceAclSupport.matches(grant, root, snapshot, now)));
        }));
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
        return store.access(descriptor, lock);
    }

    public Mono<List<ResourceGrant>> currentGrants(ResourceRef ref) {
        return grants(ref, true);
    }

    public Mono<List<ResourceGrant>> grants(ResourceRef ref, boolean lock) {
        return store.grants(ref, lock);
    }

    public Mono<ResourceGrant> currentGrant(ResourceRef ref, String id) {
        return store.currentGrant(ref, id);
    }

    public Mono<GrantTarget> resolveRecipient(WorkspaceSnapshot snapshot, boolean tenantOwned, GrantRecipient recipient,
                                               Map<String, Principal> principals, Instant expiry) {
        var scope = snapshot.workspace().scope();
        Mono<GrantTarget> resolved = switch (recipient) {
            case GrantRecipient.Subject subject -> {
                var principal = principals.get(subject.subjectId());
                if (principal == null) yield Mono.error(error(PlatformErrorCodeEnum.NOT_FOUND));
                if (principal.status() != PrincipalStatusEnum.ACTIVE) yield Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                yield store.grantGeneration(scope, subject.subjectId(), tenantOwned).map(generation -> new GrantTarget.Subject(subject.subjectId(),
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

    public Mono<Void> insertGrant(ResourceGrant grant) {
        return store.insertGrant(grant);
    }

    public Mono<Void> revokeGrant(ResourceGrant grant) {
        return store.revokeGrant(grant);
    }

    public Mono<Long> advance(ResourceAccess old) {
        return advance(old, old.visibility());
    }

    public Mono<Long> advance(ResourceAccess old, ResourceVisibilityEnum visibility) {
        return store.advance(old, visibility);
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
        return store.bumpAuthorizationEpoch(root, snapshot).then(appendChange(identity, event, operation, at, version, ids, outbox, attributes));
    }

    public Mono<Void> appendChange(CommandIdentity identity, String event, String operation, Instant at, long version,
                                   PlatformIdGenerator ids, PublicOutboxStore outbox, Map<String, String> attributes) {
        CommandScope scope = identity.scope();
        return Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), scope, event, 1, version, at, attributes)))
                .then(Mono.defer(() -> store.appendAudit(identity, event, operation, at, ids.nextId())));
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

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-acl");
    }
}
