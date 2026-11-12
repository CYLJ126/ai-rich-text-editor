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

    /**
     * 可进入检索索引的正文片段。
     *
     * @param title 文章标题或目标副本标题
     * @param body  提交或返回的正文、评论或通知内容
     */
    record Text(String title, String body) {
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
     */
    record Projection(Scope scope, Kind kind, String id, long sourceVersion, long contentVersion, List<Text> items) {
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

    /** 将文章修订或快照写入指定代次的索引。 */
    void put(String generation, Projection projection);

    /** 在授权候选中查找匹配关键词的索引记录。 */
    Set<Ref> match(String generation, Kind kind, Scope scope, List<String> ids, String keyword);

    /**
     * 确认本代次两份索引可查询，供数据库原子切换前调用。
     */
    void refresh(String generation);
}
