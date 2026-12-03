package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.application.workspace.WorkspaceViewMapper;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceIdentity;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceView;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/** Enriches already authorized workspace views in the caller's transaction. */
final class WorkspacePersonalLabels {
    private final R2dbcRbacIdentityService identities;
    private final WorkspaceDefaultScopeStore defaultScopes;

    WorkspacePersonalLabels(R2dbcRbacIdentityService identities, WorkspaceDefaultScopeStore defaultScopes) {
        this.identities = identities;
        this.defaultScopes = defaultScopes;
    }

    Mono<List<WorkspaceView>> views(List<WorkspaceSnapshot> snapshots) {
        var hosts = snapshots.stream().map(snapshot -> snapshot.tenant().tenant())
                .filter(tenant -> tenant.type() == TenantTypeEnum.PERSONAL)
                .map(tenant -> tenant.personalSubjectId()).distinct().toList();
        if (hosts.isEmpty()) {
            return Mono.just(snapshots.stream().map(WorkspaceViewMapper::workspace).toList());
        }
        return defaultScopes.findDefaultScopes(hosts).flatMap(defaults ->
                Flux.fromIterable(hosts).concatMap(host -> identities.displayName(host).map(name -> Map.entry(host, name)))
                        .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                        .map(names -> snapshots.stream().map(snapshot -> view(snapshot, defaults, names)).toList()));
    }

    private static WorkspaceView view(WorkspaceSnapshot snapshot, Map<String, Scope> defaults, Map<String, String> names) {
        WorkspaceView view = WorkspaceViewMapper.workspace(snapshot);
        WorkspaceIdentity identity = view.identity();
        if (identity.tenantType() != TenantTypeEnum.PERSONAL) return view;
        String host = snapshot.tenant().tenant().personalSubjectId();
        Scope defaultScope = defaults.get(host);
        var labeled = new WorkspaceIdentity(identity.tenantName(), identity.tenantType(), identity.hostedByMe(),
                identity.createdByMe(), names.get(host), defaultScope == null ? null : defaultScope.equals(view.scope()));
        return new WorkspaceView(view.scope(), view.name(), view.description(), view.state(), view.currentRole(), view.version(), labeled);
    }
}
