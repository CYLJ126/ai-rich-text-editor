package com.arte.app.platform.ai;

import com.arte.ainew.pojo.model.ModelResource;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant;
import com.arte.core.pojo.access.ResourceAccessViews.AccessView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantView;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.MODEL_SHARE;
import static com.arte.core.constant.platform.PlatformActions.RESOURCE_ACCESS_MANAGE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_RESOURCE_GOVERN;

/**
 * 在当前主体治理门控内读取和变更模型 ACL。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 15:03 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "platform.identity.enabled", "platform.persistence.enabled", "platform.workspace.enabled"},
        havingValue = "true")
public final class R2dbcModelAclOperations {
    private final DatabaseClient database;
    private final PlatformJson json;
    private final Clock clock;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcResourceAcl acl;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;

    public R2dbcModelAclOperations(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                   PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock, R2dbcCommandReceiptStore receipts,
                                   PublicOutboxStore outbox, PlatformIdGenerator ids) {
        this.database = database;
        this.json = json;
        this.clock = clock;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.acl = new R2dbcResourceAcl(database, json, clock);
        this.receipts = receipts;
        this.outbox = outbox;
        this.ids = ids;
    }

    public Mono<AccessView> get(Authentication authentication, Scope scope, ResourceRef ref) {
        return withManagedAcl(authentication, scope, ref, (root, grants) -> DefaultResourceAccessService.view(root));
    }

    public Mono<PageResult<GrantView>> list(Authentication authentication, Scope scope, ResourceRef ref, PageQuery query) {
        return withManagedAcl(authentication, scope, ref, (root, grants) -> {
            long offset = Math.multiplyExact(query.current() - 1, query.size());
            var page = grants.stream().skip(offset).limit(query.size()).map(DefaultResourceAccessService::view).toList();
            return new PageResult<>(query.current(), query.size(), grants.size(), page);
        });
    }

    private <T> Mono<T> withManagedAcl(Authentication authentication, Scope scope, ResourceRef ref,
                                       BiFunction<ResourceAccess, List<ResourceGrant>, T> result) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current ->
                workspaces.currentSnapshot(current.actor().principal(), scope).flatMap(snapshot -> currentAccess(scope, ref)
                        .flatMap(root -> {
                            var decision = ResourceAclSupport.policy(RESOURCE_ACCESS_MANAGE, snapshot, false);
                            if (decision != AccessReasonEnum.ALLOWED) {
                                return Mono.error(error(decision == AccessReasonEnum.LIFECYCLE_DENIED
                                        ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED));
                            }
                            return acl.currentGrants(ref).map(grants -> {
                                if (!allowed(root, snapshot, grants, RESOURCE_ACCESS_MANAGE)) throw error(PlatformErrorCodeEnum.ACCESS_DENIED);
                                return result.apply(root, grants);
                            });
                        }))));
    }

    private Mono<ResourceAccess> currentAccess(Scope scope, ResourceRef ref) {
        return currentModel(database, json, ref).filter(model -> scope.tenantId().equals(model.ownership().tenantId())
                        && (model.ownership().workspaceId() == null || model.ownership().workspaceId().equals(scope.workspaceId())))
                .flatMap(model -> acl.currentAccess(model.descriptor()))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private boolean allowed(ResourceAccess root, WorkspaceSnapshot snapshot, List<ResourceGrant> grants, Action action) {
        var now = clock.instant();
        return grants.stream().anyMatch(grant -> action.equals(grant.action()) && grant.source() != GrantSourceEnum.COLLECTION
                && ResourceAclSupport.matches(grant, root, snapshot, now));
    }

    public Mono<CommandReceipt<Void>> revoke(Authentication authentication, RevokeGrant command) {
        var scope = command.scope();
        var meta = command.meta();
        var ref = command.resource();
        String digest = DefaultCommandExecutor.digest(DefaultResourceAccessService.revokeFields(command));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "resource:revoke", meta.operationKey());
            return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> currentAccess(scope, ref).flatMap(root ->
                    requireRevocation(root, snapshot, command).then(receipts.findCurrent(identity))
                            .flatMap(saved -> replayRevocation(saved, digest, meta))
                            .switchIfEmpty(Mono.defer(() -> applyRevocation(root, snapshot, command, identity, digest)))));
        }));
    }

    private Mono<Void> requireRevocation(ResourceAccess root, WorkspaceSnapshot snapshot, RevokeGrant command) {
        var managerPolicy = ResourceAclSupport.policy(RESOURCE_ACCESS_MANAGE, snapshot, false);
        var manager = managerPolicy == AccessReasonEnum.ALLOWED
                ? acl.currentGrants(root.resource()).map(grants -> allowed(root, snapshot, grants, RESOURCE_ACCESS_MANAGE)) : Mono.just(false);
        return manager.flatMap(manages -> {
            if (manages || root.ownership().workspaceId() != null
                    && DefaultRolePermissions.workspace(WORKSPACE_RESOURCE_GOVERN, snapshot) == AccessReasonEnum.ALLOWED) {
                return Mono.empty();
            }
            var sharePolicy = ResourceAclSupport.policy(MODEL_SHARE, snapshot, false);
            if (sharePolicy == AccessReasonEnum.LIFECYCLE_DENIED) return Mono.error(error(PlatformErrorCodeEnum.SPACE_READ_ONLY));
            return acl.currentGrants(root.resource()).filter(grants -> allowed(root, snapshot, grants, MODEL_SHARE))
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)))
                    .then(acl.currentGrant(root.resource(), command.grantId()))
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                    .filter(grant -> grant.source() == GrantSourceEnum.SHARE && grant.issuedBy().equals(snapshot.verified().principal().subjectId())
                            && !grant.sourceOperationId().startsWith(ResourceAclSupport.VISIBILITY_SOURCE))
                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED))).then();
        });
    }

    private Mono<CommandReceipt<Void>> applyRevocation(ResourceAccess root, WorkspaceSnapshot snapshot, RevokeGrant command,
                                                       CommandIdentity identity, String digest) {
        if (root.aclVersion() != command.expectedAclVersion()) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        var at = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return acl.currentGrant(root.resource(), command.grantId()).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                .filter(grant -> grant.state() == GrantStateEnum.ACTIVE && grant.version() == command.expectedGrantVersion())
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT))).flatMap(acl::revokeGrant)
                .then(Mono.defer(() -> acl.advance(root)))
                .flatMap(version -> publishChange(root, snapshot, identity, "resource:revoked", operation, at, version)
                        .then(Mono.defer(() -> saveReceipt(identity, "resource:void:v1", digest, operation, at, null, version))));
    }

    private static Mono<CommandReceipt<Void>> replayRevocation(StoredCommandReceipt stored, String digest, CommandMeta meta) {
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

    private Mono<Void> publishChange(ResourceAccess root, WorkspaceSnapshot snapshot, CommandIdentity identity, String event,
                                     String operation, Instant at, long version) {
        var scope = identity.scope();
        var resource = root.resource();
        return bumpAuthorizationEpoch(root, snapshot).then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), scope,
                        event, 1, version, at, Map.of("resourceType", resource.type().value(), "resourceId", resource.resourceId(), "operationId", operation)))))
                .then(Mono.defer(() -> database.sql("""
                        INSERT INTO arte_platform_audit (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                        VALUES (:id, :actor, :tenant, :workspace, :action, :operation, '', :seconds, :nanos)
                        """).bind("id", ids.nextId()).bind("actor", identity.actorSubjectId()).bind("tenant", scope.tenantId())
                        .bind("workspace", scope.workspaceId()).bind("action", event).bind("operation", operation)
                        .bind("seconds", at.getEpochSecond()).bind("nanos", at.getNano()).then()));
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
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT))).then();
    }

    private <T> Mono<CommandReceipt<T>> saveReceipt(CommandIdentity identity, String schema, String digest, String operation, Instant at,
                                                    T result, long version) {
        var saved = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED, result, version,
                at, PlatformTimes.notBefore(clock, at));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, schema, saved, 0)).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT))).thenReturn(saved);
    }

    static Mono<ModelResource> currentModel(DatabaseClient database, PlatformJson json, ResourceRef ref) {
        String key = resourceKey(ref);
        return database.sql("""
                        SELECT resource_key, tenant_id, resource_id, workspace_id, payload, version
                        FROM arte_ai_model_resource WHERE resource_key = :key FOR UPDATE
                        """).bind("key", key).map((row, metadata) -> {
            var model = json.read(row.get("payload", String.class), ModelResource.class);
            if (!ref.equals(model.resource()) || !key.equals(row.get("resource_key", String.class))
                    || !ref.tenantId().equals(row.get("tenant_id", String.class)) || !ref.resourceId().equals(row.get("resource_id", String.class))
                    || !model.managementScope().workspaceId().equals(row.get("workspace_id", String.class))
                    || model.version() != row.get("version", Long.class)) {
                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }
            return model;
        }).one();
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-acl");
    }
}
