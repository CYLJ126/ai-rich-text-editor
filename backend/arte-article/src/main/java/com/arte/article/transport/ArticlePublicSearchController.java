package com.arte.article.transport;

import com.arte.article.application.ArticleSearchService;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch.PublicResults;
import com.arte.core.annotations.AnonymousAccess;
import com.arte.article.spi.ArticlePublicDeliveryQueries;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import static com.arte.article.contract.ArticleContracts.PUBLIC_HTTP_PREFIX;

/**
 * 提供匿名读者可访问的公开文章检索。
 */
@RestController
@RequestMapping(PUBLIC_HTTP_PREFIX)
public class ArticlePublicSearchController {
    private final ArticleSearchService search;
    private final ArticlePublicDeliveryQueries deliveries;

    public ArticlePublicSearchController(ArticleSearchService search, ArticlePublicDeliveryQueries deliveries) {
        this.search = search;
        this.deliveries = deliveries;
    }

    /**
     * 检索可匿名阅读的已发布文章。
     */
    @AnonymousAccess
    @GetMapping("/search")
    public Mono<ResponseEntity<?>> search(@RequestParam String keyword, @RequestParam(required = false) String cursor,
                                    @RequestParam(defaultValue = "20") int limit, @RequestParam(defaultValue = "false") boolean indexed) {
        return response(Mono.defer(() -> search.usesPublicIndex(indexed) ? Mono.just(search.publicQuery(keyword, cursor, limit, true))
                : deliveries.searchPublic(keyword, cursor, limit)));
    }

    /**
     * 按当前公开快照的发布时间列出有效的发布。
     */
    @AnonymousAccess
    @GetMapping("/recent")
    public Mono<ResponseEntity<?>> recent(@RequestParam(required = false) String cursor,
                                    @RequestParam(defaultValue = "20") int limit) {
        return response(Mono.defer(() -> deliveries.recentPublic(cursor, limit)));
    }

    private static Mono<ResponseEntity<?>> response(Mono<PublicResults> result) {
        return result.<ResponseEntity<?>>map(value -> ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(value))
                .onErrorResume(IllegalArgumentException.class, failure -> Mono.just(ResponseEntity.badRequest().headers(ArticleBinaryResponse.privateHeaders()).build()))
                .onErrorResume(ArticleFailure.class, failure -> Mono.just(ResponseEntity.status(503).headers(ArticleBinaryResponse.privateHeaders()).build()));
    }
}
