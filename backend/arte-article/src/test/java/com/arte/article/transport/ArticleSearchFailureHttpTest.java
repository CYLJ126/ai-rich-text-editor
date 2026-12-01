package com.arte.article.transport;

import com.arte.article.application.ArticleProjectionService;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.pojo.platform.Scope;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.CannotCreateTransactionException;
import reactor.core.publisher.Mono;

import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证文章检索在数据库事务无法开启时的 WebFlux 错误响应。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/24 10:20 ✾
 */
class ArticleSearchFailureHttpTest {
    @Test
    void databaseTransactionUnavailableReturnsServiceUnavailable() {
        var queries = mock(ArticleWritingQueries.class);
        when(queries.searchIndexed(any(), any(ArticleSearch.Query.class)))
                .thenReturn(Mono.error(new CannotCreateTransactionException("fixture database unavailable")));
        var controller = new ArticleSearchController(null, queries, null, true);
        var http = WebTestClient.bindToController(controller).controllerAdvice(new ArticleWritingErrors()).build();
        var query = new ArticleSearch.Query(List.of(new Scope("tenant", "space")), "标题", null, 10,
                ArticleSearch.Mode.INDEXED, null, null);

        http.post().uri("/article/search/query").bodyValue(query).exchange()
                .expectStatus().isEqualTo(503)
                .expectBody().jsonPath("$.code").isEqualTo("AUTHORITY_UNAVAILABLE")
                .jsonPath("$.success").isEqualTo(false);
    }

    @Test
    void unavailableProjectionUsesBudgetedIndexedEntryAndPreservesThe503Contract() {
        ArticleWritingQueries queries = mock(ArticleWritingQueries.class);
        when(queries.searchIndexed(any(), any(ArticleSearch.Query.class))).thenReturn(Mono.error(new ArticleFailure(INDEX_NOT_READY)));
        ArticleProjectionService projection = new ArticleProjectionService(null, null, null);
        ArticleSearchController controller = new ArticleSearchController(projection, queries, null, false);
        WebTestClient http = WebTestClient.bindToController(controller).controllerAdvice(new ArticleWritingErrors()).build();
        ArticleSearch.Query query = new ArticleSearch.Query(List.of(new Scope("tenant", "space")), "标题", null, 10,
                ArticleSearch.Mode.INDEXED, null, null);

        http.post().uri("/article/search/query").bodyValue(query).exchange()
                .expectStatus().isEqualTo(503)
                .expectBody().jsonPath("$.code").isEqualTo("INDEX_NOT_READY")
                .jsonPath("$.success").isEqualTo(false);
        verify(queries, never()).searchSql(any(), any(ArticleSearch.Query.class));
    }
}
