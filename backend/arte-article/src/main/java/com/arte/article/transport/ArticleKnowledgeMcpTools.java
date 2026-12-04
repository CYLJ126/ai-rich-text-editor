package com.arte.article.transport;

import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleKnowledgeService;
import com.arte.article.contract.ArticleEditPlan;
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
import org.springframework.ai.mcp.annotation.context.McpModernRequestContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Mono;

import java.util.List;


/**
 * 受权的新文章 MCP 查询和编辑预检。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:59 ✾
 */
@Service
@ConditionalOnProperty(name = "spring.ai.mcp.server.enabled", havingValue = "true")
public class ArticleKnowledgeMcpTools {

    private final ArticleWritingQueries queries;
    private final ArticleAiContextAdapter.ReactiveSources sources;
    private final ArticleRevisionCommands revisions;

    public ArticleKnowledgeMcpTools(ArticleWritingQueries queries, ArticleAiContextAdapter.ReactiveSources sources,
                                    ArticleRevisionCommands revisions) {
        this.queries = queries;
        this.sources = sources;
        this.revisions = revisions;
    }

    @McpTool(name = "article.v1.search", description = "在指定工作空间内搜索有权读取的文章")
    public Mono<ArticleKnowledgeService.SearchResults> search(McpModernRequestContext context,
                                                        @McpToolParam(description = "文章实际工作空间") Scope scope,
                                                        @McpToolParam(description = "关键词") String keyword,
                                                        @McpToolParam(description = "每页最多 20 条") int limit,
                                                        @McpToolParam(description = "上一页游标", required = false) String cursor) {
        return Mono.defer(() -> {
            var auth = authentication(context);
            if (limit < 1 || limit > 20) throw new IllegalArgumentException("Search limit must be 1..20");
            return queries.knowledgeSearch(auth, scope, keyword, cursor, limit)
                    .delayUntil(result -> requireDelivery(context, auth, scope,
                            result.items().stream().map(hit -> hit.reference().resourceId()).toList()));
        });
    }

    @McpTool(name = "article.v1.read_version", description = "读取文章的固定正式版本或选区")
    public Mono<ArticleAiContextAdapter.Excerpt> read(McpModernRequestContext context,
                                                @McpToolParam(description = "文章实际工作空间") Scope scope,
                                                @McpToolParam(description = "正式版本及内容摘要") ResourceVersionRef reference) {
        return Mono.defer(() -> {
            var auth = authentication(context);
            if (reference.draftId() != null) {
                throw new IllegalArgumentException("MCP only reads formal revisions");
            }
            return sources.preview(auth, scope, reference)
                    .delayUntil(ignored -> requireDelivery(context, auth, scope, List.of(reference.resourceId())));
        });
    }

    @McpTool(name = "article.v1.list_collections", description = "按权限分页读取工作空间的知识集合")
    public Mono<PageResult<CollectionView>> collections(McpModernRequestContext context,
                                                  @McpToolParam(description = "集合实际工作空间") Scope scope,
                                                  @McpToolParam(description = "从 1 开始的页号") long page,
                                                  @McpToolParam(description = "每页最多 20 条") int size) {
        return Mono.defer(() -> {
            var auth = authentication(context);
            if (size < 1 || size > 20) throw new IllegalArgumentException("Collection page size must be 1..20");
            var query = new PageQuery(page, size);
            // 集合总数包含当前页之外的资源，复核会话后用当前权限重新投影整页和总数。
            return queries.collections(auth, scope, query, false).flatMap(ignored ->
                    recheckSession(context).then(Mono.defer(() -> queries.collections(auth, scope, query, false))));
        });
    }

    @McpTool(name = "article.v1.prepare_edit", description = "校验文章修改并返回确认摘要和影响节点")
    public Mono<Prepared> prepare(McpModernRequestContext context, @McpToolParam(description = "固定版本与有界树操作") ArticleEditPlan plan) {
        return Mono.defer(() -> {
            var auth = authentication(context);
            return revisions.previewEditPlan(auth, plan)
                    .map(preview -> new Prepared(preview.confirmationDigest(), preview.candidateDigest(), preview.affectedNodes()))
                    .delayUntil(ignored -> requireDelivery(context, auth, plan.target().scope(), List.of(plan.target().articleId())));
        });
    }

    public record Prepared(String confirmationDigest, String candidateDigest, List<String> affectedNodes) {
    }

    private Mono<Void> requireDelivery(McpModernRequestContext context, Authentication auth, Scope scope, List<String> articleIds) {
        return recheckSession(context).then(Mono.defer(() -> queries.requireKnowledgeDelivery(auth, scope, articleIds)));
    }

    private static Mono<Void> recheckSession(McpModernRequestContext context) {
        Object authority = context.transportContext().get(McpRequestAttributes.RECHECK_REQUEST_SESSION);
        return authority instanceof Mono<?> recheck ? recheck.then() : Mono.error(new AccessDeniedException("Missing request session"));
    }

    private Authentication authentication(McpModernRequestContext context) {
        Object authenticated = context == null || context.transportContext() == null ? null
                : context.transportContext().get(McpRequestAttributes.AUTHENTICATED_REQUEST);
        if (!(authenticated instanceof Authentication authentication) || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken)
            throw new AccessDeniedException("Missing authentication");
        return authentication;
    }
}
