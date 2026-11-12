package com.arte.article.spi;

import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.core.pojo.platform.Scope;

import java.util.List;
import java.util.Set;

/**
 * ES 的候选只用于缩小检索范围，正文和权限始终由文章模块确认。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
public interface ArticleSearchIndex {

    record Text(String title, String body) {
    }

    record Projection(Scope scope, Kind kind, String id, long sourceVersion, long contentVersion, List<Text> items) {
        public boolean tombstone() {
            return items.isEmpty();
        }
    }

    record Ref(String id, long contentVersion) {
    }

    void put(String generation, Projection projection);

    Set<Ref> match(String generation, Kind kind, Scope scope, List<String> ids, String keyword);

    /**
     * 确认本代次两份索引可查询，供数据库原子切换前调用。
     */
    void refresh(String generation);
}
