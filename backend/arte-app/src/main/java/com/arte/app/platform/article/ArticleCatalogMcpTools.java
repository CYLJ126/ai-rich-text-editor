package com.arte.app.platform.article;

import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.pojo.platform.Scope;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.modelcontextprotocol.modern.McpException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.ai.mcp.annotation.context.McpModernRequestContext;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import static com.arte.app.platform.article.ArticleMcpOAuthTools.AUTHORITY_UNAVAILABLE;
import static com.arte.app.platform.article.ArticleMcpOAuthTools.GRANT_ATTRIBUTE;
import static com.arte.app.platform.article.ArticleMcpOAuthTools.GRANT_INVALID;
import static com.arte.app.platform.article.ArticleMcpOAuthTools.REQUEST_ID_ATTRIBUTE;

/**
 * 目录巡检只读取唯一授权空间内可外发的公开发布标识与标题。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
public final class ArticleCatalogMcpTools {
    public static final String TOOL = "article_catalog.v1.list";
    private static final Logger LOG = LoggerFactory.getLogger(ArticleCatalogMcpTools.class);
    private final ArticleCatalogAuthority authority;
    private final R2dbcArticleReadSessionExchange publications;
    private final JsonMapper json;
    private final Semaphore calls = new Semaphore(8);

    public ArticleCatalogMcpTools(ArticleCatalogAuthority authority, R2dbcArticleReadSessionExchange publications, JsonMapper json) {
        this.authority = authority;
        this.publications = publications;
        this.json = json;
    }

    @McpTool(name = TOOL, description = "列出授权工作空间内允许外发的已发布文章标识和标题",
            generateOutputSchema = true, annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false))
    public Mono<Page> list(McpModernRequestContext context, Scope scope, int limit,
            @McpToolParam(required = false) String cursor) {
        return Mono.defer(() -> {
            if (!(context.transportContext().get(GRANT_ATTRIBUTE) instanceof ArticleCatalogAuthority.Access access)
                    || !access.scope().equals(scope) || limit < 1 || limit > 20) {
                return Mono.error(new IllegalArgumentException("Article catalog unavailable"));
            }
            if (!calls.tryAcquire()) {
                return Mono.error(new ArticleMcpGrants.AuthorityUnavailable());
            }
            String binding = DefaultCommandExecutor.digest(List.of(TOOL, access.principal().subjectId(), Long.toString(access.serviceEpoch()),
                    Long.toString(access.clientEpoch()), Integer.toString(limit)));
            return authority.read(access, () -> publications.catalogPage(scope, binding, limit, cursor))
                    .delayUntil(page -> authority.read(access, () -> publications.requireCatalogDelivery(scope, page.visible())))
                    .map(page -> new Page(page.entries().stream().map(item -> new Item(item.articleId(), item.title())).toList(), page.nextCursor()))
                    .map(page -> {
                        if (json.writeValueAsBytes(page).length > 64 * 1024) {
                            throw new IllegalStateException("Article catalog response budget exceeded");
                        }
                        return page;
                    }).timeout(Duration.ofSeconds(12)).doFinally(signal -> calls.release())
                    .doOnSuccess(page -> audit(context, access, "allowed"))
                    .doOnError(failure -> audit(context, access, "rejected"));
        }).onErrorMap(ArticleCatalogMcpTools::publicFailure);
    }

    private static RuntimeException publicFailure(Throwable failure) {
        if (failure instanceof ArticleMcpGrants.InvalidGrant) {
            return new McpException(GRANT_INVALID, "Article catalog unavailable");
        }
        if (failure instanceof ArticleMcpGrants.AuthorityUnavailable || failure instanceof TimeoutException
                || failure instanceof ArticleFailure article && article.code() == ArticleErrorCode.AUTHORITY_UNAVAILABLE) {
            return new McpException(AUTHORITY_UNAVAILABLE, "Article catalog unavailable");
        }
        return new IllegalStateException("Article catalog unavailable");
    }

    private static void audit(McpModernRequestContext context, ArticleCatalogAuthority.Access access, String outcome) {
        LOG.info("Catalog MCP tool={} outcome={} request={} subject={} tenant={} workspace={}", TOOL, outcome,
                context.transportContext().get(REQUEST_ID_ATTRIBUTE), access.principal().subjectId(), access.scope().tenantId(), access.scope().workspaceId());
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Page(List<Item> items, @JsonProperty(required = false) String nextCursor) {}

    public record Item(String articleId, String title) {}
}
