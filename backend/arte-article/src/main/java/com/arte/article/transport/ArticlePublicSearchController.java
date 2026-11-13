package com.arte.article.transport;

import com.arte.article.application.ArticleSearchService;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.annotations.AnonymousAccess;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.arte.article.contract.ArticleContracts.PUBLIC_HTTP_PREFIX;

/**
 * 提供匿名读者可访问的公开文章检索。
 */
@RestController
@RequestMapping(PUBLIC_HTTP_PREFIX)
public class ArticlePublicSearchController {
    private final ArticleSearchService search;

    public ArticlePublicSearchController(ArticleSearchService search) {
        this.search = search;
    }

    /**
     * 检索可匿名阅读的已发布文章。
     */
    @AnonymousAccess
    @GetMapping("/search")
    public ResponseEntity<?> search(@RequestParam String keyword, @RequestParam(required = false) String cursor,
                                    @RequestParam(defaultValue = "20") int limit, @RequestParam(defaultValue = "false") boolean indexed) {
        try {
            return ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders())
                    .body(search.publicQuery(keyword, cursor, limit, indexed));
        } catch (IllegalArgumentException failure) {
            return ResponseEntity.badRequest().headers(ArticleBinaryResponse.privateHeaders()).build();
        } catch (ArticleFailure failure) {
            return ResponseEntity.status(503).headers(ArticleBinaryResponse.privateHeaders()).build();
        }
    }

    /**
     * 按当前公开快照的发布时间列出有效的发布。
     */
    @AnonymousAccess
    @GetMapping("/recent")
    public ResponseEntity<?> recent(@RequestParam(required = false) String cursor,
                                    @RequestParam(defaultValue = "20") int limit) {
        try {
            return ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders())
                    .body(search.recentPublications(cursor, limit));
        } catch (IllegalArgumentException failure) {
            return ResponseEntity.badRequest().headers(ArticleBinaryResponse.privateHeaders()).build();
        } catch (ArticleFailure failure) {
            return ResponseEntity.status(503).headers(ArticleBinaryResponse.privateHeaders()).build();
        }
    }
}
