package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.application.access.DefaultActionRegistry;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.workspace.WorkspaceAccessSupport.TenantSnapshot;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.platform.AuthorizationVersions;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.access.ActionRegistry;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.BUDGET_ACCOUNT;
import static com.arte.core.constant.platform.PlatformResourceTypes.TENANT;
import static com.arte.core.constant.platform.PlatformResourceTypes.WORKSPACE;

/**
 * 以同一数据库快照作出租户和工作区的展示型授权判断。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 11:23 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcWorkspaceDisplayAccess {
    private static final Set<Action> DEFAULT_SPACE_RESTRICTIONS = Set.of(WORKSPACE_ARCHIVE, WORKSPACE_CLOSE, WORKSPACE_OWNER_TRANSFER);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcCurrentOperations operations;
    private final ActionRegistry actions = DefaultActionRegistry.standard();
    private final Clock clock;

    public R2dbcWorkspaceDisplayAccess(DatabaseClient database, PublicTransactionRunner transactions, PlatformJson json,
                                       R2dbcRbacIdentityService identities, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.operations = new R2dbcCurrentOperations(database);
        this.clock = clock;
    }

    public Mono<AccessDecision> check(Authentication authentication, AccessRequest request) {
        return batchCheck(authentication, List.of(request)).map(List::getFirst);
    }

    public Mono<List<AccessDecision>> batchCheck(Authentication authentication, List<AccessRequest> requests) {
        return batchCheckResources(authentication, requests,
                (request, snapshot) -> Mono.just(decision(AccessReasonEnum.AUTHORITY_UNAVAILABLE, null)));
    }

    public Mono<List<AccessDecision>> batchCheckResources(Authentication authentication, List<AccessRequest> requests,
            BiFunction<AccessRequest, WorkspaceSnapshot, Mono<AccessDecision>> resourceCheck) {
        List<AccessRequest> inputs = List.copyOf(requests);
        if (inputs.size() > 100) return Mono.error(problem(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor)
                .flatMap(current -> {
                    var principal = current.actor().principal();
                    return transactions.readOnly(() -> identities.displayName(principal.subjectId())
                            .switchIfEmpty(Mono.error(() -> problem(PlatformErrorCodeEnum.UNAUTHENTICATED)))
                            .flatMap(name -> evaluate(principal, name, inputs, resourceCheck)));
                })
                .onErrorMap(failure -> !(failure instanceof PlatformException), failure -> {
                    var unavailable = problem(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    unavailable.initCause(failure);
                    return unavailable;
                });
    }

    private Mono<List<AccessDecision>> evaluate(Principal principal, String account, List<AccessRequest> inputs,
            BiFunction<AccessRequest, WorkspaceSnapshot, Mono<AccessDecision>> resourceCheck) {
        List<String> tenantIds = inputs.stream().map(request -> request.scope().tenantId()).distinct().toList();
        Set<Scope> ordinary = workspaceScopes(inputs, false);
        Set<Scope> reconciliation = workspaceScopes(inputs, true);
        return access.displayTenants(principal, tenantIds)
                .zipWhen(tenants -> mayUpdateTenant(account, inputs, tenants))
                .flatMap(tenantFacts -> access.displayWorkspaces(principal, ordinary, false)
                        .zipWhen(workspaces -> defaultScopes(inputs, workspaces))
                        .zipWhen(workspaceFacts -> access.displayWorkspaces(principal, reconciliation, true))
                        .flatMap(spaceFacts -> Flux.fromIterable(inputs).concatMap(request -> {
                            var workspaces = reconciliation(request) ? spaceFacts.getT2() : spaceFacts.getT1().getT1();
                            return decide(request, tenantFacts.getT1(), workspaces, spaceFacts.getT1().getT2(), tenantFacts.getT2(), resourceCheck);
                        }).collectList()));
    }

    private static Set<Scope> workspaceScopes(List<AccessRequest> inputs, boolean reconciliation) {
        return inputs.stream().filter(request -> !tenantRoot(request) && request.scope().workspaceId() != null
                        && reconciliation(request) == reconciliation)
                .map(request -> request.scope().requireWorkspace()).collect(Collectors.toSet());
    }

    private static boolean tenantRoot(AccessRequest request) {
        return TENANT.equals(request.resource().type()) && request.resource().resourceId().equals(request.scope().tenantId());
    }

    private static boolean workspaceRoot(AccessRequest request) {
        return WORKSPACE.equals(request.resource().type()) && request.resource().resourceId().equals(request.scope().workspaceId());
    }

    private static boolean reconciliation(AccessRequest request) {
        return workspaceRoot(request) && WORKSPACE_RECONCILE.equals(request.action())
                || BUDGET_ACCOUNT.equals(request.resource().type()) && BUDGET_ACCOUNT_RECONCILE.equals(request.action());
    }

    private Mono<Map<String, Scope>> defaultScopes(List<AccessRequest> inputs, Map<Scope, Mono<WorkspaceSnapshot>> workspaces) {
        return Flux.fromIterable(inputs)
                .filter(request -> request.scope().workspaceId() != null && DEFAULT_SPACE_RESTRICTIONS.contains(request.action()))
                .map(request -> request.scope().requireWorkspace()).distinct()
                .concatMap(scope -> workspaces.getOrDefault(scope, Mono.empty()).onErrorResume(failure -> Mono.empty()))
                .map(snapshot -> snapshot.tenant().tenant())
                .filter(tenant -> tenant.type() == TenantTypeEnum.PERSONAL)
                .map(tenant -> tenant.personalSubjectId()).distinct().collectList()
                .flatMap(owners -> {
                    if (owners.isEmpty()) return Mono.just(Map.of());
                    return database.sql("""
                                    SELECT subject_id, default_tenant_id, default_workspace_id
                                    FROM arte_platform_workspace_preference WHERE subject_id IN (:owners)
                                    """).bind("owners", owners)
                            .map((row, metadata) -> Map.entry(row.get("subject_id", String.class),
                                    new Scope(row.get("default_tenant_id", String.class), row.get("default_workspace_id", String.class))))
                            .all().collectMap(Map.Entry::getKey, Map.Entry::getValue);
                });
    }

    private Mono<Boolean> mayUpdateTenant(String account, List<AccessRequest> inputs, Map<String, Mono<TenantSnapshot>> tenants) {
        return Flux.fromIterable(inputs)
                .filter(request -> tenantRoot(request) && request.action().equals(TENANT_UPDATE))
                .map(request -> request.scope().tenantId()).distinct()
                .concatMap(tenant -> tenants.getOrDefault(tenant, Mono.empty()).onErrorResume(failure -> Mono.empty()))
                .any(snapshot -> DefaultRolePermissions.tenant(TENANT_POLICY_WRITE, snapshot) == AccessReasonEnum.ALLOWED)
                .flatMap(eligible -> eligible ? operations.permittedInSnapshot(account, PlatformWorkspaceConfiguration.UPDATE_TENANT_PERMISSION)
                        : Mono.just(false));
    }

    private Mono<AccessDecision> decide(AccessRequest request, Map<String, Mono<TenantSnapshot>> tenants,
                                        Map<Scope, Mono<WorkspaceSnapshot>> workspaces, Map<String, Scope> defaults, boolean mayUpdate,
                                        BiFunction<AccessRequest, WorkspaceSnapshot, Mono<AccessDecision>> resourceCheck) {
        var tenant = tenants.getOrDefault(request.scope().tenantId(), Mono.error(() -> problem(PlatformErrorCodeEnum.NOT_FOUND)));
        var decision = Mono.defer(() -> {
            if (tenantRoot(request)) return tenant.map(snapshot -> tenantDecision(request, snapshot, mayUpdate));
            boolean workspaceRoot = workspaceRoot(request);
            if (!workspaceRoot) {
                var invalid = invalidAction(request);
                if (invalid != null) return Mono.just(decision(invalid, null));
            }
            var workspace = tenant.then(workspaces.getOrDefault(request.scope().requireWorkspace(),
                    Mono.error(() -> problem(PlatformErrorCodeEnum.NOT_FOUND))));
            return workspaceRoot ? workspace.map(snapshot -> workspaceDecision(request, snapshot, defaults))
                    : workspace.flatMap(snapshot -> resourceCheck.apply(request, snapshot));
        });
        return decision.onErrorResume(failure -> Mono.just(decision(failureReason(failure), null)));
    }

    private AccessDecision tenantDecision(AccessRequest request, TenantSnapshot snapshot, boolean mayUpdate) {
        AccessReasonEnum invalid = invalidAction(request);
        if (invalid != null) return decision(invalid, null);
        AccessReasonEnum reason = DefaultRolePermissions.tenant(request.action(), snapshot);
        if (request.action().equals(TENANT_UPDATE)) {
            reason = mayUpdate && DefaultRolePermissions.tenant(TENANT_POLICY_WRITE, snapshot) == AccessReasonEnum.ALLOWED
                    ? AccessReasonEnum.ALLOWED : AccessReasonEnum.ACTION_NOT_GRANTED;
        }
        return decision(reason, new AuthorizationVersions(snapshot.tenant().authEpoch(), null,
                snapshot.member().generation(), snapshot.member().version(), null, null, null, snapshot.tenant().version()));
    }

    private AccessDecision workspaceDecision(AccessRequest request, WorkspaceSnapshot snapshot, Map<String, Scope> defaults) {
        AccessReasonEnum invalid = invalidAction(request);
        if (invalid != null) return decision(invalid, null);
        var tenant = snapshot.tenant().tenant();
        if (DEFAULT_SPACE_RESTRICTIONS.contains(request.action()) && tenant.type() == TenantTypeEnum.PERSONAL) {
            Scope defaultScope = defaults.get(tenant.personalSubjectId());
            if (defaultScope == null || !defaultScope.tenantId().equals(tenant.id())) {
                return decision(AccessReasonEnum.AUTHORITY_UNAVAILABLE, null);
            }
            if (defaultScope.equals(snapshot.workspace().scope())) return decision(AccessReasonEnum.POLICY_DENIED, null);
        }
        return decision(DefaultRolePermissions.workspace(request.action(), snapshot), snapshot.verified().versions());
    }

    private AccessReasonEnum invalidAction(AccessRequest request) {
        var definition = actions.find(request.action());
        if (definition.isEmpty()) return AccessReasonEnum.UNKNOWN_ACTION;
        return definition.get().resourceTypes().contains(request.resource().type()) ? null : AccessReasonEnum.ACTION_NOT_GRANTED;
    }

    private AccessDecision decision(AccessReasonEnum reason, AuthorizationVersions versions) {
        boolean allowed = reason == AccessReasonEnum.ALLOWED;
        return new AccessDecision(allowed, reason, allowed ? versions : null, clock.instant());
    }

    private static AccessReasonEnum failureReason(Throwable cause) {
        if (!(cause instanceof PlatformException failure)) return AccessReasonEnum.AUTHORITY_UNAVAILABLE;
        return switch (failure.getCode()) {
            case UNAUTHENTICATED, ACCESS_DENIED -> AccessReasonEnum.SUBJECT_INACTIVE;
            case TENANT_INACTIVE -> AccessReasonEnum.TENANT_INACTIVE;
            case NOT_FOUND -> AccessReasonEnum.NOT_FOUND;
            case SPACE_CLOSING, SPACE_READ_ONLY -> AccessReasonEnum.LIFECYCLE_DENIED;
            default -> AccessReasonEnum.AUTHORITY_UNAVAILABLE;
        };
    }

    private static PlatformException problem(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "workspace-access");
    }
}
