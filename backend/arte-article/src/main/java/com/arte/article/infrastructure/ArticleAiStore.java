package com.arte.article.infrastructure;

import com.arte.ai.api.entry.ActionConfigurations;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.conversation.ConversationList;
import com.arte.article.contract.ArticleAi.Operation;
import com.arte.article.contract.ArticleAi.Submit;
import com.arte.article.contract.ArticleChatProposal;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * 文章 AI 操作、固定资料试用和会话目录的数据库记录格式。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
public final class ArticleAiStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ArticleAiStore() {
    }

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

    public static String templateSourceKey(String subject, String sourceId) {
        return ContentDigests.key("article-ai-template-source", subject, sourceId);
    }

    public static String preparationKey(String subject, Target target, String prepareId) {
        return ContentDigests.key("article-ai-preparation", subject, target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId(), prepareId);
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

    public static String encodeChatHistoryCopy(ArticleChatProposal.HistoryCopy copy) {
        return JSON.writeValueAsString(copy);
    }

    public static ArticleChatProposal.HistoryCopy decodeChatHistoryCopy(String body) {
        return JSON.readValue(body, ArticleChatProposal.HistoryCopy.class);
    }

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

    public static String scopedId(String subject, Scope scope, String key) {
        return ContentDigests.key(subject, scope.tenantId(), scope.workspaceId(), key);
    }
}
