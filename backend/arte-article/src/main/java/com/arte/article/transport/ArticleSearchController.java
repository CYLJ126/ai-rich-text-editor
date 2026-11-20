package com.arte.article.transport;

import com.arte.article.application.ArticleProjectionService;
import com.arte.article.application.ArticleSearchService;
import com.arte.article.contract.ArticleSearch.AuthorsQuery;
import com.arte.article.contract.ArticleSearch.Query;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.UUID;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;

/**
 * 提供站内文章检索、索引管理和变更通知。
 */
@RestController
@RequestMapping(HTTP_PREFIX)
@PreAuthorize("isAuthenticated()")
public class ArticleSearchController {

    private final ArticleSearchService search;
    private final ArticleProjectionService projection;
    private final ArticleActorResolver actors;
    private final ArticleWritingQueries queries;
    private final ArticleRevisionCommands commands;

    public ArticleSearchController(ArticleSearchService search, ArticleProjectionService projection,
                                   ArticleActorResolver actors, ArticleWritingQueries queries, ArticleRevisionCommands commands) {
        this.search = search;
        this.projection = projection;
        this.actors = actors;
        this.queries = queries;
        this.commands = commands;
    }

    /**
     * 在当前空间发起索引重建的请求。
     *
     * @param scope           所属租户和工作空间
     * @param action          本次执行的动作
     * @param expectedVersion 调用方预期的资源版本
     */
    public record RebuildCommand(Scope scope, String action, long expectedVersion) {
    }

    /** 在可访问空间内搜索文章。 */
    @PostMapping("/search/query")
    public Mono<ResponseEntity<?>> query(Authentication authentication, @RequestBody Query query) {
        var result = search.usesSql(query) ? queries.searchSql(authentication, query)
                : Mono.just(search.query(actors.currentActor(), query));
        return result.map(value -> ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(ResultContext.success(value)));
    }

    /**
     * 从当前有权读取的文章中列出作者选项。
     */
    @PostMapping("/search/authors")
    public Mono<ResponseEntity<?>> authors(Authentication authentication, @RequestBody AuthorsQuery query) {
        return queries.searchAuthors(authentication, query).map(result -> ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders())
                .body(ResultContext.success(result)));
    }

    /** 读取当前空间的索引同步状态。 */
    @PostMapping("/search/status")
    public Mono<ResultContext<?>> status(Authentication authentication, @RequestBody Scope scope) {
        return queries.projectionStatus(authentication, scope, projection.available()).map(ResultContext::success);
    }

    /** 发起指定空间的索引重建。 */
    @PostMapping("/search/rebuild")
    public Mono<ResponseEntity<?>> rebuild(Authentication authentication, @RequestBody RebuildCommand body, @RequestHeader("Idempotency-Key") String key) {
        return commands.manageProjection(authentication, new CommandMeta(key, UUID.randomUUID().toString()), body.scope(), body.action(),
                        body.expectedVersion(), projection.available())
                .map(receipt -> ResponseEntity.accepted().body(ResultContext.success(receipt)));
    }

    /** 按序号读取正文修订或检索变更通知。 */
    @GetMapping("/events")
    public Mono<ResponseEntity<?>> notices(Authentication authentication, @RequestParam String tenantId, @RequestParam String workspaceId,
                                           @RequestParam String articleId, @RequestParam(required = false) Long after) {
        return queries.notices(authentication, new Target(new Scope(tenantId, workspaceId), articleId), after)
                .map(result -> ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(ResultContext.success(result)));
    }
}
