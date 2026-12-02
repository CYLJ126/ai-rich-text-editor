package com.arte.app.platform.tag;

import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.tag.ResourceTags.Node;
import com.arte.core.pojo.tag.ResourceTags.State;
import com.arte.core.pojo.tag.ResourceTags.Target;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.arte.core.enums.platform.PlatformErrorCodeEnum.NOT_FOUND;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.TAG_NAME_CONFLICT;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.VERSION_CONFLICT;

/**
 * 按工作空间范围锁定、读取和更新标签树与关联投影。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:42 ✾
 */
final class R2dbcResourceTagTreeStore {
    private static final String SCOPE = " t.tenant_id = :tenant AND t.workspace_id = :workspace";
    private static final String SELECT = """
            SELECT t.id, t.parent_id, t.sort_rank, t.name, t.state, t.version, t.archived_at,
                EXISTS (SELECT 1 FROM arte_platform_tag child WHERE child.tenant_id = t.tenant_id AND child.workspace_id = t.workspace_id
                    AND child.parent_id = t.id AND child.state = 'ACTIVE') AS has_children
            FROM arte_platform_tag t WHERE
            """;

    private final DatabaseClient database;

    R2dbcResourceTagTreeStore(DatabaseClient database) {
        this.database = database;
    }

    Mono<Tuple2<Long, List<Node>>> listActive(Scope scope, String parentId, PageQuery page) {
        if (parentId == null) {
            return page(scope, " AND t.state = 'ACTIVE' AND t.parent_id IS NULL", Map.of(), "t.sort_rank, t.id", page);
        }
        return page(scope, " AND t.state = 'ACTIVE' AND t.parent_id = :parent", Map.of("parent", parentId), "t.sort_rank, t.id", page);
    }

    Mono<Tuple2<Long, List<Node>>> search(Scope scope, String normalized, State state, PageQuery page) {
        StringBuilder conditions = new StringBuilder();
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
        return page(scope, conditions.toString(), bindings, order, page);
    }

    Mono<List<Node>> bindings(Target target) {
        Scope scope = target.scope();
        return scope(scope, SELECT + SCOPE + """
                     AND EXISTS (SELECT 1 FROM arte_platform_resource_tag b WHERE b.tenant_id = t.tenant_id AND b.workspace_id = t.workspace_id
                                 AND b.tag_id = t.id AND b.resource_type = :type AND b.resource_id = :resource)
                    ORDER BY t.sort_rank, t.id FOR SHARE
                    """).bind("type", target.resource().type().value()).bind("resource", target.resource().resourceId())
                .map((row, metadata) -> node(row)).all().collectList();
    }

    private Mono<Tuple2<Long, List<Node>>> page(Scope scope, String condition, Map<String, String> bindings, String order, PageQuery page) {
        DatabaseClient.GenericExecuteSpec count = scope(scope, "SELECT COUNT(*) FROM arte_platform_tag t WHERE" + SCOPE + condition + " FOR SHARE").bindValues(bindings);
        DatabaseClient.GenericExecuteSpec rows = scope(scope, SELECT + SCOPE + condition + " ORDER BY " + order + " LIMIT :limit OFFSET :offset FOR SHARE")
                .bindValues(bindings).bind("limit", page.size()).bind("offset", (page.current() - 1) * page.size());
        return count.mapValue(Long.class).one().zipWhen(total -> rows.map((row, metadata) -> node(row)).all().collectList());
    }

    Mono<Node> find(Scope scope, String id) {
        return scope(scope, SELECT + SCOPE + " AND t.id = :id FOR SHARE").bind("id", id).map((row, metadata) -> node(row))
                .one().switchIfEmpty(Mono.error(() -> failure(NOT_FOUND)));
    }

    Mono<List<Node>> currentChildren(Scope scope, String parent) {
        DatabaseClient.GenericExecuteSpec children = scope(scope, SELECT + SCOPE + " AND t.state = 'ACTIVE' AND t.parent_id <=> :parent ORDER BY t.sort_rank, t.id FOR UPDATE");
        return (parent == null ? children.bindNull("parent", String.class) : children.bind("parent", parent))
                .map((row, metadata) -> node(row)).all().collectList();
    }

    Mono<Void> insert(Scope scope, String id, String parent, long rank, String display, String normalized,
                      String actor, Instant now) {
        DatabaseClient.GenericExecuteSpec insert = scope(scope, """
                INSERT INTO arte_platform_tag (tenant_id, workspace_id, id, parent_id, sort_rank, name, normalized_name, state,
                    version, created_by, created_at, archived_at)
                VALUES (:tenant, :workspace, :id, :parent, :rank, :name, :normalized, 'ACTIVE', 0, :actor, :now, NULL)
                """).bind("id", id).bind("rank", rank).bind("name", display).bind("normalized", normalized)
                .bind("actor", actor).bind("now", now);
        return written(bindParent(insert, parent));
    }

    Mono<Void> rename(Scope scope, String id, String display, String normalized, long version, long expected) {
        DatabaseClient.GenericExecuteSpec update = scope(scope, """
                UPDATE arte_platform_tag SET name = :name, normalized_name = :normalized, version = :version
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :id AND version = :expected AND state = 'ACTIVE'
                """).bind("id", id).bind("name", display).bind("normalized", normalized).bind("version", version).bind("expected", expected);
        return written(update);
    }

    Mono<Long> writeState(Scope scope, Node old, String parent, long rank, State state, Instant archived) {
        long version = Math.incrementExact(old.version());
        DatabaseClient.GenericExecuteSpec update = scope(scope, """
                UPDATE arte_platform_tag SET parent_id = :parent, state = :state, sort_rank = :rank, version = :version, archived_at = :archived
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :id AND version = :expected AND state = :previous
                """).bind("id", old.id()).bind("state", state.name()).bind("rank", rank).bind("version", version)
                .bind("expected", old.version()).bind("previous", old.state().name());
        update = archived == null ? update.bindNull("archived", Instant.class) : update.bind("archived", archived);
        return written(bindParent(update, parent)).thenReturn(version);
    }

    Mono<Void> uniqueName(Scope scope, String normalized, String ownId) {
        return scope(scope, """
                        SELECT id FROM arte_platform_tag WHERE tenant_id = :tenant AND workspace_id = :workspace AND normalized_name = :name FOR UPDATE
                        """).bind("name", normalized).mapValue(String.class).one().filter(id -> !id.equals(ownId)).hasElement()
                .flatMap(exists -> exists ? Mono.error(failure(TAG_NAME_CONFLICT)) : Mono.empty());
    }

    Mono<Long> appendRank(Scope scope, String parent) {
        return bindParent(scope(scope, """
                        SELECT sort_rank FROM arte_platform_tag WHERE tenant_id = :tenant AND workspace_id = :workspace
                          AND parent_id <=> :parent AND state = 'ACTIVE' ORDER BY sort_rank DESC, id DESC LIMIT 1 FOR UPDATE
                        """), parent).mapValue(Long.class).one().map(Math::incrementExact).defaultIfEmpty(0L);
    }

    private static DatabaseClient.GenericExecuteSpec bindParent(DatabaseClient.GenericExecuteSpec sql, String parent) {
        return parent == null ? sql.bindNull("parent", String.class) : sql.bind("parent", parent);
    }

    private static Mono<Void> written(DatabaseClient.GenericExecuteSpec sql) {
        return sql.fetch().rowsUpdated().filter(updated -> updated == 1).switchIfEmpty(Mono.error(() -> failure(VERSION_CONFLICT))).then();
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
