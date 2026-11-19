package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.application.workspace.DefaultWorkspaceLifecycleService.Capabilities;
import com.arte.core.application.workspace.DefaultWorkspaceLifecycleService.Record;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.ClosureBlocker;
import com.arte.core.pojo.workspace.ClosurePreview;
import com.arte.core.pojo.workspace.ClosureView;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * 使用平台写事务内的当前身份和范围读取工作区生命周期能力及关闭进度。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 20:01 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcWorkspaceClosureService {
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcWorkspaceWriteService writes;
    private final R2dbcWorkspaceClosureStore store;
    private final R2dbcWorkspaceRetentionChecks retention;

    public R2dbcWorkspaceClosureService(DatabaseClient database, PublicTransactionRunner transactions,
                                       R2dbcRbacIdentityService identities, R2dbcWorkspaceWriteService writes,
                                       PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock,
                                       R2dbcWorkspaceRetentionChecks retention) {
        this.transactions = transactions;
        this.identities = identities;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.writes = writes;
        this.store = new R2dbcWorkspaceClosureStore(database, json);
        this.retention = retention;
    }

    public Mono<ClosurePreview> preview(Authentication authentication, Scope scope) {
        return currentScope(authentication, scope, current -> {
            if (!current.governor()) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
            if (current.defaultSpace()) return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
            var space = current.workspace();
            if (space.state() != WorkspaceStateEnum.ACTIVE && space.state() != WorkspaceStateEnum.ARCHIVED)
                return Mono.error(error(PlatformErrorCodeEnum.SPACE_CLOSING));
            return retention.inspect(scope).map(inspections -> {
                var blockers = new ArrayList<ClosureBlocker>();
                var counts = new TreeMap<String, Long>();
                retention.domains().forEach(domain -> {
                    var inspection = inspections.get(domain);
                    blockers.addAll(inspection.blockers());
                    inspection.retainedResources().forEach((key, value) -> counts.put(domain + ":" + key, value));
                });
                return new ClosurePreview(scope, blockers, counts, space.version());
            });
        });
    }

    public Mono<Capabilities> capabilities(Authentication authentication, Scope scope) {
        return currentScope(authentication, scope, current -> store.ready().map(installed -> {
            boolean allowed = current.governor() && !current.defaultSpace();
            var state = current.workspace().state();
            boolean active = state == WorkspaceStateEnum.ACTIVE;
            boolean archived = state == WorkspaceStateEnum.ARCHIVED;
            return new Capabilities(allowed && active, allowed && archived, allowed && installed && (active || archived),
                    installed, current.defaultSpace());
        }));
    }

    public Mono<ClosureView> progress(Authentication authentication, Scope scope, String operationId) {
        return currentScope(authentication, scope, current -> {
            if (!current.governor()) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
            return store.lockOperation(scope, operationId).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                    .flatMap(store::view);
        });
    }

    public Mono<PageResult<Record>> list(Authentication authentication, PageQuery query) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> store.ready()
                .flatMap(installed -> installed ? store.listForGovernor(actor.actor().principal().subjectId(), query)
                        : Mono.just(new PageResult<>(query.current(), query.size(), 0, List.of())))));
    }

    private <T> Mono<T> currentScope(Authentication authentication, Scope scope,
                                     Function<R2dbcWorkspaceWriteService.LifecycleContext, Mono<T>> work) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            return access.lock(principal, scope).flatMap(locked -> writes.lifecycleContext(principal, scope, locked)).flatMap(work);
        }));
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "workspace-lifecycle");
    }
}
