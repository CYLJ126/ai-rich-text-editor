package com.arte.article.application;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.spi.adapter.ResourceRetrievalProvider;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 同空间文章 SQL 检索，资料选入仍由 AI 上下文服务核验。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public final class ArticleAiRetrievalProvider implements ResourceRetrievalProvider {

    private final ArticleSearchService search;
    private final ArticleAiContextAdapter contextAdapter;

    public ArticleAiRetrievalProvider(ArticleSearchService search, ArticleAiContextAdapter contextAdapter) {
        this.search = search;
        this.contextAdapter = contextAdapter;
    }

    @Override
    public String resourceType() {
        return contextAdapter.resourceType();
    }

    @Override
    public Mono<Candidates> retrieve(Query query, ExecutionContext context) {
        return Mono.fromCallable(() -> search.aiCandidates(contextAdapter.actor(context), ArticleAiContextAdapter.scope(context), query))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
