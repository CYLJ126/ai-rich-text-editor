package com.arte.app.platform.tag;

import com.arte.app.platform.fixture.FixtureDatabase;
import com.arte.app.platform.fixture.FixtureSql;
import com.arte.article.infrastructure.ArticleSql.RowMapper;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.tag.ResourceTags.State;
import com.arte.core.pojo.tag.ResourceTags.Tag;
import com.arte.core.pojo.tag.ResourceTags.Target;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import com.arte.core.spi.tag.ResourceTagStore;
import com.arte.core.utils.ContentDigests;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 供 同步业务契约测试使用的公共标签存储，保留既有绑定键与范围条件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
public final class ResourceTagFixtureStore implements ResourceTagStore {

    private static final String TAG_TABLE = "arte_platform_tag";
    private static final String BINDING_TABLE = "arte_platform_resource_tag";
    private static final String SCOPE = "tenant_id=? AND workspace_id=?";
    private static final String TARGET = SCOPE + " AND resource_type=? AND resource_id=?";
    private static final RowMapper<Tag> TAG = (row, index) -> {
        Instant archived = row.instant("archived_at");
        return new Tag(row.getString("id"), row.getString("parent_id"), row.getLong("sort_rank"), row.getString("name"),
                row.getString("normalized_name"), State.valueOf(row.getString("state")), row.getLong("version"),
                row.getString("created_by"), row.instant("created_at"),
                archived == null ? null : archived);
    };

    private final FixtureSql fixtureSql;
    private final SynchronousTransactionRunner tx;

    public ResourceTagFixtureStore(FixtureDatabase source, SynchronousTransactionRunner tx) {
        this.fixtureSql = new FixtureSql(source);
        this.tx = tx;
    }

    public void verifySchema() {
        fixtureSql.query("SELECT id,parent_id,sort_rank,name,normalized_name,state,version,created_by,created_at,archived_at"
                + " FROM " + TAG_TABLE + " WHERE 1=0", TAG);
        fixtureSql.queryForList("SELECT binding_key,tenant_id,workspace_id,resource_type,resource_id,tag_id,bound_by,bound_at"
                + " FROM " + BINDING_TABLE + " WHERE 1=0");
    }

    @Override
    public Optional<Tag> find(Scope scope, String tagId, boolean current) {
        return one("SELECT * FROM " + TAG_TABLE + " WHERE " + SCOPE + " AND id=?" + lock(current),
                scope.tenantId(), scope.workspaceId(), tagId);
    }

    @Override
    public Optional<Tag> byName(Scope scope, String normalizedName) {
        tx.requireWritable();
        return one("SELECT * FROM " + TAG_TABLE + " WHERE " + SCOPE + " AND normalized_name=? FOR UPDATE",
                scope.tenantId(), scope.workspaceId(), normalizedName);
    }

    @Override
    public PageResult<Tag> children(Scope scope, String parentId, PageQuery page) {
        List<Object> args = scopeArgs(scope);
        String where = SCOPE + " AND state='ACTIVE'" + parentClause(args, parentId);
        return page(where, "sort_rank,id", args, page);
    }

    @Override
    public List<Tag> currentChildren(Scope scope, String parentId) {
        List<Object> args = scopeArgs(scope);
        String where = SCOPE + " AND state='ACTIVE'" + parentClause(args, parentId);
        return fixtureSql.query("SELECT * FROM " + TAG_TABLE + " WHERE " + where + " ORDER BY sort_rank,id" + lock(true),
                TAG, args.toArray());
    }

    @Override
    public PageResult<Tag> search(Scope scope, String normalizedTerm, State state, PageQuery page) {
        List<Object> args = scopeArgs(scope);
        String where = SCOPE;
        if (state != null) {
            where += " AND state=?";
            args.add(state.name());
        }
        if (!normalizedTerm.isEmpty()) {
            where += " AND normalized_name LIKE ? ESCAPE '!'";
            args.add("%" + normalizedTerm.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
        }
        return page(where, state == State.ARCHIVED ? "archived_at DESC,id" : "normalized_name,id", args, page);
    }

    @Override
    public boolean hasChildren(Scope scope, String parentId, boolean current) {
        return !fixtureSql.queryForList("SELECT id FROM " + TAG_TABLE + " WHERE " + SCOPE
                        + " AND parent_id=? AND state='ACTIVE' LIMIT 1" + lock(current), String.class,
                scope.tenantId(), scope.workspaceId(), parentId).isEmpty();
    }

    @Override
    public void insert(Scope scope, Tag tag) {
        tx.requireWritable();
        fixtureSql.update("INSERT INTO " + TAG_TABLE
                        + "(tenant_id,workspace_id,id,parent_id,sort_rank,name,normalized_name,state,version,created_by,created_at,archived_at)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                scope.tenantId(), scope.workspaceId(), tag.id(), tag.parentId(), tag.rank(), tag.name(),
                tag.normalizedName(), tag.state().name(), tag.version(), tag.createdBy(),
                tag.createdAt(), timestamp(tag.archivedAt()));
    }

    @Override
    public boolean update(Scope scope, Tag tag, long expectedVersion) {
        tx.requireWritable();
        return fixtureSql.update("UPDATE " + TAG_TABLE + " SET parent_id=?,sort_rank=?,name=?,normalized_name=?,state=?,version=?,archived_at=?"
                        + " WHERE " + SCOPE + " AND id=? AND version=?",
                tag.parentId(), tag.rank(), tag.name(), tag.normalizedName(), tag.state().name(), tag.version(),
                timestamp(tag.archivedAt()), scope.tenantId(), scope.workspaceId(), tag.id(), expectedVersion) == 1;
    }

    @Override
    public List<Tag> bindings(Target target, boolean current) {
        return fixtureSql.query("""
                SELECT t.* FROM arte_platform_resource_tag b JOIN arte_platform_tag t
                ON t.tenant_id=b.tenant_id AND t.workspace_id=b.workspace_id AND t.id=b.tag_id
                WHERE b.tenant_id=? AND b.workspace_id=? AND b.resource_type=? AND b.resource_id=?
                ORDER BY t.sort_rank,t.id
                """ + lock(current), TAG, targetArgs(target));
    }

    @Override
    public void changeBindings(Target target, Set<String> added, Set<String> removed, String actor, Instant now) {
        tx.requireWritable();
        Scope scope = target.scope();
        String type = target.resource().type().value();
        String id = target.resource().resourceId();
        for (String tagId : removed) {
            fixtureSql.update("DELETE FROM " + BINDING_TABLE + " WHERE " + TARGET + " AND tag_id=?",
                    scope.tenantId(), scope.workspaceId(), type, id, tagId);
        }
        for (String tagId : added) {
            String key = ContentDigests.key(scope.tenantId(), scope.workspaceId(), type, id, tagId);
            fixtureSql.update("INSERT INTO " + BINDING_TABLE
                            + "(binding_key,tenant_id,workspace_id,resource_type,resource_id,tag_id,bound_by,bound_at)"
                            + " VALUES(?,?,?,?,?,?,?,?)",
                    key, scope.tenantId(), scope.workspaceId(), type, id, tagId, actor, now);
        }
    }

    @Override
    public List<ResourceRef> resources(Scope scope, String tagId, ResourceType type, ResourceRef after, int limit) {
        List<Object> args = scopeArgs(scope);
        args.add(tagId);
        String where = SCOPE + " AND tag_id=?";
        if (type != null) {
            where += " AND resource_type=?";
            args.add(type.value());
        }
        if (after != null) {
            where += " AND (resource_type>? OR (resource_type=? AND resource_id>?))";
            args.add(after.type().value());
            args.add(after.type().value());
            args.add(after.resourceId());
        }
        args.add(limit);
        return fixtureSql.query("SELECT resource_type,resource_id FROM " + BINDING_TABLE + " WHERE " + where
                        + " ORDER BY resource_type,resource_id LIMIT ?",
                (row, index) -> new ResourceRef(scope.tenantId(), new ResourceType(row.getString("resource_type")),
                        row.getString("resource_id")), args.toArray());
    }

    @Override
    public void purgeBindings(Target target) {
        tx.requireWritable();
        fixtureSql.update("DELETE FROM " + BINDING_TABLE + " WHERE " + TARGET, targetArgs(target));
    }

    private PageResult<Tag> page(String where, String order, List<Object> args, PageQuery page) {
        long total = fixtureSql.queryForObject("SELECT COUNT(*) FROM " + TAG_TABLE + " WHERE " + where, Long.class, args.toArray());
        List<Tag> rows = List.of();
        long offset = Math.multiplyExact(page.current() - 1, page.size());
        if (offset < total) {
            args.add(page.size());
            args.add(offset);
            rows = fixtureSql.query("SELECT * FROM " + TAG_TABLE + " WHERE " + where + " ORDER BY " + order + " LIMIT ? OFFSET ?",
                    TAG, args.toArray());
        }
        return new PageResult<>(page.current(), page.size(), total, rows);
    }

    private Optional<Tag> one(String sql, Object... parameters) {
        return fixtureSql.query(sql, TAG, parameters).stream().findFirst();
    }

    private String lock(boolean current) {
        if (!current) return "";
        tx.requireWritable();
        return " FOR UPDATE";
    }

    private static String parentClause(List<Object> args, String parentId) {
        if (parentId == null) return " AND parent_id IS NULL";
        args.add(parentId);
        return " AND parent_id=?";
    }

    private static List<Object> scopeArgs(Scope scope) {
        return new ArrayList<>(List.of(scope.tenantId(), scope.workspaceId()));
    }

    private static Object[] targetArgs(Target target) {
        return new Object[]{target.scope().tenantId(), target.scope().workspaceId(),
                target.resource().type().value(), target.resource().resourceId()};
    }

    private static Instant timestamp(Instant value) {
        return value == null ? null : value;
    }
}
