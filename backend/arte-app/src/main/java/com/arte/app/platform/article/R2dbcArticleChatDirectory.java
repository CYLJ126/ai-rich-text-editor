package com.arte.app.platform.article;

import com.arte.ai.pojo.conversation.ConversationList;
import com.arte.article.contract.ArticleChatDirectory;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAiStore.DirectoryCursor;
import com.arte.article.infrastructure.ArticleAiStore.DirectoryRow;
import com.arte.core.utils.ContentDigests;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.BadSqlGrammarException;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.util.Locale;

import static com.arte.article.infrastructure.ArticleAiStore.directoryCursor;
import static com.arte.article.infrastructure.ArticleAiStore.directoryCursorScope;
import static com.arte.article.infrastructure.ArticleAiStore.directoryInstant;
import static com.arte.article.infrastructure.ArticleAiStore.directoryKey;
import static com.arte.article.infrastructure.ArticleAiStore.directoryPage;
import static com.arte.article.infrastructure.ArticleAiStore.directoryTitlePattern;
import static com.arte.article.infrastructure.ArticleAiStore.scopedId;

/**
 * 在文章授权快照中读取会话目录、活动元数据和待处理命令状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 04:25 ✾
 */
final class R2dbcArticleChatDirectory {
    private static final String FROM = """
            FROM arte_ai_conversation_metadata m
            JOIN arte_ai_conversation c ON c.id_key = m.id_key AND c.owner_key = m.owner_key
            LEFT JOIN arte_ai_chat_command pending ON pending.active_key = m.id_key
            WHERE m.owner_key = :owner AND m.active = TRUE AND m.purpose = 'CHAT'
            """;
    private static final String ARTICLE_ONLY = """
            AND EXISTS (SELECT 1 FROM arte_article_ai_conversation r WHERE r.tenant_id = :tenant
              AND r.workspace_id = :space AND r.subject_id = :subject AND r.article_id = :article
              AND r.conversation_id = m.conversation_id)
            """;
    private static final String ITEM = """
            SELECT m.*, CASE WHEN pending.active_key IS NOT NULL THEN 'PENDING'
              WHEN c.active_invocation IS NOT NULL THEN c.active_kind ELSE NULL END AS directory_execution
            """;

    private final DatabaseClient database;

    R2dbcArticleChatDirectory(DatabaseClient database) {
        this.database = database;
    }

    Mono<Boolean> hasCopiedHistory(String subject, Target target, String conversation) {
        return database.sql("""
                        SELECT 1 FROM arte_article_chat_history_copy h
                        JOIN arte_article_ai_conversation c ON c.id = h.link_id
                        WHERE h.link_id = :id AND c.article_id = :article
                        """).bind("id", scopedId(subject, target.scope(), conversation)).bind("article", target.articleId())
                .mapValue(Integer.class).one().hasElement()
                .onErrorResume(BadSqlGrammarException.class, failure ->
                        failure.getR2dbcException().getErrorCode() == 1146 ? Mono.just(false) : Mono.error(failure));
    }

    Mono<ConversationList.Page> page(String subject, ArticleChatDirectory.Page request) {
        var filter = Filter.of(subject, request.target(), request.title(), request.workspace());
        var query = request.page();
        return page(filter, query.pinned(), query.size(), directoryCursor(query.cursor(), directoryCursorScope(filter.key(), query.pinned())),
                false, query.includeTotal());
    }

    Mono<ConversationList.Window> window(String subject, ArticleChatDirectory.Window request) {
        var filter = Filter.of(subject, request.target(), request.title(), request.workspace());
        var query = request.window();
        return page(filter, true, 7, null, false, true).flatMap(pinned -> {
            String anchorId = query.anchorConversationId();
            Mono<DirectoryCursor> anchor = anchorId == null ? Mono.empty() : scoped(filter, "SELECT m.sort_micros ",
                    " AND m.pinned = FALSE AND m.conversation_id = :anchor").bind("anchor", anchorId).mapValue(Long.class).one()
                    .map(activity -> new DirectoryCursor(directoryCursorScope(filter.key(), false), activity, anchorId));
            return anchor.singleOptional().flatMap(position -> {
                DirectoryCursor cursor = position.orElse(null);
                int size = Math.min(query.normalSize(), 100 - pinned.records().size());
                return page(filter, false, size, cursor, true, true).map(normal -> new ConversationList.Window(pinned, normal,
                        cursor == null ? null : cursor.id(), anchorId != null && cursor == null));
            });
        });
    }

    private Mono<ConversationList.Page> page(Filter filter, boolean pinned, int size, DirectoryCursor cursor, boolean inclusive, boolean total) {
        String pinnedClause = " AND m.pinned = :pinned";
        Mono<Long> count = total ? scoped(filter, "SELECT COUNT(*) ", pinnedClause).bind("pinned", pinned).mapValue(Long.class).one()
                : Mono.empty();
        String after = cursor == null ? "" : """
                AND (m.sort_micros < :activity OR (m.sort_micros = :activity AND m.conversation_id %s :cursor))
                """.formatted(inclusive ? "<=" : "<");
        var base = scoped(filter, ITEM, pinnedClause + " " + after + " ORDER BY m.sort_micros DESC, m.conversation_id DESC LIMIT :size")
                .bind("pinned", pinned).bind("size", size + 1);
        var query = cursor == null ? base : base.bind("activity", cursor.activity()).bind("cursor", cursor.id());
        return count.singleOptional().flatMap(value -> query.map((row, metadata) -> item(row)).all().collectList()
                .map(rows -> directoryPage(rows, size, directoryCursorScope(filter.key(), pinned), value.orElse(null))));
    }

    private DatabaseClient.GenericExecuteSpec scoped(Filter filter, String selection, String suffix) {
        var target = filter.target();
        var scope = target.scope();
        var query = database.sql(selection + FROM + (filter.workspace() ? "" : ARTICLE_ONLY)
                        + (filter.title().isEmpty() ? "" : " AND LOWER(m.title) LIKE :title ESCAPE '!'") + suffix)
                .bind("owner", filter.owner());
        if (!filter.workspace()) {
            query = query.bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                    .bind("subject", filter.subject()).bind("article", target.articleId());
        }
        return filter.title().isEmpty() ? query : query.bind("title", directoryTitlePattern(filter.title()));
    }

    private static DirectoryRow item(Row row) {
        long activity = row.get("sort_micros", Long.class);
        var item = new ConversationList.Item(row.get("conversation_id", String.class), row.get("title", String.class),
                row.get("metadata_version", Long.class), Boolean.TRUE.equals(row.get("pinned", Boolean.class)),
                Boolean.TRUE.equals(row.get("title_manually_edited", Boolean.class)), Boolean.TRUE.equals(row.get("auto_title_resolved", Boolean.class)),
                row.get("preview_text", String.class), row.get("user_message_count", Long.class),
                directoryInstant(row.get("last_message_micros", Long.class)), directoryInstant(activity),
                directoryInstant(row.get("created_micros", Long.class)), Boolean.TRUE.equals(row.get("statistics_ready", Boolean.class)),
                row.get("directory_execution", String.class));
        return new DirectoryRow(item, activity);
    }

    /**
     * 同时限定会话归属、文章和标题匹配的目录查询条件。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 04:25 ✾
     */
    private record Filter(String subject, Target target, String title, String owner, String key, boolean workspace) {
        private static Filter of(String subject, Target target, String title, boolean workspace) {
            var scope = target.scope();
            String owner = ContentDigests.key(scope.tenantId(), scope.workspaceId(), subject);
            String normalized = title.toLowerCase(Locale.ROOT);
            String key = workspace ? ContentDigests.key("article-workspace-directory", owner, target.articleId(), normalized)
                    : directoryKey(owner, target.articleId(), normalized);
            return new Filter(subject, target, normalized, owner, key, workspace);
        }
    }
}
