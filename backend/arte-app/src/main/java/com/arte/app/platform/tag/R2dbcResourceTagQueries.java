package com.arte.app.platform.tag;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.tag.DefaultResourceTagService;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.tag.ResourceTags;
import com.arte.core.pojo.tag.ResourceTags.Node;
import com.arte.core.pojo.tag.ResourceTags.PathItem;
import com.arte.core.pojo.tag.ResourceTags.State;
import com.arte.core.pojo.tag.ResourceTags.Target;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import java.time.Clock;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_READ;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_TAG_MANAGE;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.*;

/**
 * 在同一响应式事务中核验工作区权限并读取公共标签树与节点路径。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 10:57 ✾
 */
@Component
public final class R2dbcResourceTagQueries {
    private final R2dbcResourceTagTreeStore store;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;

    public R2dbcResourceTagQueries(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                   PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.store = new R2dbcResourceTagTreeStore(database);
        this.transactions = transactions;
        this.identities = identities;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
    }

    public Mono<PageResult<Node>> list(Authentication auth, Scope scope, String parentId, PageQuery page) {
        ResourceTags.optionalTagId(parentId, "parentId");
        return read(auth, scope, false, () -> {
            if (parentId == null) {
                return withPaths(scope, page, store.listActive(scope, null, page));
            }
            return find(scope, parentId).filter(parent -> parent.state() == State.ACTIVE).switchIfEmpty(Mono.error(() -> failure(NOT_FOUND)))
                    .then(withPaths(scope, page, store.listActive(scope, parentId, page)));
        });
    }

    public Mono<PageResult<Node>> search(Authentication auth, Scope scope, String term, boolean includeArchived, PageQuery page) {
        return search(auth, scope, term, includeArchived ? null : State.ACTIVE, false, page);
    }

    public Mono<PageResult<Node>> listArchived(Authentication auth, Scope scope, String term, PageQuery page) {
        return search(auth, scope, term, State.ARCHIVED, true, page);
    }

    private Mono<PageResult<Node>> search(Authentication auth, Scope scope, String term, State state, boolean manage, PageQuery page) {
        String normalized = term == null || term.isBlank() ? "" : DefaultResourceTagService.normalize(term);
        return read(auth, scope, manage, () -> withPaths(scope, page, store.search(scope, normalized, state, page)));
    }

    public Mono<Node> get(Authentication auth, Scope scope, String tagId) {
        ResourceTags.tagId(tagId, "tagId");
        return read(auth, scope, false, () -> getInCurrentTransaction(scope, tagId));
    }

    private <T> Mono<T> read(Authentication auth, Scope scope, boolean manage, Supplier<Mono<T>> query) {
        return authorized(auth, scope, manage, (principal, snapshot) -> query.get());
    }

    public <T> Mono<T> authorized(Authentication auth, Scope scope, boolean manage, BiFunction<Principal, WorkspaceSnapshot, Mono<T>> work) {
        var identity = identities.requireCurrentActor(auth);
        return transactions.required(() -> identity.flatMap(actor -> access.currentSnapshot(actor.actor().principal(), scope).flatMap(snapshot -> {
            var reason = DefaultRolePermissions.workspace(manage ? WORKSPACE_TAG_MANAGE : WORKSPACE_READ, snapshot);
            return switch (reason) {
                case ALLOWED -> work.apply(actor.actor().principal(), snapshot);
                case LIFECYCLE_DENIED -> Mono.error(failure(SPACE_READ_ONLY));
                default -> Mono.error(failure(ACCESS_DENIED));
            };
        })));
    }

    private Mono<PageResult<Node>> withPaths(Scope scope, PageQuery page, Mono<Tuple2<Long, List<Node>>> rows) {
        return rows.flatMap(found -> withPaths(scope, found.getT2())
                .map(records -> new PageResult<>(page.current(), page.size(), found.getT1(), records)));
    }

    Mono<Node> find(Scope scope, String id) {
        return store.find(scope, id);
    }

    public Mono<Node> getInCurrentTransaction(Scope scope, String id) {
        return transactions.requireWritable().then(find(scope, id)).flatMap(row -> withPath(scope, row, new HashMap<>()));
    }

    public Mono<List<Node>> bindingsInCurrentTransaction(Target target) {
        Scope scope = target.scope();
        return transactions.requireWritable().then(store.bindings(target)).flatMap(found -> withPaths(scope, found));
    }

    private Mono<List<Node>> withPaths(Scope scope, List<Node> found) {
        Map<String, Node> ancestors = new HashMap<>();
        found.forEach(row -> ancestors.put(row.id(), row));
        return Flux.fromIterable(found).concatMap(row -> withPath(scope, row, ancestors), 1).collectList();
    }

    Mono<List<Node>> currentChildren(Scope scope, String parent) {
        return store.currentChildren(scope, parent);
    }

    private Mono<Node> withPath(Scope scope, Node row, Map<String, Node> ancestors) {
        var visited = new HashSet<>(Set.of(row.id()));
        return path(scope, row.parentId(), ancestors, visited, new ArrayList<>()).map(path -> new Node(row.id(), row.parentId(),
                row.rank(), row.name(), row.state(), row.version(), row.archivedAt(), row.hasChildren(), path.reversed()));
    }

    private Mono<List<PathItem>> path(Scope scope, String parent, Map<String, Node> ancestors, Set<String> visited, List<PathItem> path) {
        if (parent == null) return Mono.just(path);
        if (!visited.add(parent)) return Mono.error(failure(AUTHORITY_UNAVAILABLE));
        var current = Mono.justOrEmpty(ancestors.get(parent)).switchIfEmpty(find(scope, parent).doOnNext(row -> ancestors.put(parent, row)));
        return current.flatMap(row -> {
            path.add(new PathItem(row.id(), row.name(), row.state()));
            return path(scope, row.parentId(), ancestors, visited, path);
        });
    }

    private static PlatformException failure(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-tags");
    }
}
