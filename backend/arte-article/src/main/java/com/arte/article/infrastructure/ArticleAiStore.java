package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleAi.Operation;
import com.arte.article.contract.ArticleAi.SectionSummary;
import com.arte.article.contract.ArticleAi.Submit;
import com.arte.article.contract.ArticleChatProposal;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 保存文章与 AI 会话、调用和采纳操作的关联。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
public final class ArticleAiStore {

    private final JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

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
     */
    public record Plan(Submit request, ResourceVersionRef target, List<ResourceVersionRef> references,
                       String requestDigest, String preparedExecutionId, Instant deadline, String writingGuidance) {
        public Plan(Submit request, ResourceVersionRef target, List<ResourceVersionRef> references,
                    String requestDigest, String preparedExecutionId, Instant deadline) {
            this(request, target, references, requestDigest, preparedExecutionId, deadline, null);
        }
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
            return new Operation(key, invocationId, acceptedAt, plan.request().conversationId(), plan.request().task(), plan.request().selection());
        }
    }

    public ArticleAiStore(ArticlePersistenceContext context) {
        jdbc = new JdbcTemplate(context.dataSource());
        jdbc.queryForList("SELECT conversation_id FROM arte_article_ai_conversation WHERE 1=0");
        jdbc.queryForList("SELECT plan_json, invocation_id FROM arte_article_ai_operation WHERE 1=0");
        jdbc.queryForList("SELECT section_digest FROM arte_article_section_summary WHERE 1=0");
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
                proposalKey(subject, target, proposal), fixed.expiresAt().toEpochMilli(), json.writeValueAsString(fixed));
    }

    public Optional<ArticleChatProposal.Fixed> chatProposal(String subject, Target target, String proposal, boolean current) {
        long now = java.util.Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", Timestamp.class)).getTime();
        return jdbc.query("SELECT payload FROM arte_article_chat_proposal WHERE id=? AND expires_ms>?"
                                + (current ? " FOR UPDATE" : ""),
                        (r, n) -> json.readValue(r.getString(1), ArticleChatProposal.Fixed.class), proposalKey(subject, target, proposal), now)
                .stream().findFirst();
    }

    private static String proposalKey(String subject, Target target, String proposal) {
        return ContentDigests.key("article-chat-proposal-v1", subject, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), proposal);
    }

    public void link(String subject, Target target, String conversation, Instant now) {
        try {
            jdbc.update("""
                    INSERT INTO arte_article_ai_conversation (id,tenant_id,workspace_id,subject_id,article_id,conversation_id,created_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, id(subject, target.scope(), conversation), target.scope().tenantId(), target.scope().workspaceId(), subject, target.articleId(), conversation, Timestamp.from(now));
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

    public Optional<String> linkedArticle(String subject, Scope scope, String id, boolean current) {
        return jdbc.queryForList("""
                SELECT article_id FROM arte_article_ai_conversation WHERE id=?
                """ + (current ? " FOR UPDATE" : ""), String.class, id(subject, scope, id)).stream().findFirst();
    }

    public Optional<Row> operation(String subject, Scope scope, String key, boolean current) {
        return jdbc.query("""
                SELECT operation_key,request_digest,plan_json,invocation_id,accepted_at FROM arte_article_ai_operation WHERE id=?
                """ + (current ? " FOR UPDATE" : ""), (r, n) -> row(r), id(subject, scope, key)).stream().findFirst();
    }

    public void insert(String subject, String key, String digest, Plan plan, Instant now) {
        Target target = plan.request().target();
        jdbc.update("""
                        INSERT INTO arte_article_ai_operation (id,tenant_id,workspace_id,subject_id,article_id,operation_key,request_digest,plan_json,created_at)
                        VALUES (?,?,?,?,?,?,?,?,?)
                        """, id(subject, target.scope(), key), target.scope().tenantId(), target.scope().workspaceId(), subject,
                target.articleId(), key, digest, json.writeValueAsString(plan), Timestamp.from(now));
    }

    public void associate(String subject, Scope scope, String key, String invocation, Instant acceptedAt) {
        int updated = jdbc.update("""
                UPDATE arte_article_ai_operation SET invocation_id=?,accepted_at=? WHERE id=? AND invocation_id IS NULL
                """, invocation, Timestamp.from(acceptedAt), id(subject, scope, key));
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

    private Row row(ResultSet result) throws SQLException {
        Plan plan = json.readValue(result.getString("plan_json"), Plan.class);
        Timestamp accepted = result.getTimestamp("accepted_at");
        return new Row(result.getString("operation_key"), result.getString("request_digest"), plan,
                result.getString("invocation_id"), accepted == null ? null : accepted.toInstant());
    }

    private static String id(String subject, Scope scope, String key) {
        return ContentDigests.key(subject, scope.tenantId(), scope.workspaceId(), key);
    }
}
