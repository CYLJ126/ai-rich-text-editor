package com.arte.article.application;

import com.arte.article.spi.ArticleSearchIndex;
import org.springframework.scheduling.annotation.Scheduled;
import reactor.core.publisher.Mono;

import java.util.Objects;

/**
 * 将文章修订同步到搜索索引并管理索引重建。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
public final class ArticleProjectionService {

    /**
     * 从权威数据库领取索引工作并提交增量及重建进度。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:42 ✾
     */
    public interface ReactiveWork {
        Mono<Void> poll(ArticleSearchIndex index, boolean includePrivateBody);

        Mono<Void> rebuild(ArticleSearchIndex index, boolean includePrivateBody, String semanticModel);
    }

    private final ArticleSearchIndex index;
    private final ArticleSemanticProjection semantic;
    private final ReactiveWork reactiveWork;

    public ArticleProjectionService(ArticleSearchIndex index, ArticleSemanticProjection semantic, ReactiveWork reactiveWork) {
        this.index = index;
        this.semantic = semantic;
        this.reactiveWork = index == null ? null : Objects.requireNonNull(reactiveWork);
    }

    public boolean available() {
        return index != null;
    }

    @Scheduled(fixedDelay = 3000)
    public Mono<Void> scheduledPoll() {
        if (index == null) return Mono.empty();
        return Mono.defer(() -> reactiveWork.poll(index, semantic == null))
                .then(Mono.defer(() -> reactiveWork.rebuild(index, semantic == null, semantic == null ? null : semantic.model().key())));
    }
}
