package com.arte.article.application;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.spi.adapter.ResourceRetrievalProvider;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.function.BiFunction;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 在当前空间内为 AI 检索可用的文章资料。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public final class ArticleAiRetrievalProvider implements ResourceRetrievalProvider {

    private final BiFunction<Query, ExecutionContext, Mono<Candidates>> retrieval;

    public ArticleAiRetrievalProvider(BiFunction<Query, ExecutionContext, Mono<Candidates>> retrieval) {
        this.retrieval = retrieval;
    }

    public ArticleAiRetrievalProvider(ArticleSearchService search, ArticleAiContextAdapter contextAdapter) {
        this((query, context) -> Mono.fromCallable(() -> search.aiCandidates(contextAdapter.actor(context), ArticleAiContextAdapter.scope(context), query))
                .subscribeOn(Schedulers.boundedElastic()));
    }

    @Override
    public String resourceType() {
        return ARTICLE.value();
    }

    @Override
    public Mono<Candidates> retrieve(Query query, ExecutionContext context) {
        return retrieval.apply(query, context);
    }
}
