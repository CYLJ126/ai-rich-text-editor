package com.arte.article.infrastructure;

import com.arte.ainew.api.entry.ActionConfigurations;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.conversation.ConversationList;
import com.arte.article.contract.ArticleAi.Operation;
import com.arte.article.contract.ArticleAi.SectionSummary;
import com.arte.article.contract.ArticleAi.Submit;
import com.arte.article.contract.ArticleChatDirectory;
import com.arte.article.contract.ArticleChatProposal;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/**
 * 保存文章与 AI 会话、调用和采纳操作的关联。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
public final class ArticleAiStore {

    private final JdbcTemplate jdbc;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * 恢复 AI 操作所需的固定请求和输入版本。
     *
     * @param request             恢复原操作使用的固定请求
     * @param target              本次操作的目标文章或资源
     * @param references          参与本次操作的固定资料引用
     * @param requestDigest       用于校验重试内容的请求摘要
     * @param preparedExecutionId 准备阶段绑定的 AI 执行标识
     * @param deadline            操作的截止时间
     * @param writingGuidance     原调用固定的写作约定
     * @param prepared           结构化任务的准备信息
     * @param selectedAction     新操作固定的动作版本，旧操作从请求任务恢复原版本
     */
    public record Plan(Submit request, ResourceVersionRef target, List<ResourceVersionRef> references,
                       String requestDigest, String preparedExecutionId, Instant deadline, String writingGuidance,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Prepared prepared,
                       @JsonInclude(JsonInclude.Include.NON_NULL) DefinitionRef selectedAction) {
        public Plan(Submit request, ResourceVersionRef target, List<ResourceVersionRef> references,
                    String requestDigest, String preparedExecutionId, Instant deadline, String writingGuidance, Prepared prepared) {
            this(request, target, references, requestDigest, preparedExecutionId, deadline, writingGuidance, prepared, null);
        }

        public Plan(Submit request, ResourceVersionRef target, List<ResourceVersionRef> references,
                    String requestDigest, String preparedExecutionId, Instant deadline, String writingGuidance) {
            this(request, target, references, requestDigest, preparedExecutionId, deadline, writingGuidance, null);
        }

        public DefinitionRef action() {
            if (prepared != null) {
                return prepared.action().definitionRef();
            }
            if (selectedAction != null) {
                return selectedAction;
            }
            return request.task() == null ? null : request.task().action();
        }

        public Plan(Submit request, ResourceVersionRef target, List<ResourceVersionRef> references,
                    String requestDigest, String preparedExecutionId, Instant deadline) {
            this(request, target, references, requestDigest, preparedExecutionId, deadline, null);
        }
    }

    public record Prepared(String prepareId, Instant expiresAt, ActionConfigurations.Active action,
                           String contentDigest) {
    }

    /**
     * 持久化的文章 AI 操作及其受理状态。
     *
     * @param key          定位记录或恢复原操作所用的键
     * @param digest       内容或原操作的校验摘要
     * @param plan         已固定的编辑、调用或维护计划
     * @param invocationId AI 调用标识
     * @param acceptedAt   操作受理时间
     */
    public record Row(String key, String digest, Plan plan, String invocationId, Instant acceptedAt) {
        public Operation view() {
            return new Operation(key, invocationId, acceptedAt, plan.request().conversationId(), plan.request().task(), plan.request().selection(),
                    plan.prepared() == null ? null : plan.prepared().action());
        }
    }

    public ArticleAiStore(ArticlePersistenceContext context) {
        this(context, true);
    }

    public ArticleAiStore(ArticlePersistenceContext context, boolean verifySchema) {
        jdbc = new JdbcTemplate(context.dataSource());
        if (verifySchema) {
            jdbc.queryForList("SELECT conversation_id FROM arte_article_ai_conversation WHERE 1=0");
            jdbc.queryForList("SELECT plan_json, invocation_id FROM arte_article_ai_operation WHERE 1=0");
            jdbc.queryForList("SELECT section_digest FROM arte_article_section_summary WHERE 1=0");
        }
    }

    public void verifyActionPreparationSchema() {
        jdbc.queryForList("SELECT plan_json FROM arte_article_ai_preparation WHERE 1=0");
    }

    public void savePreparation(String subject, Plan plan, Instant now) {
        insertPreparation(preparationKey(subject, plan.request().target(), plan.prepared().prepareId()),
                plan.prepared().expiresAt(), plan, now);
    }

    public record TemplateSource(Target target, com.arte.article.contract.ArticleAi.Selection selection,
                                 ResourceVersionRef selected, ResourceVersionRef before, ResourceVersionRef after,
                                 List<ResourceVersionRef> references, String title, Instant expiresAt) {
        public TemplateSource withTitle(String value) {
            return new TemplateSource(target, selection, selected, before, after, references, value, expiresAt);
        }

        public List<ResourceVersionRef> fixedReferences() {
            var refs = new ArrayList<>(references);
            refs.add(selected);
            if (before != null) refs.add(before);
            if (after != null) refs.add(after);
            return refs.stream().distinct().toList();
        }
    }

    public void saveTemplateSource(String subject, String sourceId, TemplateSource source, Instant now) {
        insertPreparation(templateSourceKey(subject, sourceId), source.expiresAt(), source, now);
    }

    public Optional<TemplateSource> templateSource(String subject, String sourceId, Instant now) {
        return jdbc.query("SELECT plan_json FROM arte_article_ai_preparation WHERE id = ? AND expires_ms > ?",
                (r, n) -> decodeTemplateSource(r.getString(1)), templateSourceKey(subject, sourceId), now.toEpochMilli())
                .stream().findFirst();
    }

    public static String templateSourceKey(String subject, String sourceId) {
        return ContentDigests.key("article-ai-template-source", subject, sourceId);
    }

    private void insertPreparation(String key, Instant expiry, Object plan, Instant now) {
        var expired = jdbc.queryForList("""
                SELECT id FROM arte_article_ai_preparation WHERE expires_ms <= ? ORDER BY expires_ms, id LIMIT 32
                """, String.class, now.toEpochMilli());
        if (!expired.isEmpty()) {
            jdbc.batchUpdate("DELETE FROM arte_article_ai_preparation WHERE id = ? AND expires_ms <= ?",
                    expired.stream().map(id -> new Object[]{id, now.toEpochMilli()}).toList());
        }
        jdbc.update("INSERT INTO arte_article_ai_preparation (id, expires_ms, plan_json) VALUES (?,?,?)",
                key, expiry.toEpochMilli(),
                JSON.writeValueAsString(plan));
    }

    public Optional<Plan> preparation(String subject, Target target, String prepareId) {
        return jdbc.query("SELECT plan_json FROM arte_article_ai_preparation WHERE id = ?",
                (r, n) -> decodePlan(r.getString(1)), preparationKey(subject, target, prepareId)).stream().findFirst();
    }

    public static String preparationKey(String subject, Target target, String prepareId) {
        return ContentDigests.key("article-ai-preparation", subject, target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId(), prepareId);
    }

    public void verifyChatProposalSchema() {
        jdbc.queryForList("SELECT id,expires_ms,payload FROM arte_article_chat_proposal WHERE 1=0");
    }

    public void saveChatProposal(String subject, Target target, String proposal, ArticleChatProposal.Fixed fixed) {
        long now = java.util.Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class))
                .getTime();
        var expired = jdbc.queryForList("SELECT id FROM arte_article_chat_proposal WHERE expires_ms<=? ORDER BY expires_ms,id LIMIT 16",
                String.class, now);
        for (String expiredId : expired)
            jdbc.update("DELETE FROM arte_article_chat_proposal WHERE id=? AND expires_ms<=?", expiredId, now);
        jdbc.update("INSERT INTO arte_article_chat_proposal (id,expires_ms,payload) VALUES (?,?,?)",
                proposalKey(subject, target, proposal), fixed.expiresAt().toEpochMilli(), encodeChatProposal(fixed));
    }

    public Optional<ArticleChatProposal.Fixed> chatProposal(String subject, Target target, String proposal, boolean current) {
        long now = java.util.Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class)).getTime();
        return jdbc.query("SELECT payload FROM arte_article_chat_proposal WHERE id=? AND expires_ms>?"
                                + (current ? " FOR UPDATE" : ""),
                        (r, n) -> decodeChatProposal(r.getString(1)), proposalKey(subject, target, proposal), now)
                .stream().findFirst();
    }

    public static String proposalKey(String subject, Target target, String proposal) {
        return ContentDigests.key("article-chat-proposal-v1", subject, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), proposal);
    }

    public static String encodeChatProposal(ArticleChatProposal.Fixed fixed) {
        return JSON.writeValueAsString(fixed);
    }

    public static ArticleChatProposal.Fixed decodeChatProposal(String body) {
        return JSON.readValue(body, ArticleChatProposal.Fixed.class);
    }

    public void link(String subject, Target target, String conversation, Instant now) {
        try {
            jdbc.update("""
                    INSERT INTO arte_article_ai_conversation (id,tenant_id,workspace_id,subject_id,article_id,conversation_id,created_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, scopedId(subject, target.scope(), conversation), target.scope().tenantId(), target.scope().workspaceId(), subject, target.articleId(), conversation, Timestamp.from(now));
        } catch (DuplicateKeyException failure) {
            if (!linkedArticle(subject, target.scope(), conversation, true).filter(target.articleId()::equals).isPresent()) {
                throw failure;
            }
        }
    }

    public List<String> conversations(String subject, Target target) {
        return jdbc.queryForList("""
                SELECT conversation_id FROM arte_article_ai_conversation
                WHERE tenant_id=? AND workspace_id=? AND subject_id=? AND article_id=?
                ORDER BY created_at DESC,conversation_id DESC LIMIT 50
                """, String.class, target.scope().tenantId(), target.scope().workspaceId(), subject, target.articleId());
    }

    public void requireConversationTransaction() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))
            throw new IllegalStateException("Article association requires the conversation transaction");
    }

    private static final String DIRECTORY_FROM = """
            FROM arte_article_ai_conversation r
            JOIN arte_ai_conversation_metadata m ON m.owner_key=? AND m.conversation_id=r.conversation_id
            JOIN arte_ai_conversation c ON c.id_key=m.id_key AND c.owner_key=m.owner_key
            LEFT JOIN arte_ai_chat_command pending ON pending.active_key=m.id_key
            WHERE r.tenant_id=? AND r.workspace_id=? AND r.subject_id=? AND r.article_id=?
              AND m.active=true
            """;

    /**
     * 文章会话目录的游标位置和过滤范围。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 04:25 ✾
     */
    public record DirectoryCursor(String scope, long activity, String id) {
    }

    /**
     * 文章会话列表项及用于精确排序的活动微秒值。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 04:25 ✾
     */
    public record DirectoryRow(ConversationList.Item item, long activity) {
    }

    public static Instant directoryInstant(Long micros) {
        return micros == null ? null : Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000),
                Math.floorMod(micros, 1_000_000) * 1000);
    }

    private static DirectoryRow directoryRow(ResultSet result, int ignored) throws SQLException {
        var item = new ConversationList.Item(result.getString("conversation_id"), result.getString("title"),
                result.getLong("metadata_version"), result.getBoolean("pinned"), result.getBoolean("title_manually_edited"),
                result.getBoolean("auto_title_resolved"), result.getString("preview_text"), result.getObject("user_message_count", Long.class),
                directoryInstant(result.getObject("last_message_micros", Long.class)), directoryInstant(result.getLong("sort_micros")),
                directoryInstant(result.getLong("created_micros")), result.getBoolean("statistics_ready"),
                result.getString("directory_execution"));
        return new DirectoryRow(item, result.getLong("sort_micros"));
    }

    private static final String DIRECTORY_SELECT = """
            SELECT m.*, CASE WHEN pending.active_key IS NOT NULL THEN 'PENDING'
              WHEN c.active_invocation IS NOT NULL THEN c.active_kind ELSE NULL END AS directory_execution
            """;

    private record DirectoryFilter(String sql, List<Object> arguments, String key) {
    }

    private DirectoryFilter filter(String subject, Target target, String title) {
        var scope = target.scope();
        String owner = ContentDigests.key(scope.tenantId(), scope.workspaceId(), subject);
        String normalized = title.toLowerCase(Locale.ROOT);
        var parameters = new ArrayList<Object>(List.of(owner, scope.tenantId(), scope.workspaceId(), subject, target.articleId()));
        if (!normalized.isEmpty())
            parameters.add(directoryTitlePattern(normalized));
        return new DirectoryFilter(DIRECTORY_FROM + (normalized.isEmpty() ? "" : " AND LOWER(m.title) LIKE ? ESCAPE '!'"),
                parameters, directoryKey(owner, target.articleId(), normalized));
    }

    public static String directoryTitlePattern(String normalized) {
        return "%" + normalized.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    public static String directoryKey(String owner, String article, String normalized) {
        return ContentDigests.key("article-directory", owner, article, normalized);
    }

    public static DirectoryCursor directoryCursor(String raw, String expectedScope) {
        if (raw == null) return null;
        try {
            var cursor = JSON.readValue(Base64.getUrlDecoder().decode(raw), DirectoryCursor.class);
            ContractChecks.id(cursor.id(), "conversationId");
            ContractChecks.require(cursor.scope().equals(expectedScope), "Directory cursor scope changed");
            return cursor;
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("Invalid article conversation cursor", exception);
        }
    }

    public static String directoryCursorScope(String filterKey, boolean pinned) {
        return ContentDigests.key(filterKey, Boolean.toString(pinned));
    }

    private ConversationList.Page directoryPage(DirectoryFilter filter, boolean pinned, int size, DirectoryCursor cursor,
                                                boolean inclusive, boolean total) {
        var parameters = new ArrayList<>(filter.arguments());
        parameters.add(pinned);
        String sql = filter.sql() + " AND m.pinned=?";
        Long count = total ? jdbc.queryForObject("SELECT COUNT(*) " + sql, Long.class, parameters.toArray()) : null;
        if (cursor != null) {
            sql += " AND (m.sort_micros<? OR (m.sort_micros=? AND m.conversation_id" + (inclusive ? "<=" : "<") + "?))";
            parameters.add(cursor.activity());
            parameters.add(cursor.activity());
            parameters.add(cursor.id());
        }
        parameters.add(size + 1);
        var rows = jdbc.query(DIRECTORY_SELECT + sql + " ORDER BY m.sort_micros DESC,m.conversation_id DESC LIMIT ?",
                ArticleAiStore::directoryRow, parameters.toArray());
        return directoryPage(rows, size, directoryCursorScope(filter.key(), pinned), count);
    }

    public static ConversationList.Page directoryPage(List<DirectoryRow> rows, int size, String cursorScope, Long count) {
        boolean more = rows.size() > size;
        var page = more ? rows.subList(0, size) : rows;
        String next = null;
        if (more) {
            var last = page.getLast();
            next = Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.writeValueAsBytes(
                    new DirectoryCursor(cursorScope, last.activity(), last.item().conversationId())));
        }
        return new ConversationList.Page(page.stream().map(DirectoryRow::item).toList(), next, more, count);
    }

    public ConversationList.Page publicPage(String subject, ArticleChatDirectory.Page request) {
        var filter = filter(subject, request.target(), request.title());
        var query = request.page();
        return directoryPage(filter, query.pinned(), query.size(),
                directoryCursor(query.cursor(), directoryCursorScope(filter.key(), query.pinned())), false, query.includeTotal());
    }

    public ConversationList.Window publicWindow(String subject, ArticleChatDirectory.Window request) {
        var filter = filter(subject, request.target(), request.title());
        var query = request.window();
        var pinned = directoryPage(filter, true, 7, null, false, true);
        DirectoryRow anchor = null;
        if (query.anchorConversationId() != null) {
            var parameters = new ArrayList<>(filter.arguments());
            parameters.add(query.anchorConversationId());
            anchor = jdbc.query(DIRECTORY_SELECT + filter.sql() + " AND m.pinned=false AND m.conversation_id=?",
                    ArticleAiStore::directoryRow, parameters.toArray()).stream().findFirst().orElse(null);
        }
        var cursor = anchor == null ? null : new DirectoryCursor(directoryCursorScope(filter.key(), false), anchor.activity(), anchor.item().conversationId());
        var normal = directoryPage(filter, false, Math.min(query.normalSize(), 100 - pinned.records().size()), cursor, true, true);
        return new ConversationList.Window(pinned, normal, cursor == null ? null : cursor.id(),
                query.anchorConversationId() != null && cursor == null);
    }

    public Optional<String> linkedArticle(String subject, Scope scope, String id, boolean current) {
        return jdbc.queryForList("""
                SELECT article_id FROM arte_article_ai_conversation WHERE id=?
                """ + (current ? " FOR UPDATE" : ""), String.class, scopedId(subject, scope, id)).stream().findFirst();
    }

    public Optional<Row> operation(String subject, Scope scope, String key, boolean current) {
        return jdbc.query("""
                SELECT operation_key,request_digest,plan_json,invocation_id,accepted_at FROM arte_article_ai_operation WHERE id=?
                """ + (current ? " FOR UPDATE" : ""), (r, n) -> row(r), scopedId(subject, scope, key)).stream().findFirst();
    }

    public void insert(String subject, String key, String digest, Plan plan, Instant now) {
        Target target = plan.request().target();
        jdbc.update("""
                        INSERT INTO arte_article_ai_operation (id,tenant_id,workspace_id,subject_id,article_id,operation_key,request_digest,plan_json,created_at)
                        VALUES (?,?,?,?,?,?,?,?,?)
                        """, scopedId(subject, target.scope(), key), target.scope().tenantId(), target.scope().workspaceId(), subject,
                target.articleId(), key, digest, encodePlan(plan), Timestamp.from(now));
    }

    public void associate(String subject, Scope scope, String key, String invocation, Instant acceptedAt) {
        int updated = jdbc.update("""
                UPDATE arte_article_ai_operation SET invocation_id=?,accepted_at=? WHERE id=? AND invocation_id IS NULL
                """, invocation, Timestamp.from(acceptedAt), scopedId(subject, scope, key));
        if (updated == 0 && operation(subject, scope, key, true).filter(row -> invocation.equals(row.invocationId())).isEmpty()) {
            throw new IllegalStateException("Article AI acceptance mismatch");
        }
    }

    public List<Row> operations(String subject, Target target) {
        return jdbc.query("""
                SELECT operation_key,plan_json,request_digest,invocation_id,accepted_at FROM arte_article_ai_operation
                WHERE tenant_id=? AND workspace_id=? AND subject_id=? AND article_id=?
                ORDER BY created_at DESC,id DESC LIMIT 40
                """, (r, n) -> row(r), target.scope().tenantId(), target.scope().workspaceId(), subject, target.articleId());
    }

    public Optional<Row> invocation(String subject, Target target, String invocation) {
        return jdbc.query("""
                        SELECT operation_key,plan_json,request_digest,invocation_id,accepted_at FROM arte_article_ai_operation
                        WHERE tenant_id=? AND workspace_id=? AND subject_id=? AND article_id=? AND invocation_id=?
                        """, (r, n) -> row(r), target.scope().tenantId(), target.scope().workspaceId(), subject, target.articleId(), invocation)
                .stream().findFirst();
    }

    public Optional<SectionSummary> section(Target target, String heading, long atRevision) {
        return jdbc.query("""
                        SELECT revision_no,section_digest,summary FROM arte_article_section_summary
                        WHERE tenant_id=? AND workspace_id=? AND article_id=? AND heading_id=? AND revision_no<=?
                        ORDER BY revision_no DESC LIMIT 1
                        """, (row, n) -> new SectionSummary(heading, row.getLong("revision_no"), row.getString("section_digest"),
                        row.getString("summary"), false), target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId(), heading, atRevision).stream().findFirst();
    }

    public void saveSection(Target target, SectionSummary section, Instant now) {
        int updated = jdbc.update("""
                        UPDATE arte_article_section_summary SET section_digest=?,summary=?,updated_at=?
                        WHERE tenant_id=? AND workspace_id=? AND article_id=? AND heading_id=? AND revision_no=?
                        """, section.sectionDigest(), section.summary(), Timestamp.from(now), target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId(), section.headingId(), section.revisionNo());
        if (updated == 0) {
            jdbc.update("""
                            INSERT INTO arte_article_section_summary
                                (article_id,tenant_id,workspace_id,heading_id,revision_no,section_digest,summary,updated_at)
                            VALUES (?,?,?,?,?,?,?,?)
                            """, target.articleId(), target.scope().tenantId(), target.scope().workspaceId(), section.headingId(), section.revisionNo(),
                    section.sectionDigest(), section.summary(), Timestamp.from(now));
        }
    }

    public static Plan decodePlan(String body) {
        return JSON.readValue(body, Plan.class);
    }

    public static String encodePlan(Plan plan) {
        return JSON.writeValueAsString(plan);
    }

    public static TemplateSource decodeTemplateSource(String body) {
        return JSON.readValue(body, TemplateSource.class);
    }

    public static String encodeTemplateSource(TemplateSource source) {
        return JSON.writeValueAsString(source);
    }

    private Row row(ResultSet result) throws SQLException {
        Plan plan = decodePlan(result.getString("plan_json"));
        Timestamp accepted = result.getTimestamp("accepted_at");
        return new Row(result.getString("operation_key"), result.getString("request_digest"), plan,
                result.getString("invocation_id"), accepted == null ? null : accepted.toInstant());
    }

    public static String scopedId(String subject, Scope scope, String key) {
        return ContentDigests.key(subject, scope.tenantId(), scope.workspaceId(), key);
    }
}
