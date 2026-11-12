package com.arte.article.transport;

import com.arte.article.application.ArticleProjectionService;
import com.arte.article.application.ArticleSearchService;
import com.arte.article.contract.ArticleSearch.Query;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;

@RestController
@RequestMapping(HTTP_PREFIX)
@PreAuthorize("isAuthenticated()")
public class ArticleSearchController {

    private final ArticleSearchService search;
    private final ArticleProjectionService projection;
    private final ArticleActorResolver actors;
    private final PublicTransactionRunner tx;

    public ArticleSearchController(ArticleSearchService search, ArticleProjectionService projection,
                                   ArticleActorResolver actors, PublicTransactionRunner tx) {
        this.search = search;
        this.projection = projection;
        this.actors = actors;
        this.tx = tx;
    }

    public record RebuildCommand(Scope scope, String action, long expectedVersion) {
    }

    @PostMapping("/search/query")
    public ResponseEntity<?> query(@RequestBody Query query) {
        return ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders())
                .body(ResultContext.success(search.query(actors.currentActor(), query)));
    }

    @PostMapping("/search/status")
    public ResultContext<?> status(@RequestBody Scope scope) {
        return ResultContext.success(projection.status(actors.currentActor(), scope));
    }

    @PostMapping("/search/rebuild")
    public ResponseEntity<?> rebuild(@RequestBody RebuildCommand body, @RequestHeader("Idempotency-Key") String key) {
        var receipt = tx.required(() -> projection.manage(actors.currentActorInTransaction(), body.scope(),
                new CommandMeta(key, UUID.randomUUID().toString()), body.action(), body.expectedVersion()));
        return ResponseEntity.accepted().body(ResultContext.success(receipt));
    }

    @GetMapping("/events")
    public ResponseEntity<?> notices(@RequestParam String tenantId, @RequestParam String workspaceId,
                                     @RequestParam String articleId, @RequestParam(required = false) Long after) {
        var result = search.notices(actors.currentActor(), new Target(new Scope(tenantId, workspaceId), articleId), after);
        return ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(ResultContext.success(result));
    }
}
