package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleOrganization.Folder;
import com.arte.article.contract.ArticleOrganization.Personal;
import com.arte.article.contract.ArticleOrganization.Position;
import com.arte.article.contract.ArticleOrganization.RestrictionMode;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.platform.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;

/**
 * 保存目录、集合、标签和个人阅读状态。
 */
public final class ArticleOrganizationStore {

    private static final String SCOPE = "tenant_id=? AND workspace_id=? AND ";
    private static final RowMapper<FolderRow> FOLDER = (row, index) -> new FolderRow(
            new Folder(scope(row), row.getString("id"), row.getString("parent_id"), row.getString("name"),
                    row.getLong("sort_rank"), row.getLong("version")), row.getString("state"), row.getString("created_by"));
    private static final RowMapper<CollectionRow> COLLECTION_ROW = (row, index) -> {
        Scope scope = scope(row);
        return new CollectionRow(new ResourceCollection(scope, new ResourceRef(scope.tenantId(), COLLECTION, row.getString("id")),
                ARTICLE, row.getString("name"), row.getString("description"), row.getLong("version"),
                row.getLong("membership_version")), row.getString("cover_ref"), row.getString("state"),
                row.getString("created_by"));
    };
    private final JdbcTemplate jdbc;

    public ArticleOrganizationStore(ArticlePersistenceContext context) {
        jdbc = new JdbcTemplate(context.dataSource());
    }

    public void verifySchema() {
        for (String table : List.of("collection", "collection_item", "personal", "tag", "document_tag",
                "access_restriction_subject", "share_rule", "share_rule_exclusion", "share_rule_grant", "folder_membership",
                "share_job")) {
            jdbc.queryForList("SELECT * FROM arte_article_" + table + " WHERE 1=0");
        }
    }

    /**
     * 目录持久化信息及其状态。
     *
     * @param view    当前记录对调用方可见的业务信息
     * @param state   当前处理状态
     * @param creator 发起创建的用户
     */
    public record FolderRow(Folder view, String state, String creator) {
    }

    /**
     * 集合持久化信息及其状态。
     *
     * @param view    当前记录对调用方可见的业务信息
     * @param cover   文章封面
     * @param state   当前处理状态
     * @param creator 发起创建的用户
     */
    public record CollectionRow(ResourceCollection view, String cover, String state, String creator) {
    }

    /**
     * 文章在目录或集合中的成员关系。
     *
     * @param articleId 文章标识
     * @param generation 当前处理或使用的代次
     * @param rank 条目在所属列表中的排序值
     */
    public record Relation(String articleId, long generation, long rank) {
    }

    /**
     * 仅用于鉴权和判断目录可达性，不对外返回。
     */
    public record CatalogCandidate(Scope scope, String id, String parentId, boolean placed) {
    }

    public Optional<CollectionRow> collection(String tenant, String id, boolean current) {
        return jdbc.query("SELECT * FROM arte_article_collection WHERE tenant_id=? AND id=?" + lock(current),
                COLLECTION_ROW, tenant, id).stream().findFirst();
    }

    public List<CollectionRow> collections(Scope scope, String after, int limit, boolean trashed) {
        return jdbc.query("SELECT * FROM arte_article_collection WHERE " + SCOPE
                        + "state=? AND id>? ORDER BY id LIMIT ?",
                COLLECTION_ROW, scope.tenantId(), scope.workspaceId(), trashed ? "TRASHED" : "ACTIVE", after, limit);
    }

    public void insertCollection(ResourceCollection collection, String cover, String actor, Instant now) {
        jdbc.update("""
                        INSERT INTO arte_article_collection(id,tenant_id,workspace_id,name,description,cover_ref,state,
                        version,membership_version,created_by,updated_at) VALUES(?,?,?,?,?,?,'ACTIVE',0,0,?,?)
                        """, collection.resource().resourceId(), collection.scope().tenantId(), collection.scope().workspaceId(),
                collection.name(), collection.description(), cover, actor, time(now));
    }

    public boolean changeCollection(Scope scope, String id, long version, String name, String description,
                                    String cover, String state, Instant now) {
        return jdbc.update("UPDATE arte_article_collection SET name=?,description=?,cover_ref=?,state=?,version=version+1,"
                        + "updated_at=? WHERE " + SCOPE + "id=? AND version=?",
                name, description, cover, state, time(now), scope.tenantId(), scope.workspaceId(), id, version) == 1;
    }

    public List<Relation> members(Scope scope, String id, List<String> only, boolean current, int limit, long offset) {
        if (only != null && only.isEmpty()) {
            return List.of();
        }
        List<Object> args = new ArrayList<>(List.of(scope.tenantId(), scope.workspaceId(), id));
        String filter = "";
        if (only != null) {
            filter = " AND article_id IN (" + String.join(",", Collections.nCopies(only.size(), "?")) + ")";
            args.addAll(only);
        }
        args.add(limit);
        args.add(offset);
        return jdbc.query("SELECT article_id,relation_generation,sort_rank FROM arte_article_collection_item WHERE "
                        + SCOPE + "collection_id=? AND active_slot=1" + filter
                        + " ORDER BY sort_rank,article_id LIMIT ? OFFSET ?" + lock(current),
                (row, index) -> new Relation(row.getString(1), row.getLong(2), row.getLong(3)), args.toArray());
    }

    public long lastRank(Scope scope, String collectionId) {
        return jdbc.query("SELECT sort_rank FROM arte_article_collection_item WHERE " + SCOPE
                                + "collection_id=? AND active_slot=1 ORDER BY sort_rank DESC LIMIT 1 FOR UPDATE",
                        (row, index) -> row.getLong(1), scope.tenantId(), scope.workspaceId(), collectionId)
                .stream().findFirst().orElse(0L);
    }

    public Relation addMember(Scope scope, String collectionId, String articleId, long rank, String actor, Instant now) {
        long generation = jdbc.query("SELECT relation_generation FROM arte_article_collection_item WHERE " + SCOPE
                                + "collection_id=? AND article_id=? ORDER BY relation_generation DESC LIMIT 1 FOR UPDATE",
                        (row, index) -> row.getLong(1), scope.tenantId(), scope.workspaceId(), collectionId, articleId)
                .stream().findFirst().orElse(0L) + 1;
        jdbc.update("""
                INSERT INTO arte_article_collection_item(tenant_id,workspace_id,collection_id,article_id,
                relation_generation,active_slot,sort_rank,added_by,added_at) VALUES(?,?,?,?,?,1,?,?,?)
                """, scope.tenantId(), scope.workspaceId(), collectionId, articleId, generation, rank, actor, time(now));
        return new Relation(articleId, generation, rank);
    }

    public void removeMember(Scope scope, String collectionId, String articleId) {
        jdbc.update("UPDATE arte_article_collection_item SET active_slot=NULL WHERE " + SCOPE
                + "collection_id=? AND article_id=? AND active_slot=1", scope.tenantId(), scope.workspaceId(), collectionId, articleId);
    }

    public void rankMember(Scope scope, String collectionId, String articleId, long rank) {
        jdbc.update("UPDATE arte_article_collection_item SET sort_rank=? WHERE " + SCOPE
                + "collection_id=? AND article_id=? AND active_slot=1", rank, scope.tenantId(), scope.workspaceId(), collectionId, articleId);
    }

    public boolean advanceMembers(Scope scope, String collectionId, long expected) {
        return jdbc.update("UPDATE arte_article_collection SET membership_version=membership_version+1 WHERE "
                + SCOPE + "id=? AND membership_version=?", scope.tenantId(), scope.workspaceId(), collectionId, expected) == 1;
    }

    public Optional<FolderRow> folder(Scope scope, String id, boolean current) {
        return jdbc.query("SELECT * FROM arte_article_folder WHERE " + SCOPE + "id=?" + lock(current),
                FOLDER, scope.tenantId(), scope.workspaceId(), id).stream().findFirst();
    }

    public List<FolderRow> folders(Scope scope, String parent, int limit, long offset) {
        List<Object> args = parentArgs(scope, parent);
        args.add(limit);
        args.add(offset);
        return jdbc.query("SELECT * FROM arte_article_folder WHERE " + SCOPE + "state='ACTIVE' AND "
                + nullable("parent_id", parent) + " ORDER BY sort_rank,id LIMIT ? OFFSET ?", FOLDER, args.toArray());
    }

    public List<CatalogCandidate> catalogFolders(String after, int limit) {
        return jdbc.query("""
                SELECT tenant_id, workspace_id, id, parent_id FROM arte_article_folder
                WHERE id>? AND state='ACTIVE' ORDER BY id LIMIT ?
                """, (row, index) -> new CatalogCandidate(scope(row), row.getString("id"),
                row.getString("parent_id"), true), after, limit);
    }

    public List<CatalogCandidate> catalogArticles(String after, int limit) {
        return jdbc.query("""
                SELECT d.tenant_id, d.workspace_id, d.id, l.folder_id, l.article_id AS placed_id
                FROM arte_article_document d
                LEFT JOIN arte_article_location l ON l.tenant_id=d.tenant_id AND l.workspace_id=d.workspace_id
                    AND l.article_id=d.id
                WHERE d.id>? AND d.state='ACTIVE' ORDER BY d.id LIMIT ?
                """, (row, index) -> new CatalogCandidate(scope(row), row.getString("id"),
                row.getString("folder_id"), row.getString("placed_id") != null), after, limit);
    }

    public List<FolderRow> trashedFolders(Scope scope, int limit, long offset) {
        return jdbc.query("SELECT * FROM arte_article_folder WHERE " + SCOPE
                        + "state='TRASHED' ORDER BY updated_at DESC,id LIMIT ? OFFSET ?",
                FOLDER, scope.tenantId(), scope.workspaceId(), limit, offset);
    }

    public void insertFolder(Folder folder, String subject, Instant now) {
        jdbc.update("""
                        INSERT INTO arte_article_folder(id,tenant_id,workspace_id,parent_id,name,sort_rank,state,
                        version,created_by,updated_by,created_at,updated_at) VALUES(?,?,?,?,?,?,'ACTIVE',0,?,?,?,?)
                        """, folder.id(), folder.scope().tenantId(), folder.scope().workspaceId(), folder.parentId(),
                folder.name(), folder.rank(), subject, subject, time(now), time(now));
    }

    public boolean changeFolder(Folder value, long expected, String state, String subject, Instant now) {
        return jdbc.update("UPDATE arte_article_folder SET parent_id=?,name=?,sort_rank=?,version=?,state=?,"
                        + "updated_by=?,updated_at=? WHERE " + SCOPE + "id=? AND version=?",
                value.parentId(), value.name(), value.rank(), value.version(), state, subject, time(now),
                value.scope().tenantId(), value.scope().workspaceId(), value.id(), expected) == 1;
    }

    public boolean folderHasChildren(Scope scope, String folder) {
        return !jdbc.queryForList("SELECT id FROM arte_article_folder WHERE " + SCOPE
                + "parent_id=? AND state='ACTIVE' LIMIT 1 FOR UPDATE", String.class, scope.tenantId(), scope.workspaceId(), folder).isEmpty()
                || !jdbc.queryForList("SELECT article_id FROM arte_article_location WHERE " + SCOPE
                + "folder_id=? LIMIT 1 FOR UPDATE", String.class, scope.tenantId(), scope.workspaceId(), folder).isEmpty();
    }

    public void advanceFolder(Scope scope, String folder) {
        jdbc.update("UPDATE arte_article_folder SET version=version+1 WHERE " + SCOPE + "id=?",
                scope.tenantId(), scope.workspaceId(), folder);
    }

    public Optional<Position> position(Target target, boolean current) {
        return jdbc.query("SELECT folder_id,sort_rank,version FROM arte_article_location WHERE " + SCOPE
                        + "article_id=?" + lock(current), (row, index) -> new Position(target.articleId(),
                        row.getString(1), row.getLong(2), row.getLong(3)), target.scope().tenantId(),
                target.scope().workspaceId(), target.articleId()).stream().findFirst();
    }

    public boolean move(Target target, Position next, long expected, Instant now) {
        return jdbc.update("UPDATE arte_article_location SET folder_id=?,sort_rank=?,version=?,updated_at=? WHERE "
                        + SCOPE + "article_id=? AND version=?", next.folderId(), next.rank(), next.version(), time(now),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), expected) == 1;
    }

    public record CatalogRank(String id, long rank) {
    }

    public List<CatalogRank> catalogRanks(Scope scope, String parent, boolean folders) {
        String query = folders
                ? "SELECT id,sort_rank FROM arte_article_folder WHERE " + SCOPE + "state='ACTIVE' AND "
                + nullable("parent_id", parent) + " ORDER BY sort_rank,id FOR UPDATE"
                : """
                SELECT l.article_id,l.sort_rank FROM arte_article_location l
                WHERE l.tenant_id=? AND l.workspace_id=? AND EXISTS (
                    SELECT 1 FROM arte_article_document d WHERE d.tenant_id=l.tenant_id
                        AND d.workspace_id=l.workspace_id AND d.id=l.article_id AND d.state='ACTIVE') AND
                """ + nullable("l.folder_id", parent) + " ORDER BY l.sort_rank,l.article_id FOR UPDATE";
        return jdbc.query(query, (row, index) -> new CatalogRank(row.getString(1), row.getLong(2)),
                parentArgs(scope, parent).toArray());
    }

    public void relabelCatalog(Scope scope, boolean folders, List<CatalogRank> ranks) {
        String table = folders ? "arte_article_folder" : "arte_article_location";
        String id = folders ? "id" : "article_id";
        jdbc.batchUpdate("UPDATE " + table + " SET sort_rank=?,version=version+1 WHERE " + SCOPE + id + "=?",
                ranks.stream().map(rank -> new Object[]{rank.rank(), scope.tenantId(), scope.workspaceId(), rank.id()}).toList());
    }

    public long folderGeneration(Target target, boolean current) {
        return jdbc.query("SELECT generation FROM arte_article_folder_membership WHERE " + SCOPE + "article_id=?" + lock(current),
                (row, index) -> row.getLong(1), target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId()).stream().findFirst().orElse(0L);
    }

    public long advanceFolderGeneration(Target target) {
        long prior = folderGeneration(target, true);
        if (prior == 0) {
            jdbc.update("INSERT INTO arte_article_folder_membership(tenant_id,workspace_id,article_id,generation) VALUES(?,?,?,1)",
                    target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
        } else {
            jdbc.update("UPDATE arte_article_folder_membership SET generation=generation+1 WHERE " + SCOPE + "article_id=?",
                    target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
        }
        return prior + 1;
    }

    public List<Relation> folderArticles(Scope scope, String folder, int limit, long offset) {
        List<Object> args = parentArgs(scope, folder);
        args.add(limit);
        args.add(offset);
        return jdbc.query("""
                        SELECT l.article_id,COALESCE(g.generation,0),l.sort_rank FROM arte_article_location l
                        JOIN arte_article_document d ON d.tenant_id=l.tenant_id AND d.workspace_id=l.workspace_id AND d.id=l.article_id
                        LEFT JOIN arte_article_folder_membership g ON g.tenant_id=l.tenant_id AND g.workspace_id=l.workspace_id
                            AND g.article_id=l.article_id
                        WHERE l.tenant_id=? AND l.workspace_id=? AND d.state='ACTIVE' AND
                        """ + nullable("l.folder_id", folder) + " ORDER BY l.sort_rank,l.article_id LIMIT ? OFFSET ?",
                (row, index) -> new Relation(row.getString(1), row.getLong(2), row.getLong(3)), args.toArray());
    }

    public Personal personal(Target target, String subject, boolean current) {
        return jdbc.query("SELECT read_at,favorite_at FROM arte_article_personal WHERE " + SCOPE
                                + "article_id=? AND subject_id=?" + lock(current),
                        (row, index) -> new Personal(target.articleId(), instant(row, 1), instant(row, 2)),
                        target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), subject)
                .stream().findFirst().orElse(new Personal(target.articleId(), null, null));
    }

    public void setPersonal(Target target, String subject, Personal personal) {
        if (jdbc.update("UPDATE arte_article_personal SET read_at=?,favorite_at=? WHERE " + SCOPE
                        + "article_id=? AND subject_id=?", time(personal.readAt()), time(personal.favoriteAt()),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), subject) == 0) {
            jdbc.update("INSERT INTO arte_article_personal(tenant_id,workspace_id,article_id,subject_id,read_at,favorite_at) "
                            + "VALUES(?,?,?,?,?,?)", target.scope().tenantId(), target.scope().workspaceId(), target.articleId(),
                    subject, time(personal.readAt()), time(personal.favoriteAt()));
        }
    }

    public List<String> tags(Target target) {
        return jdbc.queryForList("""
                SELECT t.name FROM arte_article_document_tag d JOIN arte_article_tag t
                  ON t.tenant_id=d.tenant_id AND t.workspace_id=d.workspace_id AND t.id=d.tag_id
                WHERE d.tenant_id=? AND d.workspace_id=? AND d.article_id=? ORDER BY t.normalized_name
                """, String.class, target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
    }

    public String tag(Scope scope, String normalized, String display, String id) {
        List<String> matches = jdbc.queryForList("SELECT id FROM arte_article_tag WHERE " + SCOPE + "normalized_name=? FOR UPDATE",
                String.class, scope.tenantId(), scope.workspaceId(), normalized);
        if (!matches.isEmpty()) {
            return matches.getFirst();
        }
        jdbc.update("INSERT INTO arte_article_tag(id,tenant_id,workspace_id,name,normalized_name) VALUES(?,?,?,?,?)",
                id, scope.tenantId(), scope.workspaceId(), display, normalized);
        return id;
    }

    public void setTags(Target target, List<String> ids) {
        jdbc.update("DELETE FROM arte_article_document_tag WHERE " + SCOPE + "article_id=?",
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
        for (String id : ids) {
            jdbc.update("INSERT INTO arte_article_document_tag(tenant_id,workspace_id,article_id,tag_id) VALUES(?,?,?,?)",
                    target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), id);
        }
    }

    public boolean restrictedSubject(Target target, String subject, boolean current) {
        return !jdbc.queryForList("SELECT subject_id FROM arte_article_access_restriction_subject WHERE " + SCOPE
                        + "article_id=? AND subject_id=?" + lock(current), String.class, target.scope().tenantId(),
                target.scope().workspaceId(), target.articleId(), subject).isEmpty();
    }

    public List<String> restrictionSubjects(Target target, boolean current) {
        return jdbc.queryForList("SELECT subject_id FROM arte_article_access_restriction_subject WHERE " + SCOPE
                        + "article_id=? ORDER BY subject_id" + lock(current), String.class, target.scope().tenantId(),
                target.scope().workspaceId(), target.articleId());
    }

    public void setRestriction(Target target, RestrictionMode mode, List<String> subjects) {
        jdbc.update("DELETE FROM arte_article_access_restriction_subject WHERE " + SCOPE + "article_id=?",
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
        for (String subject : subjects) {
            jdbc.update("INSERT INTO arte_article_access_restriction_subject(tenant_id,workspace_id,article_id,subject_id) VALUES(?,?,?,?)",
                    target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), subject);
        }
        jdbc.update("UPDATE arte_article_document SET access_restriction_mode=?,version=version+1 WHERE " + SCOPE + "id=?",
                mode.name(), target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
    }

    public void advanceArticle(Target target) {
        jdbc.update("UPDATE arte_article_document SET version=version+1 WHERE " + SCOPE + "id=?",
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
    }

    private static List<Object> parentArgs(Scope scope, String parent) {
        List<Object> args = new ArrayList<>(List.of(scope.tenantId(), scope.workspaceId()));
        if (parent != null) {
            args.add(parent);
        }
        return args;
    }

    private static String nullable(String column, String value) {
        return column + (value == null ? " IS NULL" : "=?");
    }

    private static Scope scope(ResultSet row) throws SQLException {
        return new Scope(row.getString("tenant_id"), row.getString("workspace_id"));
    }

    private static Timestamp time(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(ResultSet row, int column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static String lock(boolean current) {
        return current ? " FOR UPDATE" : "";
    }
}
