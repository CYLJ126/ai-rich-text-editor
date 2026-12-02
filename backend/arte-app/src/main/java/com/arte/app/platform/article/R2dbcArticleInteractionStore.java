package com.arte.app.platform.article;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleCollaboration.Anchor;
import com.arte.article.contract.ArticleCollaboration.Comment;
import com.arte.article.contract.ArticleCollaboration.ThreadView;
import com.arte.article.contract.ArticleOrganization.Personal;
import com.arte.article.contract.ArticleSearch.Notice;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.PageQuery;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.changedOne;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;

/**
 * 在已授权的文章事务内读写个人阅读状态、批注、回复及事件序号视图。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:40 ✾
 */
final class R2dbcArticleInteractionStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcArticleInteractionStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    Mono<Personal> personal(Target target, String subject, boolean current) {
        return scoped(target, """
                        SELECT read_at, favorite_at FROM arte_article_personal
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND subject_id = :subject
                        """ + (current ? " FOR UPDATE" : "")).bind("subject", subject).map((row, metadata) ->
                        new Personal(target.articleId(), row.get("read_at", Instant.class), row.get("favorite_at", Instant.class)))
                .one().defaultIfEmpty(new Personal(target.articleId(), null, null));
    }

    Mono<Void> savePersonal(Target target, String subject, Personal value) {
        DatabaseClient.GenericExecuteSpec write = scoped(target, """
                        INSERT INTO arte_article_personal (tenant_id, workspace_id, article_id, subject_id, read_at, favorite_at)
                        VALUES (:tenant, :space, :article, :subject, :read, :favorite)
                        ON DUPLICATE KEY UPDATE read_at = :read, favorite_at = :favorite
                        """).bind("subject", subject);
        write = value.readAt() == null ? write.bindNull("read", Instant.class) : write.bind("read", value.readAt());
        return (value.favoriteAt() == null ? write.bindNull("favorite", Instant.class) : write.bind("favorite", value.favoriteAt())).then();
    }

    Mono<Void> insertDiscussionComment(Target target, Comment comment) {
        return changedOne(scoped(target, """
                INSERT INTO arte_article_comment (id, tenant_id, workspace_id, article_id, thread_id, author_id, body, state,
                    version, created_at, updated_at)
                VALUES (:comment, :tenant, :space, :article, :thread, :author, :body, 'ACTIVE', 0, :now, :now)
                """).bind("comment", comment.id()).bind("thread", comment.threadId()).bind("author", comment.author())
                .bind("body", comment.body()).bind("now", comment.createdAt()));
    }

    Mono<ThreadView> bumpDiscussionThread(ThreadView old, Anchor anchor, String state) {
        long version = old.version() + 1;
        ArticleContracts.version(version);
        ThreadView next = new ThreadView(old.id(), old.target(), anchor, old.creator(), state, false, version, old.createdAt());
        return changedOne(scoped(old.target(), """
                UPDATE arte_article_comment_thread SET state = :state, anchor_json = :anchor, version = :next
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :thread AND version = :expected
                """).bind("state", state).bind("anchor", json.write(anchor)).bind("next", version).bind("thread", old.id())
                .bind("expected", old.version())).thenReturn(next);
    }

    Mono<Comment> discussionComment(Target target, String thread, String comment) {
        return scoped(target, """
                        SELECT id, thread_id, author_id, body, state, version, created_at, updated_at FROM arte_article_comment
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND thread_id = :thread
                          AND id = :comment FOR UPDATE
                        """).bind("thread", thread).bind("comment", comment)
                .map((row, metadata) -> comment(row)).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Void> insertThread(Target target, ThreadView thread) {
        return changedOne(scoped(target, """
                INSERT INTO arte_article_comment_thread (id, tenant_id, workspace_id, article_id, anchor_json, creator, state, version, created_at)
                VALUES (:thread, :tenant, :space, :article, :anchor, :subject, 'OPEN', 0, :now)
                """).bind("thread", thread.id()).bind("anchor", json.write(thread.anchor())).bind("subject", thread.creator()).bind("now", thread.createdAt()));
    }

    Mono<Void> updateComment(Target target, Comment next, long expected) {
        return changedOne(scoped(target, """
                UPDATE arte_article_comment SET body = :body, state = :state, version = :next, updated_at = :now
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                  AND thread_id = :thread AND id = :comment AND state = 'ACTIVE' AND version = :expected
                """).bind("body", next.body()).bind("state", next.state()).bind("next", next.version()).bind("now", next.updatedAt())
                .bind("thread", next.threadId()).bind("comment", next.id()).bind("expected", expected));
    }

    Mono<ThreadView> thread(Target target, String threadId, boolean lock) {
        if (!lock) {
            ArticleContracts.resourceId(threadId);
        }
        return scoped(target, """
                        SELECT id, anchor_json, creator, state, version, created_at FROM arte_article_comment_thread
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :thread
                          AND state <> 'DELETED'
                        """ + (lock ? " FOR UPDATE" : " FOR SHARE")).bind("thread", threadId).map((row, metadata) -> threadRow(target, row)).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private ThreadView threadRow(Target target, Row row) {
        return new ThreadView(row.get("id", String.class), target, json.read(row.get("anchor_json", String.class), Anchor.class),
                row.get("creator", String.class), row.get("state", String.class), false, row.get("version", Long.class), row.get("created_at", Instant.class));
    }

    Mono<DiscussionRevision> discussionRevision(Target target) {
        return scoped(target, """
                        SELECT r.revision_no, r.canonical_json FROM arte_article_document d
                        JOIN arte_article_revision r ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id
                            AND r.article_id = d.id AND r.revision_no = d.current_revision
                        WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article FOR SHARE
                        """).map((row, metadata) -> new DiscussionRevision(row.get("revision_no", Long.class), row.get("canonical_json", String.class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<List<ThreadView>> discussionThreads(Target target, PageQuery page, String selectedThreadId) {
        if (selectedThreadId != null) {
            return thread(target, selectedThreadId, false).map(List::of);
        }
        return scoped(target, """
                        SELECT id, anchor_json, creator, state, version, created_at FROM arte_article_comment_thread
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND state <> 'DELETED'
                        ORDER BY created_at, id LIMIT :limit OFFSET :offset FOR SHARE
                        """).bind("limit", page.size()).bind("offset", (page.current() - 1) * page.size())
                .map((row, metadata) -> threadRow(target, row)).all().collectList();
    }

    Mono<Map<String, List<Comment>>> discussionComments(Target target, List<ThreadView> threads) {
        if (threads.isEmpty()) {
            return Mono.just(Map.of());
        }
        return scoped(target, """
                        SELECT id, thread_id, author_id, body, state, version, created_at, updated_at FROM (
                            SELECT id, thread_id, author_id, body, state, version, created_at, updated_at,
                                   ROW_NUMBER() OVER (PARTITION BY thread_id ORDER BY created_at, id) AS position_in_thread
                            FROM arte_article_comment WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                              AND thread_id IN (:threads) AND state = 'ACTIVE'
                        ) discussion_comment WHERE position_in_thread <= 50 ORDER BY thread_id, position_in_thread
                        """).bind("threads", threads.stream().map(ThreadView::id).toList()).map((row, metadata) -> comment(row)).all()
                .collect(HashMap::new, (result, comment) ->
                        result.computeIfAbsent(comment.threadId(), ignored -> new ArrayList<>()).add(comment));
    }

    private static Comment comment(Row row) {
        return new Comment(row.get("id", String.class), row.get("thread_id", String.class), row.get("author_id", String.class),
                row.get("body", String.class), row.get("state", String.class), row.get("version", Long.class),
                row.get("created_at", Instant.class), row.get("updated_at", Instant.class));
    }

    Mono<List<Comment>> replies(Target target, PageQuery page, String threadId) {
        return scoped(target, """
                        SELECT id, thread_id, author_id, body, state, version, created_at, updated_at FROM arte_article_comment
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND thread_id = :thread
                          AND state = 'ACTIVE' ORDER BY created_at, id LIMIT :limit OFFSET :offset FOR SHARE
                        """).bind("thread", threadId).bind("limit", page.size()).bind("offset", (page.current() - 1) * page.size())
                        .map((row, metadata) -> comment(row)).all().collectList();
    }

    Mono<Long> latestNotice(Target target) {
        return scoped(target, """
                                SELECT COALESCE(MAX(sequence_no), 0) FROM arte_article_notice
                                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                                """).mapValue(Long.class).one();
    }

    Mono<List<Notice>> notices(Target target, long after) {
        return scoped(target, """
                            SELECT sequence_no, kind, created_at FROM arte_article_notice
                            WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND sequence_no > :after
                            ORDER BY sequence_no LIMIT 50
                            """).bind("after", after).map((row, metadata) -> new Notice(row.get("sequence_no", Long.class),
                            row.get("kind", String.class), row.get("created_at", Instant.class))).all()
                    .collectList();
    }

    /**
     * 批注锚点校对使用的文章正文及其修订号。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:07 ✾
     */
    record DiscussionRevision(long number, String canonical) { }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }
}
