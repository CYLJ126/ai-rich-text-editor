package com.arte.app.platform.ai;

import com.arte.ainew.pojo.model.ModelResource;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceAccessViews.AccessView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantView;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.function.BiFunction;

import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.RESOURCE_ACCESS_MANAGE;

/**
 * 在当前主体治理门控内读取模型的 ACL 和管理分页。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 15:03 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "platform.identity.enabled", "platform.persistence.enabled", "platform.workspace.enabled"},
        havingValue = "true")
public final class R2dbcModelAclQueries {
    private final DatabaseClient database;
    private final PlatformJson json;
    private final Clock clock;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcResourceAcl acl;

    public R2dbcModelAclQueries(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.json = json;
        this.clock = clock;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.acl = new R2dbcResourceAcl(database, json, clock);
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
                workspaces.currentSnapshot(current.actor().principal(), scope).flatMap(snapshot -> currentModel(database, json, ref)
                        .filter(model -> scope.tenantId().equals(model.ownership().tenantId())
                                && (model.ownership().workspaceId() == null || model.ownership().workspaceId().equals(scope.workspaceId())))
                        .flatMap(model -> acl.currentAccess(model.descriptor()))
                        .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                        .flatMap(root -> {
                            var decision = ResourceAclSupport.policy(RESOURCE_ACCESS_MANAGE, snapshot, false);
                            if (decision != AccessReasonEnum.ALLOWED) {
                                return Mono.error(error(decision == AccessReasonEnum.LIFECYCLE_DENIED
                                        ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED));
                            }
                            return acl.currentGrants(ref).map(grants -> {
                                var now = clock.instant();
                                boolean allowed = grants.stream().anyMatch(grant -> RESOURCE_ACCESS_MANAGE.equals(grant.action())
                                        && grant.source() != GrantSourceEnum.COLLECTION && ResourceAclSupport.matches(grant, root, snapshot, now));
                                if (!allowed) throw error(PlatformErrorCodeEnum.ACCESS_DENIED);
                                return result.apply(root, grants);
                            });
                        }))));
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
