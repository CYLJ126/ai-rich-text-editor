package com.arte.article.application;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.spi.adapter.ResourceRetrievalProvider;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 在当前空间内为 AI 检索可用的文章资料。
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
