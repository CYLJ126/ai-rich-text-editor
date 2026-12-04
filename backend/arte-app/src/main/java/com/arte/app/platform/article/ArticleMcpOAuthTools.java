package com.arte.app.platform.article;

import com.arte.article.application.ArticleAiContextAdapter.Excerpt;
import com.arte.article.contract.ArticleSearch.Mode;
import com.arte.article.contract.ArticleSearch.Query;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.ResourceVersionRef;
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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 仅由 OAuth 资源入口手工装配的三项只读文章工具。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
public final class ArticleMcpOAuthTools {
    public static final String GRANT_ATTRIBUTE = ArticleMcpOAuthTools.class.getName() + ".grant";
    public static final String REQUEST_ID_ATTRIBUTE = ArticleMcpOAuthTools.class.getName() + ".requestId";
    public static final int GRANT_INVALID = -32070;
    public static final int AUTHORITY_UNAVAILABLE = -32071;
    private static final Logger LOG = LoggerFactory.getLogger(ArticleMcpOAuthTools.class);
    private static final Duration TOOL_TIMEOUT = Duration.ofSeconds(12);
    private static final int MAX_RESULT_BYTES = 64 * 1024;
    private final Semaphore calls = new Semaphore(8);
    private final ArticleMcpGrants grants;
    private final R2dbcArticleWritingQueries queries;
    private final R2dbcArticleSourceAuthorization sources;
    private final JsonMapper json;

    public ArticleMcpOAuthTools(ArticleMcpGrants grants, R2dbcArticleWritingQueries queries, R2dbcArticleSourceAuthorization sources,
            JsonMapper json) {
        this.grants = grants;
        this.queries = queries;
        this.sources = sources;
        this.json = json;
    }

    @McpTool(name = "article.v1.search", description = "搜索工作空间内获准外发的文章",
            generateOutputSchema = true, annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false))
    public Mono<SearchPage> search(McpModernRequestContext context, Scope scope, String keyword, int limit,
            @McpToolParam(required = false) String cursor) {
        return guarded(context, "search", Mono.defer(() -> {
            ArticleMcpGrants.Grant grant = requireScope(context, scope);
            Query query = new Query(List.of(scope), keyword, cursor, pageSize(limit), Mode.SQL, null, null);
            String binding = binding(grant, "oauth-article-search", query.keyword(), limit);
            return grants.read(grant, current -> queries.mcpWorkspace(current.actor().principal(), scope)
                    .flatMap(snapshot -> queries.mcpSearch(current.actor().principal(), snapshot, query, binding)))
                    .delayUntil(page -> grants.read(grant, current -> queries.mcpWorkspace(current.actor().principal(), scope)
                            .flatMap(snapshot -> Flux.fromIterable(page.authorizedIds()).concatMap(id ->
                                    queries.mcpArticleEgress(snapshot, current.actor().principal(), id)).then())))
                    .map(page -> new SearchPage(page.items().stream().map(hit -> new Hit(hit.title(),
                            FormalReference.from(hit.reference()), hit.excerpt())).toList(), page.nextCursor()));
        }));
    }

    @McpTool(name = "article.v1.read_version", description = "读取获准外发的正式修订或单个节点选区",
            generateOutputSchema = true, annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false))
    public Mono<ReadVersion> read(McpModernRequestContext context, Scope scope, FormalReference reference) {
        return guarded(context, "read_version", Mono.defer(() -> {
            ArticleMcpGrants.Grant grant = requireScope(context, scope);
            ResourceVersionRef fixed = reference.fixed();
            return grants.read(grant, current -> queries.mcpWorkspace(current.actor().principal(), scope)
                    .flatMap(snapshot -> sources.mcpExcerpt(current.actor().principal(), snapshot, fixed)))
                    .delayUntil(value -> grants.read(grant, current -> queries.mcpWorkspace(current.actor().principal(), scope)
                            .flatMap(snapshot -> queries.mcpArticleEgress(snapshot, current.actor().principal(), fixed.resourceId()))))
                    .map(ArticleMcpOAuthTools::readResult);
        }));
    }

    @McpTool(name = "article.v1.list_collections", description = "列出允许向客户端披露的集合标识与名称",
            generateOutputSchema = true, annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false))
    public Mono<CollectionPage> collections(McpModernRequestContext context, Scope scope, int limit,
            @McpToolParam(required = false) String cursor) {
        return guarded(context, "list_collections", Mono.defer(() -> {
            ArticleMcpGrants.Grant grant = requireScope(context, scope);
            int size = pageSize(limit);
            String binding = binding(grant, "oauth-article-collections", "", size);
            return grants.read(grant, current -> queries.mcpWorkspace(current.actor().principal(), scope)
                    .flatMap(snapshot -> queries.mcpCollections(snapshot, size, cursor, binding)))
                    .delayUntil(page -> grants.read(grant, current -> queries.mcpWorkspace(current.actor().principal(), scope)
                            .flatMap(snapshot -> queries.requireMcpCollectionDelivery(snapshot, page.authorizedIds()))))
                    .map(page -> new CollectionPage(page.items().stream().map(view -> new CollectionItem(
                            view.collection().resource().resourceId(), view.collection().name())).toList(), page.nextCursor()));
        }));
    }

    private static ReadVersion readResult(Excerpt excerpt) {
        return new ReadVersion(excerpt.title(), FormalReference.from(excerpt.reference()), excerpt.text(), excerpt.truncated());
    }

    private static ArticleMcpGrants.Grant requireScope(McpModernRequestContext context, Scope scope) {
        Object attribute = context.transportContext().get(GRANT_ATTRIBUTE);
        if (!(attribute instanceof ArticleMcpGrants.Grant grant) || !grant.scope().equals(scope)) {
            throw new IllegalArgumentException("Resource unavailable");
        }
        return grant;
    }

    private static String binding(ArticleMcpGrants.Grant grant, String tool, String keyword, int limit) {
        return DefaultCommandExecutor.digest(List.of(tool, grant.facts().id(), keyword, Integer.toString(limit)));
    }

    private static int pageSize(int limit) {
        if (limit < 1 || limit > 20) {
            throw new IllegalArgumentException("Invalid page size");
        }
        return limit;
    }

    private <T> Mono<T> guarded(McpModernRequestContext context, String tool, Mono<T> work) {
        return Mono.defer(() -> {
            if (!calls.tryAcquire()) {
                return Mono.error(new IllegalStateException("Article MCP call capacity reached"));
            }
            return work.timeout(TOOL_TIMEOUT).map(result -> {
                if (json.writeValueAsBytes(result).length > MAX_RESULT_BYTES) {
                    throw new IllegalStateException("Article MCP result exceeds the response budget");
                }
                return result;
            }).doFinally(signal -> calls.release());
        }).doOnSuccess(result -> audit(context, tool, "allowed", "-"))
                .doOnError(error -> audit(context, tool, outcome(error), error.getClass().getSimpleName()))
                .onErrorMap(ArticleMcpOAuthTools::publicFailure);
    }

    private static RuntimeException publicFailure(Throwable failure) {
        return switch (outcome(failure)) {
            case "grant_invalid" -> new McpException(GRANT_INVALID, "Article MCP resource unavailable");
            case "authority_unavailable" -> new McpException(AUTHORITY_UNAVAILABLE, "Article MCP resource unavailable");
            default -> new IllegalStateException("Article MCP resource unavailable");
        };
    }

    private static String outcome(Throwable failure) {
        if (failure instanceof ArticleMcpGrants.InvalidGrant) {
            return "grant_invalid";
        }
        if (failure instanceof ArticleMcpGrants.AuthorityUnavailable || failure instanceof TimeoutException
                || failure instanceof PlatformException platform && platform.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE) {
            return "authority_unavailable";
        }
        return "rejected";
    }

    private static void audit(McpModernRequestContext context, String tool, String outcome, String errorType) {
        if (context.transportContext().get(GRANT_ATTRIBUTE) instanceof ArticleMcpGrants.Grant grant) {
            LOG.info("Article OAuth MCP tool={} outcome={} errorType={} request={} grant={} client={} subject={} tenant={} workspace={}",
                    tool, outcome, errorType, context.transportContext().get(REQUEST_ID_ATTRIBUTE), grant.facts().id(), grant.facts().client(),
                    grant.facts().subject(), grant.scope().tenantId(), grant.scope().workspaceId());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FormalReference(String resourceId, String version, String contentDigest,
            @JsonProperty(required = false) String rangeRef) {
        private ResourceVersionRef fixed() {
            if (version == null || !version.matches("[1-9][0-9]{0,18}") || contentDigest == null
                    || !contentDigest.matches("[a-f0-9]{64}")
                    || rangeRef != null && !rangeRef.matches("[^:\\s]{1,160}:[0-9]{1,9}:[0-9]{1,9}")) {
                throw new IllegalArgumentException("Invalid formal reference");
            }
            return new ResourceVersionRef(ARTICLE.value(), resourceId, version, null, rangeRef, contentDigest);
        }

        private static FormalReference from(ResourceVersionRef ref) {
            return new FormalReference(ref.resourceId(), ref.version(), ref.contentDigest(), ref.rangeRef());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SearchPage(List<Hit> items, @JsonProperty(required = false) String nextCursor) {}

    public record Hit(String title, FormalReference reference, String excerpt) {}

    public record ReadVersion(String title, FormalReference reference, String text, boolean truncated) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CollectionPage(List<CollectionItem> items, @JsonProperty(required = false) String nextCursor) {}

    public record CollectionItem(String id, String name) {}
}
