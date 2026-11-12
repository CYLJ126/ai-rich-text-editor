package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.arte.article.infrastructure.ArticleCollaborationStore.*;

/**
 * 文章附件持久化层操作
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
    private final JdbcTemplate jdbc;

    public ArticleAttachmentStore(ArticlePersistenceContext context) {
        jdbc = new JdbcTemplate(context.dataSource());
    }

    public record Row(Attachment view, String owner) {
    }

    public record Stored(String name, String mediaType, long size, String digest, byte[] payload, String storage) {
    }

    public record StorageTask(String id, String state) {
    }

    public record Reference(String nodeId, String attachmentId, String nodeType) {
    }

    public Optional<Row> get(String tenant, String id, boolean current) {
        return jdbc.query("SELECT " + HEAD + " FROM arte_article_attachment WHERE tenant_id=? AND id=?" + lock(current),
                METADATA, tenant, id).stream().findFirst();
    }

    public void create(Attachment attachment, String owner, Instant now) {
        jdbc.update("""
                        INSERT INTO arte_article_attachment(id,tenant_id,workspace_id,owner_id,file_name,media_type,byte_size,
                        digest,state,version,expires_at,created_at) VALUES(?,?,?,?,?,?,?,?,'UPLOADING',0,?,?)
                        """, attachment.id(), attachment.scope().tenantId(), attachment.scope().workspaceId(), owner,
                attachment.name(), attachment.mediaType(), attachment.size(), attachment.digest(),
                timestamp(attachment.expiresAt()), timestamp(now));
    }

    public boolean ready(Scope scope, String id, byte[] payload, Instant retentionDeadline, boolean external) {
        return jdbc.update("UPDATE arte_article_attachment SET state='READY',version=version+1,payload=?,expires_at=?,storage_state=? WHERE "
                        + SCOPE + "id=? AND state='UPLOADING' AND version=0", payload, timestamp(retentionDeadline), external ? "PENDING" : "LOCAL",
                scope.tenantId(), scope.workspaceId(), id) == 1;
    }

    public boolean referenced(String id) {
        return !jdbc.queryForList("SELECT attachment_id FROM arte_article_attachment_link WHERE attachment_id=? LIMIT 1 FOR UPDATE",
                String.class, id).isEmpty();
    }

    public boolean retire(Scope scope, String id, long expected, Instant now, String actor) {
        return jdbc.update("""
                UPDATE arte_article_attachment SET state='RETIRED',version=version+1,payload=NULL,retired_at=?,retired_by=?,
                   storage_retry_at=CASE WHEN storage_state IN ('PENDING','EXTERNAL') THEN ? ELSE NULL END,
                   storage_state=CASE WHEN storage_state IN ('PENDING','EXTERNAL') THEN 'DELETE_PENDING' ELSE 'LOCAL' END
                WHERE tenant_id=? AND workspace_id=? AND id=? AND version=? AND state IN ('READY','UPLOADING')
                """, timestamp(now), actor, timestamp(now.plusSeconds(120)), scope.tenantId(), scope.workspaceId(), id, expected) == 1;
    }

    public List<StorageTask> storageTasks(Instant now) {
        return jdbc.query("""
                SELECT id,storage_state FROM arte_article_attachment WHERE storage_state IN ('PENDING','DELETE_PENDING')
                AND (storage_retry_at IS NULL OR storage_retry_at<=?) ORDER BY storage_retry_at,id LIMIT 4
                """, (row, index) -> new StorageTask(row.getString(1), row.getString(2)), timestamp(now));
    }

    public Optional<Stored> lockStorage(StorageTask task) {
        return jdbc.query("""
                SELECT file_name,media_type,byte_size,digest,payload,storage_state FROM arte_article_attachment
                WHERE id=? AND storage_state=? FOR UPDATE
                """, ArticleAttachmentStore::stored, task.id(), task.state()).stream().findFirst();
    }

    public void finishStorage(StorageTask task) {
        jdbc.update("UPDATE arte_article_attachment SET storage_state=?,payload=NULL,storage_retry_at=NULL WHERE id=? AND storage_state=?",
                task.state().equals("PENDING") ? "EXTERNAL" : "LOCAL", task.id(), task.state());
    }

    public void retryStorage(StorageTask task, Instant next) {
        jdbc.update("UPDATE arte_article_attachment SET storage_retry_at=? WHERE id=? AND storage_state=?",
                timestamp(next), task.id(), task.state());
    }

    public List<Row> expired(Instant now) {
        return jdbc.query("SELECT " + HEAD + " FROM arte_article_attachment a WHERE a.state IN ('UPLOADING','READY') "
                + "AND a.expires_at<=? AND NOT EXISTS (SELECT 1 FROM arte_article_attachment_link l WHERE l.attachment_id=a.id) "
                + "ORDER BY a.expires_at,a.id LIMIT 30", METADATA, timestamp(now));
    }

    public Optional<Stored> bytes(Scope scope, String id) {
        return jdbc.query("SELECT file_name,media_type,byte_size,digest,payload,storage_state FROM arte_article_attachment WHERE "
                        + SCOPE + "id=? AND state='READY'", ArticleAttachmentStore::stored, scope.tenantId(), scope.workspaceId(), id)
                .stream().findFirst();
    }

    private static Stored stored(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Stored(row.getString(1), row.getString(2), row.getLong(3), row.getString(4), row.getBytes(5), row.getString(6));
    }

    public boolean contains(Target target, String kind, String reference, long version, String attachment, boolean current) {
        return !jdbc.queryForList("SELECT attachment_id FROM arte_article_attachment_link WHERE " + SCOPE
                        + "article_id=? AND reference_kind=? AND reference_id=? AND reference_version=? AND attachment_id=? LIMIT 1"
                        + lock(current), String.class, target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId(), kind, reference, version, attachment).isEmpty();
    }

    public void link(Target target, String kind, String reference, long version, Reference attachment) {
        jdbc.update("""
                        INSERT INTO arte_article_attachment_link(tenant_id,workspace_id,article_id,attachment_id,
                        reference_kind,reference_id,reference_version,node_id) VALUES(?,?,?,?,?,?,?,?)
                        """, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), attachment.attachmentId(),
                kind, reference, version, attachment.nodeId());
    }
}
