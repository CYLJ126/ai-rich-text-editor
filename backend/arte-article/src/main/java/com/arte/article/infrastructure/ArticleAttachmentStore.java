package com.arte.article.infrastructure;

import com.arte.article.infrastructure.ArticleSql.Row;
import com.arte.article.infrastructure.ArticleSql.RowMapper;
import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.arte.article.infrastructure.ArticleCollaborationStore.*;

/**
 * 保存附件元数据、正文引用和存储任务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleAttachmentStore {

    private static final String SCOPE = "tenant_id=? AND workspace_id=? AND ";
    private static final String HEAD = "id,tenant_id,workspace_id,owner_id,file_name,media_type,byte_size,digest,state,version,expires_at";
    private static final RowMapper<Row> METADATA = (row, index) -> new Row(new Attachment(
            new Scope(row.getString("tenant_id"), row.getString("workspace_id")), row.getString("id"),
            row.getString("file_name"), row.getString("media_type"), row.getLong("byte_size"), row.getString("digest"),
            row.getString("state"), row.getLong("version"), time(row, "expires_at")), row.getString("owner_id"));
    private final ArticleSql database;

    public ArticleAttachmentStore(ArticlePersistenceContext context) {
        database = context.sql();
    }

    /**
     * 附件元数据及其存储和引用状态。
     *
     * @param view  当前记录对调用方可见的业务信息
     * @param owner 维护责任人或记录所属主体
     */
    public record Row(Attachment view, String owner) {
    }

    /**
     * 已写入私有存储的附件。
     *
     * @param name      用于显示的名称
     * @param mediaType 附件或导出产物的媒体类型
     * @param size      每页条数或文件字节大小
     * @param digest    内容或原操作的校验摘要
     * @param payload   本次处理的原始正文或文件数据
     * @param storage   附件存储位置或存储标识
     */
    public record Stored(String name, String mediaType, long size, String digest, byte[] payload, String storage) {
    }

    public record Content(String name, String mediaType, long size, String digest, String storage) {
    }

    public record Part(String digest, byte[] payload) {
    }

    /**
     * 需要后台处理的附件存储任务。
     *
     * @param id 当前记录的标识
     * @param state 当前处理状态
     */
    public record StorageTask(String id, String state) {
    }

    /**
     * 正文或草稿中的附件引用。
     *
     * @param nodeId 正文中稳定的节点标识
     * @param attachmentId 附件标识
     * @param nodeType 正文节点类型
     */
    public record Reference(String nodeId, String attachmentId, String nodeType) {
    }

    public Optional<Row> get(String tenant, String id, boolean current) {
        return database.query("SELECT " + HEAD + " FROM arte_article_attachment WHERE tenant_id=? AND id=?" + lock(current),
                METADATA, tenant, id).stream().findFirst();
    }

    public void create(Attachment attachment, String owner, Instant now) {
        database.update("""
                        INSERT INTO arte_article_attachment(id,tenant_id,workspace_id,owner_id,file_name,media_type,byte_size,
                        digest,state,version,expires_at,created_at) VALUES(?,?,?,?,?,?,?,?,'UPLOADING',0,?,?)
                        """, attachment.id(), attachment.scope().tenantId(), attachment.scope().workspaceId(), owner,
                attachment.name(), attachment.mediaType(), attachment.size(), attachment.digest(),
                timestamp(attachment.expiresAt()), timestamp(now));
    }

    public boolean ready(Scope scope, String id, byte[] payload, Instant retentionDeadline, boolean external) {
        return ready(scope, id, payload, null, null, retentionDeadline, external ? "PENDING" : "LOCAL");
    }

    public boolean ready(Scope scope, String id, byte[] payload, String digest, Instant retentionDeadline, boolean external) {
        return ready(scope, id, payload, (long) payload.length, digest, retentionDeadline, external ? "PENDING" : "LOCAL");
    }

    public boolean readyParts(Scope scope, String id, Instant retentionDeadline, boolean external) {
        return ready(scope, id, null, null, null, retentionDeadline, external ? "PENDING_PARTS" : "LOCAL_PARTS");
    }

    private boolean ready(Scope scope, String id, byte[] payload, Long size, String digest, Instant retentionDeadline, String storage) {
        return database.update("UPDATE arte_article_attachment SET state='READY',version=version+1,payload=?,"
                        + "byte_size=COALESCE(?,byte_size),digest=COALESCE(?,digest),expires_at=?,storage_state=? WHERE "
                        + SCOPE + "id=? AND state='UPLOADING' AND version=0", payload, size, digest, timestamp(retentionDeadline), storage,
                scope.tenantId(), scope.workspaceId(), id) == 1;
    }

    public void appendPart(String id, int part, String digest, byte[] bytes) {
        database.update("INSERT INTO arte_article_attachment_part(attachment_id,part_no,digest,payload) VALUES(?,?,?,?)",
                id, part, digest, bytes);
    }

    public Optional<Part> part(String id, int part) {
        return database.query("SELECT digest,payload FROM arte_article_attachment_part WHERE attachment_id=? AND part_no=?",
                (row, index) -> new Part(row.getString(1), row.getBytes(2)), id, part).stream().findFirst();
    }

    public Optional<String> externalPartDigest(String id, int part) {
        return database.queryForList("SELECT digest FROM arte_article_attachment_part WHERE attachment_id=? AND part_no=? AND payload IS NULL",
                String.class, id, part).stream().findFirst();
    }

    public Optional<Content> content(Scope scope, String id) {
        return database.query("SELECT file_name,media_type,byte_size,digest,storage_state FROM arte_article_attachment WHERE "
                        + SCOPE + "id=? AND state='READY'", (row, index) -> new Content(row.getString(1), row.getString(2),
                        row.getLong(3), row.getString(4), row.getString(5)), scope.tenantId(), scope.workspaceId(), id)
                .stream().findFirst();
    }

    private void deleteParts(String id) {
        database.update("DELETE FROM arte_article_attachment_part WHERE attachment_id=?", id);
    }

    public boolean referenced(String id) {
        return !database.queryForList("SELECT attachment_id FROM arte_article_attachment_link WHERE attachment_id=? LIMIT 1 FOR UPDATE",
                String.class, id).isEmpty();
    }

    public boolean retire(Scope scope, String id, long expected, Instant now, String actor) {
        boolean parts = content(scope, id).map(item -> item.storage().endsWith("_PARTS")).orElse(false);
        boolean updated = database.update("""
                UPDATE arte_article_attachment SET state='RETIRED',version=version+1,payload=NULL,retired_at=?,retired_by=?,
                   storage_retry_at=CASE WHEN storage_state IN ('PENDING','EXTERNAL','PENDING_PARTS','EXTERNAL_PARTS') THEN ? ELSE NULL END,
                   storage_state=CASE WHEN storage_state IN ('PENDING','EXTERNAL') THEN 'DELETE_PENDING'
                                      WHEN storage_state IN ('PENDING_PARTS','EXTERNAL_PARTS') THEN 'DELETE_PARTS' ELSE 'LOCAL' END
                WHERE tenant_id=? AND workspace_id=? AND id=? AND version=? AND state IN ('READY','UPLOADING')
                """, timestamp(now), actor, timestamp(now.plusSeconds(120)), scope.tenantId(), scope.workspaceId(), id, expected) == 1;
        if (updated && parts) deleteParts(id);
        return updated;
    }

    public Optional<Stored> bytes(Scope scope, String id) {
        return database.query("SELECT file_name,media_type,byte_size,digest,payload,storage_state FROM arte_article_attachment WHERE "
                        + SCOPE + "id=? AND state='READY'", ArticleAttachmentStore::stored, scope.tenantId(), scope.workspaceId(), id)
                .stream().findFirst();
    }

    private static Stored stored(ArticleSql.Row row, int index) {
        return new Stored(row.getString(1), row.getString(2), row.getLong(3), row.getString(4), row.getBytes(5), row.getString(6));
    }

    public boolean contains(Target target, String kind, String reference, long version, String attachment, boolean current) {
        return !database.queryForList("SELECT attachment_id FROM arte_article_attachment_link WHERE " + SCOPE
                        + "article_id=? AND reference_kind=? AND reference_id=? AND reference_version=? AND attachment_id=? LIMIT 1"
                        + lock(current), String.class, target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId(), kind, reference, version, attachment).isEmpty();
    }

    public void link(Target target, String kind, String reference, long version, Reference attachment) {
        database.update("""
                        INSERT INTO arte_article_attachment_link(tenant_id,workspace_id,article_id,attachment_id,
                        reference_kind,reference_id,reference_version,node_id) VALUES(?,?,?,?,?,?,?,?)
                        """, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), attachment.attachmentId(),
                kind, reference, version, attachment.nodeId());
    }

    public boolean canvasReferenced(Target target, String attachment) {
        return Boolean.TRUE.equals(database.queryForObject("SELECT EXISTS(SELECT 1 FROM arte_article_attachment_link WHERE "
                        + SCOPE + "article_id=? AND attachment_id=? AND reference_kind IN ('CANVAS_DRAFT','CANVAS_VERSION'))",
                Boolean.class, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), attachment));
    }

    public void clearCanvasLinks(Target target, String kind, String reference, Long keepVersion) {
        String sql = "DELETE FROM arte_article_attachment_link WHERE " + SCOPE + "article_id=? AND reference_kind=? AND reference_id=?";
        if (keepVersion == null) {
            database.update(sql, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), kind, reference);
        } else {
            database.update(sql + " AND reference_version<>?", target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), kind, reference, keepVersion);
        }
    }
}
