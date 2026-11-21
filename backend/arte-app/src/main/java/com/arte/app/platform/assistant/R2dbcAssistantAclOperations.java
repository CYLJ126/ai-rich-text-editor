package com.arte.app.platform.assistant;

import com.arte.ainew.pojo.assistant.Assistants.State;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Scope;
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
import java.util.Map;

import static com.arte.core.constant.platform.PlatformActions.ASSISTANT_SHARE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_RESOURCE_GOVERN;

/**
 * 助手通用 ACL 展示检查及工作区治理撤销。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 12:55 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-assistant.enabled", "platform.identity.enabled",
        "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
public final class R2dbcAssistantAclOperations {
    private final DatabaseClient database;
    private final R2dbcRbacIdentityService identities;
    private final PublicTransactionRunner transactions;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcResourceAcl acl;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    public R2dbcAssistantAclOperations(DatabaseClient database, R2dbcRbacIdentityService identities, PublicTransactionRunner transactions,
                                       PlatformJson json, R2dbcCommandReceiptStore receipts, PublicOutboxStore outbox,
                                       PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.identities = identities;
        this.transactions = transactions;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.acl = new R2dbcResourceAcl(database, json, clock);
        this.receipts = receipts;
        this.outbox = outbox;
        this.ids = ids;
        this.clock = clock;
    }

    public Mono<AccessDecision> checkInSnapshot(AccessRequest request, WorkspaceSnapshot snapshot) {
        return descriptor(request.scope().requireWorkspace(), request.resource(), false)
                .flatMap(value -> acl.checkInSnapshot(value, snapshot, request.action(),
                        AssistantAccessAdapter.domainDecision(request.action(), value.domainState())));
    }

    public <T> Mono<T> denyManagement(Authentication auth, Scope scope, ResourceRef ref, Action action) {
        return transactions.required(() -> identities.requireCurrentActor(auth)
                .flatMap(actor -> workspaces.currentSnapshot(actor.actor().principal(), scope))
                .flatMap(snapshot -> currentRoot(scope, ref).then(Mono.defer(() -> {
                    if (ResourceAclSupport.policy(action, snapshot, false) != AccessReasonEnum.ALLOWED)
                        return Mono.error(denied(action, snapshot));
                    return acl.currentGrants(ref).then(Mono.error(denied(action, snapshot)));
                }))));
    }

    private static PlatformException denied(Action action, WorkspaceSnapshot snapshot) {
        var reason = ResourceAclSupport.policy(action, snapshot, false);
        return error(switch (reason) {
            case LIFECYCLE_DENIED -> PlatformErrorCodeEnum.SPACE_READ_ONLY;
            case POLICY_DENIED -> PlatformErrorCodeEnum.POLICY_DENIED;
            default -> PlatformErrorCodeEnum.ACCESS_DENIED;
        });
    }

    public Mono<CommandReceipt<Void>> revoke(Authentication auth, RevokeGrant command) {
        var scope = command.scope();
        var ref = command.resource();
        var meta = command.meta();
        var digest = DefaultCommandExecutor.digest(DefaultResourceAccessService.revokeFields(command));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor -> {
            var principal = actor.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "resource:revoke", meta.operationKey());
            return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> currentRoot(scope, ref).flatMap(root -> {
                        if (DefaultRolePermissions.workspace(WORKSPACE_RESOURCE_GOVERN, snapshot) != AccessReasonEnum.ALLOWED)
                            return Mono.error(denied(ASSISTANT_SHARE, snapshot));
                        return receipts.findCurrent(identity).flatMap(saved -> R2dbcResourceAcl.replayRevocation(saved, digest, meta))
                                .switchIfEmpty(Mono.defer(() -> {
                                    if (root.aclVersion() != command.expectedAclVersion())
                                        return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                                    return acl.currentGrant(ref, command.grantId())
                                            .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                                            .filter(grant -> grant.state() == GrantStateEnum.ACTIVE && grant.version() == command.expectedGrantVersion())
                                            .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                                            .flatMap(grant -> {
                                                var at = PlatformTimes.businessNow(clock);
                                                var operation = ids.nextId();
                                                return acl.revokeGrant(grant).then(Mono.defer(() -> acl.advance(root)))
                                                        .flatMap(version -> acl.publishChange(root, snapshot, identity, "resource:revoked",
                                                                        operation, at, version, ids, outbox,
                                                                        Map.of("resourceType", ref.type().value(), "resourceId", ref.resourceId()))
                                                                .then(Mono.defer(() -> acl.saveApplied(receipts, identity, "resource:void:v1",
                                                                        digest, operation, at, (Void) null, version))));
                                            });
                                }));
                    }));
        }));
    }

    private Mono<ResourceAccess> currentRoot(Scope scope, ResourceRef ref) {
        return descriptor(scope, ref, true).flatMap(acl::currentAccess)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private Mono<ResourceDescriptor> descriptor(Scope scope, ResourceRef ref, boolean lock) {
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        return database.sql("""
                SELECT state, version, created_by FROM arte_ai_assistant_resource
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND assistant_id = :assistant
                """ + (lock ? " FOR UPDATE" : ""))
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("assistant", ref.resourceId())
                .map((row, metadata) -> new ResourceDescriptor(ref, ownership, State.fromCode(row.get("state", Integer.class)).name(),
                        row.get("version", Long.class), row.get("created_by", String.class))).one()
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-acl");
    }
}
