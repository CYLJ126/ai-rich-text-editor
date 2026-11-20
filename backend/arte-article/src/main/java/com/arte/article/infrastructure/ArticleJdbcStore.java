package com.arte.article.infrastructure;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleOrganizationService;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleOrganization.FeedView;
import com.arte.article.contract.ArticleSearch.Filters;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.contract.ArticleSearch.TagSelection;
import com.arte.article.contract.ArticleWriting.*;
import com.arte.article.spi.ArticleSearchIndex.Facets;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;


/**
 * 保存文章正文、修订、草稿及其目录位置。
 */
public final class ArticleJdbcStore {

    private static final String HEAD = "id,tenant_id,workspace_id,title,author_display,updated_by,version,current_revision,updated_at,state,created_by,access_restriction_mode,created_at";
    private static final String TARGET = "tenant_id=? AND workspace_id=? AND ";
    private static final RowMapper<Head> HEAD_MAPPER = (r, n) -> new Head(
            new Summary(scope(r), r.getString("id"), r.getString("title"), r.getString("author_display"),
                    r.getString("updated_by"), r.getLong("version"), r.getLong("current_revision"),
                    r.getTimestamp("updated_at").toInstant(), null),
            r.getString("state"), r.getString("created_by"), r.getString("access_restriction_mode"),
            r.getTimestamp("created_at").toInstant());
    private final JdbcTemplate jdbc;
    private static final String OLD_TAG_RELATION = "arte_article_document_tag";
    private static final String PUBLIC_TAG_RELATION = "arte_platform_resource_tag";
    private static final String ARTICLE_TAG_TYPE = " AND dt.resource_type='article'";
    private final ArticleSearchStore search;
    private final boolean publicTags;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public ArticleJdbcStore(ArticlePersistenceContext context) {
        this(context, null);
    }

    public ArticleJdbcStore(ArticlePersistenceContext context, ArticleSearchStore search) {
        this(context, search, false);
    }

    public ArticleJdbcStore(ArticlePersistenceContext context, ArticleSearchStore search, boolean publicTags) {
        jdbc = new JdbcTemplate(context.dataSource());
        this.search = search;
        this.publicTags = publicTags;
    }

    public boolean publicTags() {
        return publicTags;
    }

    public boolean tagExists(TagSelection selection) {
        return !jdbc.queryForList("SELECT id FROM arte_platform_tag WHERE " + TARGET + "id=?", String.class,
                selection.scope().tenantId(), selection.scope().workspaceId(), selection.tagId()).isEmpty();
    }

    private String tagRelation() {
        return publicTags ? PUBLIC_TAG_RELATION : OLD_TAG_RELATION;
    }

    private String tagDictionary() {
        return publicTags ? "arte_platform_tag" : "arte_article_tag";
    }

    private String tagResourceJoin() {
        return "dt.tenant_id=d.tenant_id AND dt.workspace_id=d.workspace_id AND dt."
                + (publicTags ? "resource_id=d.id" + ARTICLE_TAG_TYPE : "article_id=d.id");
    }

    /**
     * 文章当前正式版本和访问限制。
     *
     * @param view        当前记录对调用方可见的业务信息
     * @param state       当前处理状态
     * @param createdBy   创建者标识
     * @param restriction 文章当前的访问限制方式
     * @param createdAt   创建时间
     */
    public record Head(Summary view, String state, String createdBy, String restriction, Instant createdAt) {
        public Head(Summary view, String state, String createdBy, String restriction) {
            this(view, state, createdBy, restriction, null);
        }
    }

    /**
     * 持久化的目录信息和生命周期状态。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     * @param state 当前处理状态
     * @param version 当前记录的版本
     * @param createdBy 创建者标识
     */
    public record Folder(Scope scope, String id, String state, long version, String createdBy) {
    }

    /**
     * 固定修订及其内容摘要。
     *
     * @param view 当前记录对调用方可见的业务信息
     * @param digest 内容或原操作的校验摘要
     * @param plainText 从正文提取的纯文本
     */
    public record RevisionData(Revision view, String digest, String plainText) {
        public int characterCount() {
            return ArticleJdbcStore.characterCount(plainText);
        }
    }

    /** 统计正式修订正文中去除空白后的 Unicode 码点数。 */
    public static int characterCount(String plainText) {
        return plainText == null ? 0 : (int) plainText.codePoints()
                .filter(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c)).count();
    }

    private record FacetRow(String author, String folderId, Instant updatedAt, Instant createdAt, String tagId,
                            String tagName, long tagVersion) {
    }

    public Facets facets(Target target, int characterCount) {
        List<FacetRow> rows = jdbc.query("""
                        SELECT d.author_display,l.folder_id,d.updated_at,d.created_at,t.id,t.name,%s
                        FROM arte_article_document d
                        LEFT JOIN arte_article_location l ON l.tenant_id=d.tenant_id AND l.workspace_id=d.workspace_id AND l.article_id=d.id
                        LEFT JOIN %s dt ON %s
                        LEFT JOIN %s t ON t.tenant_id=dt.tenant_id AND t.workspace_id=dt.workspace_id AND t.id=dt.tag_id
                        WHERE d.tenant_id=? AND d.workspace_id=? AND d.id=? ORDER BY t.normalized_name,t.id
                        """.formatted(publicTags ? "t.version" : "0", tagRelation(), tagResourceJoin(), tagDictionary()),
                (row, index) -> new FacetRow(row.getString(1), row.getString(2), row.getTimestamp(3).toInstant(),
                        row.getTimestamp(4).toInstant(), row.getString(5), row.getString(6), row.getLong(7)),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
        FacetRow head = rows.getFirst();
        return new Facets(head.author(), head.folderId(), characterCount,
                rows.stream().map(FacetRow::tagId).filter(Objects::nonNull).toList(),
                rows.stream().map(FacetRow::tagName).filter(Objects::nonNull).toList(), head.updatedAt(), head.createdAt(),
                publicTags ? rows.stream().mapToLong(FacetRow::tagVersion).reduce(0L, Math::addExact) : null);
    }

    public boolean matchesFacets(Target target, RevisionData revision, Filters filter) {
        if (filter == null) return true;
        Facets current = facets(target, revision.characterCount());
        return (filter.author() == null || filter.author().equals(current.author()))
                && (filter.catalogId() == null || filter.catalogId().equals(current.catalogId()))
                && (filter.minCharacterCount() == null || filter.minCharacterCount() <= current.characterCount())
                && (filter.maxCharacterCount() == null || filter.maxCharacterCount() >= current.characterCount())
                && current.tagIds().containsAll(filter.tagIds())
                && tagsMatch(current.tagNames(), filter.tagNames())
                && inRange(current.updateTime(), filter.updatedFrom(), filter.updatedTo())
                && inRange(current.createTime(), filter.createdFrom(), filter.createdTo());
    }

    private boolean tagsMatch(List<String> current, List<String> requested) {
        if (requested.isEmpty()) return true;
        if (!publicTags) return current.containsAll(requested);
        Set<String> normalized = new HashSet<>();
        for (String name : current) normalized.add(ArticleOrganizationService.normalizeTag(name));
        return requested.stream().map(ArticleOrganizationService::normalizeTag).allMatch(normalized::contains);
    }

    private static boolean inRange(Instant value, Instant from, Instant to) {
        return (from == null || !value.isBefore(from)) && (to == null || !value.isAfter(to));
    }

    /**
     * 在持有文章头锁的组织命令事务内刷新文章元数据投影。
     */
    public void refreshSearchMetadata(Target target, long articleVersion, Instant now) {
        if (search != null) search.dirtyMetadata(target, articleVersion, now);
    }

    public boolean advanceTagVersion(Target target, long expected) {
        return jdbc.update("UPDATE arte_article_document SET version=version+1 WHERE " + TARGET
                        + "id=? AND version=? AND state='ACTIVE'", target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId(), expected) == 1;
    }

    public void refreshTagDictionary(PublicEvent event) {
        if (search == null) return;
        search.enqueueForTagRename(new Scope(event.scope().tenantId(), event.scope().workspaceId()),
                event.attributes().get("tagId"), event.occurredAt());
    }

    /**
     * 文章列表排序的续读位置。
     *
     * @param updatedAt 最近更新时间
     * @param articleId 文章标识
     */
    public record Cursor(Instant updatedAt, String articleId) {
    }

    /**
     * 用于文章列表排序的候选记录。
     *
     * @param head 文章当前正式版本
     * @param orderTime 列表排序所用的时间
     */
    public record FeedRow(Head head, Instant orderTime) {
    }

    public void verifySchema() {
        jdbc.query("SELECT access_restriction_mode FROM arte_article_document WHERE 1=0", (r, n) -> r.getString(1));
        jdbc.query("SELECT canonical_json FROM arte_article_revision WHERE 1=0", (r, n) -> r.getString(1));
        jdbc.query("SELECT draft_revision FROM arte_article_draft WHERE 1=0", (r, n) -> r.getLong(1));
        jdbc.query("SELECT folder_id FROM arte_article_location WHERE 1=0", (r, n) -> r.getString(1));
        jdbc.query("SELECT parent_id FROM arte_article_folder WHERE 1=0", (r, n) -> r.getString(1));
        jdbc.query("SELECT name FROM arte_article_revision_checkpoint WHERE 1=0", (r, n) -> r.getString(1));
    }

    public Optional<Head> head(String tenantId, String articleId, boolean lock) {
        return jdbc.query("SELECT " + HEAD + " FROM arte_article_document WHERE tenant_id=? AND id=?"
                        + (lock ? " FOR UPDATE" : ""), HEAD_MAPPER, tenantId, articleId)
                .stream().findFirst();
    }

    public Optional<Head> locate(String articleId) {
        return jdbc.query("SELECT " + HEAD + " FROM arte_article_document WHERE id=?", HEAD_MAPPER, articleId)
                .stream().findFirst();
    }

    public Optional<Folder> folder(String tenantId, String folderId, boolean lock) {
        return jdbc.query("SELECT id,tenant_id,workspace_id,state,version,created_by FROM arte_article_folder WHERE tenant_id=? AND id=?"
                        + (lock ? " FOR UPDATE" : ""), (r, n) -> new Folder(scope(r), r.getString("id"),
                        r.getString("state"), r.getLong("version"), r.getString("created_by")), tenantId, folderId)
                .stream().findFirst();
    }

    public Optional<Scope> catalogScope(String folderId) {
        return jdbc.query("SELECT tenant_id,workspace_id FROM arte_article_folder WHERE id=? AND state='ACTIVE'",
                (row, index) -> scope(row), folderId).stream().findFirst();
    }

    public List<FolderOption> folderCandidates(Scope scope, String after, int limit) {
        return jdbc.query("SELECT id,name FROM arte_article_folder WHERE " + TARGET
                        + "state='ACTIVE' AND id>? ORDER BY id ASC LIMIT ?",
                (row, index) -> new FolderOption(row.getString("id"), row.getString("name")),
                scope.tenantId(), scope.workspaceId(), after, limit);
    }

    public List<Head> candidates(List<Scope> filters, Cursor cursor, int limit) {
        return candidates(filters, cursor, limit, FeedView.ALL, "", null).stream().map(FeedRow::head).toList();
    }

    public List<FeedRow> candidates(List<Scope> filters, Cursor cursor, int limit, FeedView view, String subject, String tag) {
        return candidates(filters, cursor, limit, view, subject, tag, List.of(), null, null);
    }

    public List<FeedRow> candidates(List<Scope> filters, Cursor cursor, int limit, FeedView view, String subject,
                                    String tag, TagSelection selection) {
        return candidates(filters, cursor, limit, view, subject, tag, List.of(), null, selection);
    }

    public List<FeedRow> filteredCandidates(List<Scope> scopes, Cursor cursor, int limit, FeedView view, String subject,
                                            String tag, Filters filters) {
        return filteredCandidates(scopes, cursor, limit, view, subject, tag, filters, null);
    }

    public List<FeedRow> filteredCandidates(List<Scope> scopes, Cursor cursor, int limit, FeedView view, String subject,
                                            String tag, Filters filters, TagSelection selection) {
        return candidates(scopes, cursor, limit, view, subject, tag, List.of(), filters, selection);
    }

    public List<Head> semanticCandidates(List<Scope> filters, List<String> ids, FeedView view, String subject, String tag, Filters facets, TagSelection selection) {
        if (ids.isEmpty()) return List.of();
        return candidates(filters, null, ids.size(), view, subject, tag, ids, facets, selection).stream().map(FeedRow::head).toList();
    }

    public List<String> searchAuthors(List<Scope> scopes, String catalogId, String after, int limit) {
        StringBuilder sql = new StringBuilder("SELECT DISTINCT d.author_display FROM arte_article_document d"
                + " WHERE d.state='ACTIVE' AND d.author_display<>''");
        List<Object> args = new ArrayList<>();
        appendWorkspaceFilters(sql, args, scopes);
        appendCatalogFilter(sql, args, catalogId);
        if (after != null) {
            sql.append(" AND d.author_display>?");
            args.add(after);
        }
        sql.append(" ORDER BY d.author_display LIMIT ?");
        args.add(limit);
        return jdbc.queryForList(sql.toString(), String.class, args.toArray());
    }

    private List<FeedRow> candidates(List<Scope> filters, Cursor cursor, int limit, FeedView view, String subject, String tag,
                                     List<String> ids, Filters facets, TagSelection selection) {
        String timeColumn = switch (view) {
            case RECENT -> "p.read_at";
            case FAVORITES -> "p.favorite_at";
            default -> "d.updated_at";
        };
        String columns = "d." + String.join(",d.", HEAD.split(","));
        StringBuilder sql = new StringBuilder("SELECT " + columns + "," + timeColumn + " AS feed_time FROM arte_article_document d");
        List<Object> args = new ArrayList<>();
        if (view == FeedView.RECENT || view == FeedView.FAVORITES) {
            sql.append(" JOIN arte_article_personal p ON p.tenant_id=d.tenant_id AND p.workspace_id=d.workspace_id")
                    .append(" AND p.article_id=d.id AND p.subject_id=? AND ").append(timeColumn).append(" IS NOT NULL");
            args.add(subject);
        }
        sql.append(" WHERE d.state='ACTIVE'");
        if (facets != null && facets.author() != null) {
            sql.append(" AND d.author_display=?");
            args.add(facets.author());
        }
        appendCatalogFilter(sql, args, facets == null ? null : facets.catalogId());
        if (!ids.isEmpty()) {
            sql.append(" AND d.id IN (").append(String.join(",", Collections.nCopies(ids.size(), "?"))).append(")");
            args.addAll(ids);
        }
        if (view == FeedView.CREATED || view == FeedView.SHARED) {
            sql.append(view == FeedView.CREATED ? " AND d.created_by=?" : " AND d.created_by<>?");
            args.add(subject);
        }
        if (selection != null) {
            sql.append(" AND d.tenant_id=? AND d.workspace_id=?");
            args.add(selection.scope().tenantId());
            args.add(selection.scope().workspaceId());
            appendTagFilter(sql, args, "t.id", selection.tagId());
        }
        if (tag != null) appendTagFilter(sql, args, "t.normalized_name", tag);
        if (publicTags && facets != null) {
            for (String id : facets.tagIds()) appendTagFilter(sql, args, "t.id", id);
            for (String name : facets.tagNames()) {
                appendTagFilter(sql, args, "t.normalized_name",
                        ArticleOrganizationService.normalizeTag(name));
            }
        }
        appendWorkspaceFilters(sql, args, filters);
        if (cursor != null) {
            sql.append(" AND (").append(timeColumn).append("<? OR (").append(timeColumn).append("=? AND d.id<?))");
            Timestamp time = Timestamp.from(cursor.updatedAt());
            args.add(time);
            args.add(time);
            args.add(cursor.articleId());
        }
        sql.append(" ORDER BY ").append(timeColumn).append(" DESC,d.id DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (row, index) -> new FeedRow(HEAD_MAPPER.mapRow(row, index),
                row.getTimestamp("feed_time").toInstant()), args.toArray());
    }

    private void appendTagFilter(StringBuilder sql, List<Object> args, String field, String value) {
        sql.append(" AND EXISTS (SELECT 1 FROM ").append(tagRelation()).append(" dt JOIN ").append(tagDictionary())
                .append(" t ON t.tenant_id=dt.tenant_id AND t.workspace_id=dt.workspace_id AND t.id=dt.tag_id WHERE ")
                .append(tagResourceJoin()).append(" AND ").append(field).append("=?)");
        args.add(value);
    }

    private static void appendCatalogFilter(StringBuilder sql, List<Object> args, String catalogId) {
        if (catalogId == null) return;
        sql.append("""
                 AND EXISTS (SELECT 1 FROM arte_article_location l
                 WHERE l.tenant_id=d.tenant_id AND l.workspace_id=d.workspace_id AND l.article_id=d.id AND l.folder_id=?)
                """);
        args.add(catalogId);
    }

    private static void appendWorkspaceFilters(StringBuilder sql, List<Object> args, List<Scope> filters) {
        if (!filters.isEmpty()) {
            sql.append(" AND (");
            for (int i = 0; i < filters.size(); i++) {
                if (i > 0) {
                    sql.append(" OR ");
                }
                sql.append("(d.tenant_id=? AND d.workspace_id=?)");
                args.add(filters.get(i).tenantId());
                args.add(filters.get(i).workspaceId());
            }
            sql.append(")");
        }
    }

    /**
     * 批量读取已授权文章对应修订的封面和摘要。
     */
    public List<Summary> withMetadata(List<Summary> articles) {
        if (articles.isEmpty()) {
            return articles;
        }
        String slots = String.join(",", Collections.nCopies(articles.size(), "(?,?,?,?)"));
        List<Object> args = new ArrayList<>(articles.size() * 4);
        for (Summary article : articles) {
            args.add(article.scope().tenantId());
            args.add(article.scope().workspaceId());
            args.add(article.articleId());
            args.add(article.revisionNo());
        }
        return jdbc.query("""
                SELECT article_id,metadata_snapshot FROM arte_article_revision
                WHERE (tenant_id,workspace_id,article_id,revision_no) IN (
                """ + slots + ")", result -> {
            Map<String, Metadata> metadataById = new HashMap<>();
            while (result.next()) {
                metadataById.put(result.getString("article_id"), metadata(result).metadata());
            }
            return articles.stream().map(article -> {
                Metadata metadata = metadataById.get(article.articleId());
                return metadata == null ? article : article.withMetadata(metadata);
            }).toList();
        }, args.toArray());
    }

    public void create(Target target, String title, String actor, String folderId, Instant now) {
        jdbc.update("""
                        INSERT INTO arte_article_document
                        (id,tenant_id,workspace_id,state,title,author_display,current_revision,version,created_by,updated_by,created_at,updated_at)
                        VALUES (?,?,?,'ACTIVE',?,?,1,1,?,?,?,?)
                        """, target.articleId(), target.scope().tenantId(), target.scope().workspaceId(), title,
                actor, actor, actor, Timestamp.from(now), Timestamp.from(now));
        jdbc.update("""
                INSERT INTO arte_article_location(tenant_id,workspace_id,article_id,folder_id,sort_rank,version,updated_at)
                VALUES(?,?,?,?,0,0,?)
                """, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), folderId, Timestamp.from(now));
    }

    public boolean advance(Target target, long expected, long revision, String title, String actor, Instant now) {
        return jdbc.update("""
                        UPDATE arte_article_document SET current_revision=?,title=?,updated_by=?,updated_at=?,version=version+1
                        WHERE tenant_id=? AND workspace_id=? AND id=? AND state='ACTIVE' AND version=?
                        """, revision, title, actor, Timestamp.from(now), target.scope().tenantId(),
                target.scope().workspaceId(), target.articleId(), expected) == 1;
    }

    public void addRevision(Target target, long revision, String title, Metadata metadata, String actor,
                            String origin, Long sourceRevision, ArticleDocumentCodec.Document content, Instant now) {
        insertRevision(target, revision, title, metadata, actor, origin,
                sourceRevision == null ? null : JSON.writeValueAsString(Map.of("revisionNo", sourceRevision)), content, now);
    }

    public void addCopiedRevision(Target target, Target source, long sourceRevision, String title, Metadata metadata,
                                  String actor, ArticleDocumentCodec.Document content, Instant now) {
        insertRevision(target, 1, title, metadata, actor, "COPY",
                JSON.writeValueAsString(Map.of("articleId", source.articleId(), "revisionNo", sourceRevision)), content, now);
    }

    private void insertRevision(Target target, long revision, String title, Metadata metadata, String actor,
                                String origin, String source, ArticleDocumentCodec.Document content, Instant now) {
        jdbc.update("""
                        INSERT INTO arte_article_revision
                        (tenant_id,workspace_id,article_id,revision_no,document_schema,digest_version,converter_version,
                         canonical_json,plain_text,content_digest,metadata_snapshot,origin_kind,origin_ref,created_by,created_at)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), revision,
                content.schemaVersion(), ArticleDocumentCodec.DIGEST_VERSION, ArticleDocumentCodec.CONVERTER_VERSION,
                content.json(), content.plainText(), content.digest(), writeRevisionMetadata(title, metadata),
                origin, source, actor, Timestamp.from(now));
        if (search != null) {
            long version = head(target.scope().tenantId(), target.articleId(), true).orElseThrow().view().articleVersion();
            search.dirty(Kind.PRIVATE, target.scope(), target.articleId(), version, now);
            search.notice(target, "REVISION", now);
        }
    }

    public Optional<RevisionData> revision(Target target, long revision) {
        return jdbc.query("SELECT * FROM arte_article_revision WHERE " + TARGET + "article_id=? AND revision_no=?",
                        (r, n) -> {
                            MetadataSnapshot snapshot = metadata(r);
                            return new RevisionData(new Revision(revisionSummary(r, snapshot.title(), List.of()), snapshot.metadata(),
                                    new DocumentInput(r.getString("document_schema"), r.getString("canonical_json"))),
                                    r.getString("content_digest"), r.getString("plain_text"));
                        }, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), revision)
                .stream().findFirst();
    }

    /**
     * 复核已固定的正式版本，无需把正文加载到回放线程。
     */
    public boolean matchesRevision(Target target, long revision, String digest, boolean current) {
        return !jdbc.queryForList("SELECT revision_no FROM arte_article_revision WHERE " + TARGET
                        + "article_id=? AND revision_no=? AND content_digest=?" + (current ? " FOR UPDATE" : ""),
                Long.class, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), revision, digest).isEmpty();
    }

    /**
     * 只核验当前仍属于本人的固定草稿内容及可选基准版本。
     */
    public boolean matchesDraft(Target target, String id, String actor, Long baseRevision, String digest, boolean current) {
        return matchesDraft(target, id, actor, baseRevision, digest, null, current);
    }

    public boolean matchesDraft(Target target, String id, String actor, Long baseRevision, String digest,
                                Long draftRevision, boolean current) {
        List<Object> args = new ArrayList<>(List.of(target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), id, actor, digest));
        if (baseRevision != null) {
            args.add(baseRevision);
        }
        if (draftRevision != null) args.add(draftRevision);
        return !jdbc.queryForList("SELECT draft_revision FROM arte_article_draft WHERE " + TARGET
                        + "article_id=? AND id=? AND subject_id=? AND state='EDITING' AND digest=?"
                        + (baseRevision == null ? "" : " AND base_revision=?") + (draftRevision == null ? "" : " AND draft_revision=?") + (current ? " FOR UPDATE" : ""),
                Long.class, args.toArray()).isEmpty();
    }

    public List<String> ids(Scope scope, String after, int limit) {
        return jdbc.queryForList("SELECT id FROM arte_article_document WHERE " + TARGET + "id>? ORDER BY id LIMIT ?",
                String.class, scope.tenantId(), scope.workspaceId(), after, limit);
    }

    public Set<String> keywordMatches(List<Summary> candidates, String keyword) {
        return keywordMatches(candidates, keyword, false);
    }

    public Set<String> titleMatches(List<Summary> candidates, String keyword) {
        return keywordMatches(candidates, keyword, true);
    }

    private Set<String> keywordMatches(List<Summary> candidates, String keyword, boolean titleOnly) {
        if (candidates.isEmpty()) {
            return Set.of();
        }
        List<Object> args = new ArrayList<>();
        args.add(keyword);
        if (!titleOnly) args.add(keyword);
        for (Summary article : candidates) {
            args.addAll(List.of(article.scope().tenantId(), article.scope().workspaceId(), article.articleId(), article.revisionNo()));
        }
        String slots = String.join(",", Collections.nCopies(candidates.size(), "(?,?,?,?)"));
        String textMatch = titleOnly ? "locate(lower(?),lower(d.title))>0"
                : "(locate(lower(?),lower(d.title))>0 OR locate(lower(?),lower(coalesce(r.plain_text,'')))>0)";
        return Set.copyOf(jdbc.queryForList("""
                SELECT d.id FROM arte_article_document d JOIN arte_article_revision r
                  ON r.tenant_id=d.tenant_id AND r.workspace_id=d.workspace_id AND r.article_id=d.id
                  AND r.revision_no=d.current_revision
                        WHERE d.state='ACTIVE' AND
                        """ + textMatch + " AND (d.tenant_id,d.workspace_id,d.id,d.current_revision) IN (" + slots + ")",
                String.class, args.toArray()));
    }

    /**
     * 参与关键词检索的一份固定修订。
     *
     * @param articleId 文章标识
     * @param revisionNo 文章正文修订号
     * @param title 文章标题或目标副本标题
     * @param bodyOffset 正文片段在检索文本中的起始偏移
     * @param excerpt 命中位置附近的正文片段
     */
    public record KeywordRevision(String articleId, long revisionNo, String title, int bodyOffset, String excerpt) {
    }

    public List<KeywordRevision> publicKeywords(Scope scope, List<ArticleDeliveryStore.Item> items, String keyword) {
        List<Object> args = new ArrayList<>(List.of(keyword, keyword, scope.tenantId(), scope.workspaceId()));
        for (ArticleDeliveryStore.Item item : items) {
            args.addAll(List.of(item.articleId(), item.revisionNo()));
        }
        String slots = String.join(",", Collections.nCopies(items.size(), "(?,?)"));
        return jdbc.query("""
                SELECT article_id,revision_no,metadata_snapshot,
                  locate(lower(?),lower(coalesce(plain_text,''))) AS matched_at,
                  substring(plain_text,greatest(1,locate(lower(?),lower(plain_text))-35),150) AS excerpt
                FROM arte_article_revision WHERE tenant_id=? AND workspace_id=? AND (article_id,revision_no) IN (
                """ + slots + ")", (row, position) -> new KeywordRevision(row.getString(1), row.getLong(2),
                metadata(row).title(), row.getInt("matched_at"), row.getString("excerpt")), args.toArray());
    }

    public List<RevisionSummary> history(Target target, long before, int limit) {
        List<RevisionSummary> rows = jdbc.query("""
                        SELECT revision_no,metadata_snapshot,origin_kind,created_by,created_at
                        FROM arte_article_revision WHERE tenant_id=? AND workspace_id=? AND article_id=? AND revision_no<?
                        ORDER BY revision_no DESC LIMIT ?
                        """, (r, n) -> revisionSummary(r, metadata(r).title(), List.of()), target.scope().tenantId(),
                target.scope().workspaceId(), target.articleId(), before, limit);
        if (rows.isEmpty()) {
            return rows;
        }
        HashMap<Long, List<String>> names = new java.util.HashMap<Long, List<String>>();
        jdbc.query("""
                        SELECT revision_no,name FROM arte_article_revision_checkpoint
                        WHERE tenant_id=? AND workspace_id=? AND article_id=? AND revision_no BETWEEN ? AND ?
                        ORDER BY created_at,id
                        """, (org.springframework.jdbc.core.RowCallbackHandler) r ->
                        names.computeIfAbsent(r.getLong("revision_no"), key -> new ArrayList<>()).add(r.getString("name")),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(),
                rows.getLast().revisionNo(), rows.getFirst().revisionNo());
        return rows.stream().map(row -> new RevisionSummary(row.revisionNo(), row.title(), row.origin(),
                row.createdBy(), row.createdAt(), List.copyOf(names.getOrDefault(row.revisionNo(), List.of())))).toList();
    }

    public void checkpoint(Target target, String id, long revision, String name, String actor, Instant now) {
        jdbc.update("""
                        INSERT INTO arte_article_revision_checkpoint
                        (id,tenant_id,workspace_id,article_id,revision_no,name,created_by,version,created_at,updated_at)
                        VALUES(?,?,?,?,?,?,?,0,?,?)
                        """, id, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(),
                revision, name, actor, Timestamp.from(now), Timestamp.from(now));
    }

    public void createDraft(Target target, String draftId, String actor, String instance, long baseVersion,
                            long baseRevision, ArticleDocumentCodec.Document content, Instant now) {
        jdbc.update("""
                        INSERT INTO arte_article_draft
                        (id,tenant_id,workspace_id,article_id,subject_id,editor_instance,base_revision,base_article_version,
                         draft_revision,document_schema,digest_version,canonical_json,digest,state,created_at,updated_at)
                        VALUES(?,?,?,?,?,?,?,?,0,?,?,?,?,'EDITING',?,?)
                        """, draftId, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), actor,
                instance, baseRevision, baseVersion, content.schemaVersion(), ArticleDocumentCodec.DIGEST_VERSION,
                content.json(), content.digest(), Timestamp.from(now), Timestamp.from(now));
    }

    public Optional<Draft> draft(Target target, String draftId, String actor, boolean lock) {
        return jdbc.query("SELECT * FROM arte_article_draft WHERE " + TARGET + "article_id=? AND id=? AND subject_id=?"
                                + (lock ? " FOR UPDATE" : ""), (r, n) -> new Draft(
                                draftReceipt(r, target.articleId()), r.getString("editor_instance"),
                                new DocumentInput(r.getString("document_schema"), r.getString("canonical_json"))),
                        target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), draftId, actor)
                .stream().findFirst();
    }

    public List<DraftSummary> drafts(Target target, String actor) {
        return jdbc.query("""
                        SELECT id,draft_revision,base_article_version,base_revision,state,updated_at
                        FROM arte_article_draft WHERE tenant_id=? AND workspace_id=? AND article_id=? AND subject_id=?
                          AND state='EDITING' ORDER BY updated_at DESC,id DESC LIMIT 50
                        """, (r, n) -> new DraftSummary(draftReceipt(r, target.articleId()), r.getTimestamp("updated_at").toInstant()),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), actor);
    }

    private static DraftReceipt draftReceipt(ResultSet row, String articleId) throws SQLException {
        return new DraftReceipt(articleId, row.getString("id"), row.getLong("draft_revision"),
                row.getLong("base_article_version"), row.getLong("base_revision"), row.getString("state"));
    }

    public boolean saveDraft(Target target, String draftId, String actor, String instance, long expected,
                             ArticleDocumentCodec.Document content, Instant now) {
        return jdbc.update("""
                        UPDATE arte_article_draft SET canonical_json=?,digest=?,document_schema=?,draft_revision=draft_revision+1,updated_at=?
                        WHERE tenant_id=? AND workspace_id=? AND article_id=? AND id=? AND subject_id=? AND editor_instance=?
                          AND draft_revision=? AND state='EDITING'
                        """, content.json(), content.digest(), content.schemaVersion(), Timestamp.from(now), target.scope().tenantId(),
                target.scope().workspaceId(), target.articleId(), draftId, actor, instance, expected) == 1;
    }

    public boolean finishDraft(Target target, String draftId, String actor, long expected, String state, Instant now) {
        return jdbc.update("""
                        UPDATE arte_article_draft SET state=?,draft_revision=draft_revision+1,updated_at=?
                        WHERE tenant_id=? AND workspace_id=? AND article_id=? AND id=? AND subject_id=?
                          AND draft_revision=? AND state='EDITING'
                        """, state, Timestamp.from(now), target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId(), draftId, actor, expected) == 1;
    }

    private MetadataSnapshot metadata(ResultSet result) throws SQLException {
        return readRevisionMetadata(result.getString("metadata_snapshot"));
    }

    public static String writeRevisionMetadata(String title, Metadata metadata) {
        return JSON.writeValueAsString(new MetadataSnapshot(title, metadata));
    }

    public static MetadataSnapshot readRevisionMetadata(String value) {
        JsonNode node = JSON.readTree(value);
        if (node.isString()) {
            node = JSON.readTree(node.asString()); // H2 JSON text binding
        }
        return JSON.treeToValue(node, MetadataSnapshot.class);
    }

    private static RevisionSummary revisionSummary(ResultSet r, String title, List<String> checkpointNames) throws SQLException {
        return new RevisionSummary(r.getLong("revision_no"), title, r.getString("origin_kind"),
                r.getString("created_by"), r.getTimestamp("created_at").toInstant(), checkpointNames);
    }

    private static Scope scope(ResultSet r) throws SQLException {
        return new Scope(r.getString("tenant_id"), r.getString("workspace_id"));
    }

    /**
     * 写入修订时固定的标题和元数据。
     *
     * @param title 文章标题或目标副本标题
     * @param metadata 文章标题之外的元数据
     */
    public record MetadataSnapshot(String title, Metadata metadata) {
    }
}
