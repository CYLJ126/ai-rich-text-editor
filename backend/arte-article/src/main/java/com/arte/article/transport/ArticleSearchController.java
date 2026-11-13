package com.arte.article.transport;

import com.arte.article.application.ArticleProjectionService;
import com.arte.article.application.ArticleSearchService;
import com.arte.article.application.ArticleWritingService;
import com.arte.article.contract.ArticleContracts.HomeQuery;
import com.arte.article.contract.ArticleSearch;
import com.arte.article.contract.ArticleSearch.Query;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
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
    private final ArticleWritingService writing;
    private final ArticleActorResolver actors;
    private final PublicTransactionRunner tx;

    public ArticleSearchController(ArticleSearchService search, ArticleProjectionService projection, ArticleWritingService writing,
                                   ArticleActorResolver actors, PublicTransactionRunner tx) {
        this.search = search;
        this.projection = projection;
        this.writing = writing;
        this.actors = actors;
        this.tx = tx;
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

    public record AuthorOption(String value, String label) {
    }

    public record AuthorOptions(List<AuthorOption> items, String nextCursor) {
    }

    /** 在可访问空间内搜索文章。 */
    @PostMapping("/search/query")
    public ResponseEntity<?> query(@RequestBody Query query) {
        return ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders())
                .body(ResultContext.success(search.query(actors.currentActor(), query)));
    }

    /**
     * 从当前有权读取的文章中列出作者选项。
     */
    @PostMapping("/search/authors")
    public ResponseEntity<?> authors(@RequestBody HomeQuery query) {
        var page = writing.list(actors.currentActor(), query);
        List<AuthorOption> options = page.items().stream().map(Summary::author).filter(author -> !author.isBlank())
                .distinct().map(author -> new AuthorOption(author, actors.authorName(author).orElse(author))).toList();
        return ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders())
                .body(ResultContext.success(new AuthorOptions(options, page.nextCursor())));
    }

    /** 读取当前空间的索引同步状态。 */
    @PostMapping("/search/status")
    public ResultContext<?> status(@RequestBody Scope scope) {
        return ResultContext.success(projection.status(actors.currentActor(), scope));
    }

    /** 发起指定空间的索引重建。 */
    @PostMapping("/search/rebuild")
    public ResponseEntity<?> rebuild(@RequestBody RebuildCommand body, @RequestHeader("Idempotency-Key") String key) {
        CommandReceipt<ArticleSearch.Rebuild> receipt = tx.required(() -> projection.manage(actors.currentActorInTransaction(), body.scope(),
                new CommandMeta(key, UUID.randomUUID().toString()), body.action(), body.expectedVersion()));
        return ResponseEntity.accepted().body(ResultContext.success(receipt));
    }

    /** 按序号读取正文修订或检索变更通知。 */
    @GetMapping("/events")
    public ResponseEntity<?> notices(@RequestParam String tenantId, @RequestParam String workspaceId,
                                     @RequestParam String articleId, @RequestParam(required = false) Long after) {
        ArticleSearch.Notices result = search.notices(actors.currentActor(), new Target(new Scope(tenantId, workspaceId), articleId), after);
        return ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(ResultContext.success(result));
    }
}
