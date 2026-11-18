package com.arte.article.transport;

import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleKnowledgeService;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.article.contract.ArticleOrganization.CollectionView;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.constant.McpRequestAttributes;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ResourceVersionRef;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.ai.mcp.annotation.context.McpSyncRequestContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 受权的新文章 MCP 查询和编辑预检。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:59 ✾
 */
@Service
@ConditionalOnProperty(name = {"arte.article.mcp.enabled", "arte.article.ai-writing.enabled", "arte.article.ai-context.enabled",
        "arte.ai-new.enabled", "arte.ai-new-execution.enabled"}, havingValue = "true")
public class ArticleKnowledgeMcpTools {

    private final ArticleActorResolver actors;
    private final ArticleKnowledgeService knowledge;

    public ArticleKnowledgeMcpTools(ArticleActorResolver actors, ArticleKnowledgeService knowledge) {
        this.actors = actors;
        this.knowledge = knowledge;
    }

    @McpTool(name = "article.v1.search", description = "在指定工作空间内搜索有权读取的文章")
    public ArticleKnowledgeService.SearchResults search(McpSyncRequestContext context,
                                                        @McpToolParam(description = "文章实际工作空间") Scope scope,
                                                        @McpToolParam(description = "关键词") String keyword,
                                                        @McpToolParam(description = "每页最多 20 条") int limit,
                                                        @McpToolParam(description = "上一页游标", required = false) String cursor) {
        return knowledge.search(actor(context), scope, keyword, cursor, limit);
    }

    @McpTool(name = "article.v1.read_version", description = "读取文章的固定正式版本或选区")
    public ArticleAiContextAdapter.Excerpt read(McpSyncRequestContext context,
                                                @McpToolParam(description = "文章实际工作空间") Scope scope,
                                                @McpToolParam(description = "正式版本及内容摘要") ResourceVersionRef reference) {
        if (reference.draftId() != null) {
            throw new IllegalArgumentException("MCP only reads formal revisions");
        }
        return knowledge.source(actor(context), scope, reference);
    }

    @McpTool(name = "article.v1.list_collections", description = "按权限分页读取工作空间的知识集合")
    public PageResult<CollectionView> collections(McpSyncRequestContext context,
                                                  @McpToolParam(description = "集合实际工作空间") Scope scope,
                                                  @McpToolParam(description = "从 1 开始的页号") long page,
                                                  @McpToolParam(description = "每页最多 20 条") int size) {
        return knowledge.collections(actor(context), scope, page, size);
    }

    @McpTool(name = "article.v1.prepare_edit", description = "校验文章修改并返回确认摘要和影响节点")
    public Prepared prepare(McpSyncRequestContext context, @McpToolParam(description = "固定版本与有界树操作") ArticleEditPlan plan) {
        ArticleEditPlan.Preview preview = knowledge.preview(actor(context), plan);
        return new Prepared(preview.confirmationDigest(), preview.candidateDigest(), preview.affectedNodes());
    }

    public record Prepared(String confirmationDigest, String candidateDigest, List<String> affectedNodes) {
    }

    private TrustedActor actor(McpSyncRequestContext context) {
        Object authenticated = context == null || context.transportContext() == null ? null
                : context.transportContext().get(McpRequestAttributes.AUTHENTICATED_REQUEST);
        return actors.authenticatedActor(authenticated instanceof Authentication authentication ? authentication : null);
    }
}
