package com.arte.article.transport;

import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleKnowledgeService;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.CollectionView;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.constant.McpRequestAttributes;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.ResourceVersionRef;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.ai.mcp.annotation.context.McpAsyncRequestContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;

import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.CAPABILITY_NOT_READY;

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

    private final ArticleWritingQueries queries;
    private final ArticleAiContextAdapter.ReactiveSources sources;
    private final ArticleRevisionCommands revisions;
    private final boolean searchEnabled;
    private final boolean organizationEnabled;

    public ArticleKnowledgeMcpTools(ArticleWritingQueries queries, ArticleAiContextAdapter.ReactiveSources sources,
                                    ArticleRevisionCommands revisions,
                                    @Value("${arte.article.search.enabled:false}") boolean searchEnabled,
                                    @Value("${arte.article.organization.enabled:false}") boolean organizationEnabled) {
        this.queries = queries;
        this.sources = sources;
        this.revisions = revisions;
        this.searchEnabled = searchEnabled;
        this.organizationEnabled = organizationEnabled;
    }

    @McpTool(name = "article.v1.search", description = "在指定工作空间内搜索有权读取的文章")
    public Mono<ArticleKnowledgeService.SearchResults> search(McpAsyncRequestContext context,
                                                        @McpToolParam(description = "文章实际工作空间") Scope scope,
                                                        @McpToolParam(description = "关键词") String keyword,
                                                        @McpToolParam(description = "每页最多 20 条") int limit,
                                                        @McpToolParam(description = "上一页游标", required = false) String cursor) {
        return Mono.defer(() -> {
            var auth = authentication(context);
            if (limit < 1 || limit > 20) throw new IllegalArgumentException("Search limit must be 1..20");
            if (!searchEnabled) throw new ArticleFailure(CAPABILITY_NOT_READY);
            return queries.knowledgeSearch(auth, scope, keyword, cursor, limit);
        });
    }

    @McpTool(name = "article.v1.read_version", description = "读取文章的固定正式版本或选区")
    public Mono<ArticleAiContextAdapter.Excerpt> read(McpAsyncRequestContext context,
                                                @McpToolParam(description = "文章实际工作空间") Scope scope,
                                                @McpToolParam(description = "正式版本及内容摘要") ResourceVersionRef reference) {
        return Mono.defer(() -> {
            var auth = authentication(context);
            if (reference.draftId() != null) {
                throw new IllegalArgumentException("MCP only reads formal revisions");
            }
            return sources.preview(auth, scope, reference);
        });
    }

    @McpTool(name = "article.v1.list_collections", description = "按权限分页读取工作空间的知识集合")
    public Mono<PageResult<CollectionView>> collections(McpAsyncRequestContext context,
                                                  @McpToolParam(description = "集合实际工作空间") Scope scope,
                                                  @McpToolParam(description = "从 1 开始的页号") long page,
                                                  @McpToolParam(description = "每页最多 20 条") int size) {
        return Mono.defer(() -> {
            var auth = authentication(context);
            if (size < 1 || size > 20) throw new IllegalArgumentException("Collection page size must be 1..20");
            if (!organizationEnabled) throw new ArticleFailure(CAPABILITY_NOT_READY);
            return queries.collections(auth, scope, new PageQuery(page, size), false);
        });
    }

    @McpTool(name = "article.v1.prepare_edit", description = "校验文章修改并返回确认摘要和影响节点")
    public Mono<Prepared> prepare(McpAsyncRequestContext context, @McpToolParam(description = "固定版本与有界树操作") ArticleEditPlan plan) {
        return Mono.defer(() -> revisions.previewEditPlan(authentication(context), plan))
                .map(preview -> new Prepared(preview.confirmationDigest(), preview.candidateDigest(), preview.affectedNodes()));
    }

    public record Prepared(String confirmationDigest, String candidateDigest, List<String> affectedNodes) {
    }

    private Authentication authentication(McpAsyncRequestContext context) {
        Object authenticated = context == null || context.transportContext() == null ? null
                : context.transportContext().get(McpRequestAttributes.AUTHENTICATED_REQUEST);
        if (!(authenticated instanceof Authentication authentication) || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken)
            throw new AccessDeniedException("Missing authentication");
        return authentication;
    }
}
