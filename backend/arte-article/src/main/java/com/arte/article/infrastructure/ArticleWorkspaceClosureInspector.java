package com.arte.article.infrastructure;

import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.ClosureBlocker;
import com.arte.core.pojo.workspace.ClosureOperation;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.workspace.ClosureWorkStore;
import com.arte.core.spi.workspace.WorkspaceClosureInspector;
import com.arte.core.spi.workspace.WorkspaceStore;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 保留型关闭的文章检查，仅报告实际数据和可证明的阻塞。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
public final class ArticleWorkspaceClosureInspector implements WorkspaceClosureInspector {

    private static final String WHERE = " WHERE tenant_id=? AND workspace_id=?";
    private final JdbcTemplate jdbc;

    public ArticleWorkspaceClosureInspector(ArticlePersistenceContext context) {
        jdbc = new JdbcTemplate(context.dataSource());
    }

    @Override
    public String domain() {
        return "article";
    }

    @Override
    public Inspection inspect(Scope scope) {
        try {
            for (String table : List.of("folder", "location", "revision_checkpoint", "collection", "collection_item",
                    "tag", "document_tag", "access_restriction_subject", "share_rule", "share_rule_exclusion",
                    "share_rule_grant", "folder_membership", "personal", "attachment_link", "comment_thread",
                    "delivery_item", "delivery_asset", "delivery_policy", "link_session", "search_work", "notice")) {
                jdbc.queryForList("SELECT 1 FROM arte_article_" + table + " WHERE 1=0");
            }
            Map<String, Long> retained = Map.of(
                    "articles", count("document", scope, ""),
                    "revisions", count("revision", scope, ""),
                    "drafts", count("draft", scope, ""),
                    "comments", count("comment", scope, ""),
                    "attachments", count("attachment", scope, " AND state='READY'"),
                    "deliveries", count("delivery", scope, ""));
            List<ClosureBlocker> blockers = new ArrayList<>();
            if (count("attachment", scope, " AND state='UPLOADING'") > 0) {
                blockers.add(blocker("UPLOAD_IN_PROGRESS", true));
            }
            if (count("attachment", scope, " AND storage_state IN ('PENDING','DELETE_PENDING')") > 0) {
                blockers.add(blocker("ATTACHMENT_STORAGE_PENDING", true));
            }
            long pending = count("export", scope, " AND state='PENDING'")
                    + count("share_job", scope, " AND state='PENDING'")
                    + count("search_scope", scope, " AND state='BUILDING'")
                    + count("search_work", scope, " AND state IN ('PENDING','RUNNING')")
                    + candidateCount(scope, " AND c.state='PENDING'");
            if (pending > 0) {
                blockers.add(blocker("ARTICLE_TASK_PENDING", true));
            }
            if (count("attachment", scope, " AND state NOT IN ('UPLOADING','READY','RETIRED')") > 0
                    || count("attachment", scope, " AND storage_state NOT IN ('LOCAL','PENDING','EXTERNAL','DELETE_PENDING')") > 0
                    || count("export", scope, " AND state NOT IN ('PENDING','READY','DENIED','FAILED','CANCELLED')") > 0
                    || count("share_job", scope, " AND state NOT IN ('PENDING','SHARED','SKIPPED','FAILED','CANCELLED')") > 0
                    || count("search_scope", scope, " AND state NOT IN ('READY','BUILDING','PAUSED','FAILED','CANCELLED')") > 0
                    || count("search_work", scope, " AND state NOT IN ('PENDING','RUNNING','DONE','FAILED','CANCELLED')") > 0
                    || candidateCount(scope, " AND c.state NOT IN ('PENDING','APPLIED','NEEDS_CONFIRMATION','FAILED','CANCELLED')") > 0) {
                blockers.add(blocker("ARTICLE_TASK_STATE_UNKNOWN", false));
            }
            return new Inspection(blockers, retained);
        } catch (DataAccessException failure) {
            return new Inspection(List.of(blocker("ARTICLE_AUTHORITY_UNAVAILABLE", false)), Map.of());
        }
    }

    private long candidateCount(Scope scope, String filter) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM arte_article_delivery_candidate c
                JOIN arte_article_delivery d ON d.id=c.delivery_id
                WHERE d.tenant_id=? AND d.workspace_id=?
                """ + filter, Long.class, scope.tenantId(), scope.workspaceId());
    }

    private long count(String table, Scope scope, String filter) {
        return jdbc.queryForObject("SELECT count(*) FROM arte_article_" + table + WHERE + filter,
                Long.class, scope.tenantId(), scope.workspaceId());
    }

    private ClosureBlocker blocker(String code, boolean retryable) {
        return new ClosureBlocker(domain(), "retention", code, retryable);
    }

    /**
     * 已进入关闭的空间可以结束可取消的任务，字节迁移仍等待对象存储确认。
     */
    public static final class Cleanup {
        private final JdbcTemplate jdbc;
        private final PublicTransactionRunner tx;
        private final WorkspaceStore workspaces;
        private final ClosureWorkStore closures;

        public Cleanup(ArticlePersistenceContext context, WorkspaceStore workspaces, ClosureWorkStore closures) {
            jdbc = new JdbcTemplate(context.dataSource());
            tx = context.transactions();
            this.workspaces = workspaces;
            this.closures = closures;
        }

        @Scheduled(initialDelay = 6000, fixedDelay = 5000)
        public void poll() {
            if (closures == null || !closures.ready()) {
                return;
            }
            List<ClosureOperation> operations = tx.readOnly(() -> closures.listUnfinished(new PageQuery(1, 25)).records());
            for (ClosureOperation operation : operations) {
                tx.required(() -> {
                    Scope scope = operation.scope();
                    if (workspaces.find(scope).filter(workspace -> workspace.state() == WorkspaceStateEnum.CLOSING).isPresent()) {
                        cancel(scope);
                    }
                    return null;
                });
            }
        }

        private void cancel(Scope scope) {
            jdbc.update("""
                    UPDATE arte_article_attachment SET state='RETIRED',version=version+1,
                      retired_at=?,retired_by='system:workspace-closure'
                    WHERE tenant_id=? AND workspace_id=? AND state='UPLOADING' AND storage_state='LOCAL'
                    """, Timestamp.from(Instant.now()), scope.tenantId(), scope.workspaceId());
            for (String table : List.of("export", "share_job")) {
                jdbc.update("UPDATE arte_article_" + table + " SET state='CANCELLED'" + WHERE + " AND state='PENDING'",
                        scope.tenantId(), scope.workspaceId());
            }
            jdbc.update("""
                    UPDATE arte_article_delivery_candidate SET state='CANCELLED'
                    WHERE state='PENDING' AND delivery_id IN
                      (SELECT id FROM arte_article_delivery WHERE tenant_id=? AND workspace_id=?)
                    """, scope.tenantId(), scope.workspaceId());
            jdbc.update("UPDATE arte_article_search_work SET state='CANCELLED',lease_until=NULL" + WHERE
                    + " AND state IN ('PENDING','RUNNING','FAILED')", scope.tenantId(), scope.workspaceId());
            jdbc.update("""
                    UPDATE arte_article_search_scope SET state='CANCELLED',version=version+1,build_generation=NULL,lease_until=NULL
                    WHERE tenant_id=? AND workspace_id=? AND state IN ('BUILDING','PAUSED','FAILED')
                    """, scope.tenantId(), scope.workspaceId());
        }
    }
}
