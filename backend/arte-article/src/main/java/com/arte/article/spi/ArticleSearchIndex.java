package com.arte.article.spi;

import com.arte.article.contract.ArticleSearch.Filters;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.ContentDigests;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * ES 的候选只用于缩小检索范围，正文和权限始终由文章模块确认。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
public interface ArticleSearchIndex {

    /**
     * 可进入检索索引的正文片段。
     *
     * @param title 文章标题或目标副本标题
     * @param body  公开快照的纯文本正文
     * @param summary 文章摘要
     */
    record Text(String title, String body, String summary) {
        public Text(String title, String body) {
            this(title, body, "");
        }
    }

    /**
     * 可用于筛选的站内文章元信息。
     */
    record Facets(String author, String catalogId, int characterCount, List<String> tagIds, List<String> tagNames,
                  Instant updateTime, Instant createTime, Long tagRevision) {
        public Facets(String author, String catalogId, int characterCount, List<String> tagIds, List<String> tagNames,
                      Instant updateTime, Instant createTime) {
            this(author, catalogId, characterCount, tagIds, tagNames, updateTime, createTime, null);
        }
    }

    /**
     * 一份文章修订或公开快照的索引数据。
     *
     * @param scope          所属租户和工作空间
     * @param kind           记录、请求或结果的类型
     * @param id             当前记录的标识
     * @param sourceVersion  读取时固定的来源版本
     * @param contentVersion 本次读取或提交的内容版本
     * @param items          本页或本次操作包含的条目
     * @param facets        站内文章的筛选字段
     */
    record Projection(Scope scope, Kind kind, String id, long sourceVersion, long contentVersion, List<Text> items,
                      Facets facets, boolean publicTags) {
        public Projection(Scope scope, Kind kind, String id, long sourceVersion, long contentVersion, List<Text> items,
                          Facets facets) {
            this(scope, kind, id, sourceVersion, contentVersion, items, facets, false);
        }

        public Projection(Scope scope, Kind kind, String id, long sourceVersion, long contentVersion, List<Text> items) {
            this(scope, kind, id, sourceVersion, contentVersion, items, null);
        }

        public boolean tombstone() {
            return items.isEmpty();
        }
    }

    /**
     * 定位索引记录所需的引用。
     *
     * @param id 当前记录的标识
     * @param contentVersion 本次读取或提交的内容版本
     */
    record Ref(String id, long contentVersion) {
    }

    record TitleHit(Target target, String generation, long revision, double score) {
    }

    /** 将文章修订或快照写入指定代次的索引。 */
    void put(String generation, Projection projection);

    /** 在授权候选中查找匹配关键词的索引记录。 */
    Set<Ref> match(String generation, Kind kind, Scope scope, List<String> ids, String keyword);

    default List<TitleHit> searchTitles(List<Scope> scopes, String keyword, Collection<String> excludedKeys, int limit) {
        return searchTitles(scopes, keyword, excludedKeys, limit, null);
    }

    default List<TitleHit> searchTitles(List<Scope> scopes, String keyword, Collection<String> excludedKeys, int limit, Filters filters) {
        return List.of();
    }

    default List<TitleHit> searchTitles(List<Scope> scopes, String keyword, Collection<String> excludedKeys, int limit,
                                        Filters filters, boolean titleOnly) {
        if (titleOnly) throw new IllegalStateException("Title-only search is unavailable");
        return searchTitles(scopes, keyword, excludedKeys, limit, filters);
    }

    default Mono<Void> putBatch(String generation, List<Projection> projections) {
        return Mono.<Void>fromRunnable(() -> projections.forEach(projection -> put(generation, projection)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    default Mono<Set<Ref>> matchReactive(String generation, Kind kind, Scope scope, List<String> ids, String keyword) {
        return Mono.fromCallable(() -> match(generation, kind, scope, ids, keyword)).subscribeOn(Schedulers.boundedElastic());
    }

    default Mono<List<TitleHit>> searchTitlesReactive(List<Scope> scopes, String keyword, Collection<String> excludedKeys,
                                                     int limit, Filters filters, boolean titleOnly) {
        return Mono.fromCallable(() -> searchTitles(scopes, keyword, excludedKeys, limit, filters, titleOnly))
                .subscribeOn(Schedulers.boundedElastic());
    }

    default Mono<Void> refreshReactive(String generation) {
        return Mono.<Void>fromRunnable(() -> refresh(generation)).subscribeOn(Schedulers.boundedElastic());
    }

    static String projectionKey(String articleId, String generation) {
        return ContentDigests.key(articleId, generation);
    }

    /**
     * 确认本代次两份索引可查询，供数据库原子切换前调用。
     */
    void refresh(String generation);
}
