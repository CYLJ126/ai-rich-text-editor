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
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_READ;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_TAG_MANAGE;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.ACCESS_DENIED;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.NOT_FOUND;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.SPACE_READ_ONLY;

/**
 * 在同一响应式事务中核验工作区权限并读取公共标签树与节点路径。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 10:57 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform", name = {"identity.enabled", "persistence.enabled", "workspace.enabled"}, havingValue = "true")
public final class R2dbcResourceTagQueries {
    private static final String SCOPE = " t.tenant_id = :tenant AND t.workspace_id = :workspace";
    private static final String SELECT = """
            SELECT t.id, t.parent_id, t.sort_rank, t.name, t.state, t.version, t.archived_at,
                EXISTS (SELECT 1 FROM arte_platform_tag child WHERE child.tenant_id = t.tenant_id AND child.workspace_id = t.workspace_id
                    AND child.parent_id = t.id AND child.state = 'ACTIVE') AS has_children
            FROM arte_platform_tag t WHERE
            """;

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;

    public R2dbcResourceTagQueries(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                   PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
    }

    public Mono<PageResult<Node>> list(Authentication auth, Scope scope, String parentId, PageQuery page) {
        ResourceTags.optionalTagId(parentId, "parentId");
        return read(auth, scope, false, () -> {
            if (parentId == null) return page(scope, " AND t.state = 'ACTIVE' AND t.parent_id IS NULL", Map.of(), "t.sort_rank, t.id", page);
            return find(scope, parentId).filter(parent -> parent.state() == State.ACTIVE).switchIfEmpty(Mono.error(() -> failure(NOT_FOUND)))
                    .then(page(scope, " AND t.state = 'ACTIVE' AND t.parent_id = :parent", Map.of("parent", parentId), "t.sort_rank, t.id", page));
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
        var conditions = new StringBuilder();
        Map<String, String> bindings = new HashMap<>();
        if (state != null) {
            conditions.append(" AND t.state = :state");
            bindings.put("state", state.name());
        }
        if (!normalized.isEmpty()) {
            conditions.append(" AND t.normalized_name LIKE :term ESCAPE '!'");
            bindings.put("term", "%" + normalized.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
        }
        String order = state == State.ARCHIVED ? "t.archived_at DESC, t.id" : "t.normalized_name, t.id";
        return read(auth, scope, manage, () -> page(scope, conditions.toString(), bindings, order, page));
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

    private Mono<PageResult<Node>> page(Scope scope, String condition, Map<String, String> bindings, String order, PageQuery page) {
        var count = scope(scope, "SELECT COUNT(*) FROM arte_platform_tag t WHERE" + SCOPE + condition + " FOR SHARE").bindValues(bindings);
        var rows = scope(scope, SELECT + SCOPE + condition + " ORDER BY " + order + " LIMIT :limit OFFSET :offset FOR SHARE")
                .bindValues(bindings).bind("limit", page.size()).bind("offset", (page.current() - 1) * page.size());
        return count.mapValue(Long.class).one().flatMap(total -> rows.map((row, metadata) -> node(row)).all().collectList()
                .flatMap(found -> withPaths(scope, found)).map(records -> new PageResult<>(page.current(), page.size(), total, records)));
    }

    Mono<Node> find(Scope scope, String id) {
        return scope(scope, SELECT + SCOPE + " AND t.id = :id FOR SHARE").bind("id", id).map((row, metadata) -> node(row))
                .one().switchIfEmpty(Mono.error(() -> failure(NOT_FOUND)));
    }

    public Mono<Node> getInCurrentTransaction(Scope scope, String id) {
        return transactions.requireWritable().then(find(scope, id)).flatMap(row -> withPath(scope, row, new HashMap<>()));
    }

    public Mono<List<Node>> bindingsInCurrentTransaction(Target target) {
        var scope = target.scope();
        var rows = scope(scope, SELECT + SCOPE + """
                     AND EXISTS (SELECT 1 FROM arte_platform_resource_tag b WHERE b.tenant_id = t.tenant_id AND b.workspace_id = t.workspace_id
                                 AND b.tag_id = t.id AND b.resource_type = :type AND b.resource_id = :resource)
                    ORDER BY t.sort_rank, t.id FOR SHARE
                    """).bind("type", target.resource().type().value()).bind("resource", target.resource().resourceId())
                .map((row, metadata) -> node(row)).all().collectList();
        return transactions.requireWritable().then(rows).flatMap(found -> withPaths(scope, found));
    }

    private Mono<List<Node>> withPaths(Scope scope, List<Node> found) {
        Map<String, Node> ancestors = new HashMap<>();
        found.forEach(row -> ancestors.put(row.id(), row));
        return Flux.fromIterable(found).concatMap(row -> withPath(scope, row, ancestors), 1).collectList();
    }

    Mono<List<Node>> currentChildren(Scope scope, String parent) {
        var children = scope(scope, SELECT + SCOPE + " AND t.state = 'ACTIVE' AND t.parent_id <=> :parent ORDER BY t.sort_rank, t.id FOR UPDATE");
        return (parent == null ? children.bindNull("parent", String.class) : children.bind("parent", parent))
                .map((row, metadata) -> node(row)).all().collectList();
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

    private DatabaseClient.GenericExecuteSpec scope(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    private static Node node(Row row) {
        return new Node(row.get("id", String.class), row.get("parent_id", String.class), row.get("sort_rank", Long.class),
                row.get("name", String.class), State.valueOf(row.get("state", String.class)), row.get("version", Long.class),
                row.get("archived_at", Instant.class), row.get("has_children", Integer.class) != 0, List.of());
    }

    private static PlatformException failure(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-tags");
    }
}
