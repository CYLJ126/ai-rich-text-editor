package com.arte.article.contract;

import com.arte.article.contract.ArticleContracts.HomeQuery;
import com.arte.article.contract.ArticleOrganization.FeedView;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.tag.ResourceTags;
import com.arte.core.serialize.CanonicalJson;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 文章关键词查询、投影运维和版本通知的公开契约。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
public final class ArticleSearch {

    public static final String REBUILD_RESULT = "article:search:rebuild:v1";

    private ArticleSearch() {
    }

    /**
     * 文章检索使用的查询后端。
     */
    public enum Mode {
        // 通过数据库关键词匹配
        SQL,
        // 使用已就绪的搜索索引
        INDEXED,
        // 正式文章正文块的语义相似度
        SEMANTIC,
        // 合并全文及语义召回
        HYBRID
    }

    /**
     * 精确匹配一个工作空间标签的直接绑定。
     */
    public record TagSelection(Scope scope, String tagId) {
        public TagSelection {
            if (scope == null) throw new IllegalArgumentException("tag scope required");
            ResourceTags.tagId(tagId, "tagId");
        }
    }

    /**
     * 搜索结果所属的阅读范围。
     */
    public enum Kind {
        // 站内可读的正式文章
        PRIVATE,
        // 可公开阅读的发布快照
        PUBLIC
    }

    /**
     * 站内文章检索条件。
     *
     * @param workspaceFilters 选定的工作空间范围
     * @param keyword          用于检索的关键词
     * @param cursor           继续读取下一页使用的游标
     * @param limit            本次最多返回的条数
     * @param mode             本次操作采用的处理方式
     * @param view             当前记录对调用方可见的业务信息
     * @param tag              用于筛选的文章标签
     * @param filters          可选的文章元信息筛选
     * @param titleOnly        仅匹配文章标题
     */
    public record Query(List<Scope> workspaceFilters, String keyword, String cursor, int limit, Mode mode,
                        FeedView view, String tag, Filters filters, Boolean titleOnly, TagSelection tagSelection) {
        public Query(List<Scope> workspaceFilters, String keyword, String cursor, int limit, Mode mode, FeedView view, String tag) {
            this(workspaceFilters, keyword, cursor, limit, mode, view, tag, null, false, null);
        }

        public Query(List<Scope> workspaceFilters, String keyword, String cursor, int limit, Mode mode,
                     FeedView view, String tag, Filters filters) {
            this(workspaceFilters, keyword, cursor, limit, mode, view, tag, filters, false, null);
        }

        public Query(List<Scope> workspaceFilters, String keyword, String cursor, int limit, Mode mode,
                     FeedView view, String tag, Filters filters, Boolean titleOnly) {
            this(workspaceFilters, keyword, cursor, limit, mode, view, tag, filters, titleOnly, null);
        }

        public Query {
            HomeQuery home = new HomeQuery(workspaceFilters == null ? List.of() : workspaceFilters, cursor, limit);
            workspaceFilters = home.workspaceFilters();
            keyword = filters != null && (keyword == null || keyword.isBlank()) ? "" : checkedKeyword(keyword);
            mode = mode == null ? Mode.SQL : mode;
            titleOnly = Boolean.TRUE.equals(titleOnly);
            if (titleOnly && (mode == Mode.SEMANTIC || mode == Mode.HYBRID)) {
                throw new IllegalArgumentException("title-only search requires keyword mode");
            }
            view = view == null ? FeedView.ALL : view;
            if (tag != null && tag.length() > 100) {
                throw new IllegalArgumentException("invalid article tag");
            }
        }
    }

    /**
     * 在同一搜索范围内列出作者，或检查单个已选作者。
     */
    public record AuthorsQuery(List<Scope> workspaceFilters, String catalogId, String keyword, String author,
                               String cursor, int limit) {
        public AuthorsQuery {
            workspaceFilters = new HomeQuery(workspaceFilters == null ? List.of() : workspaceFilters, cursor, limit).workspaceFilters();
            if (catalogId != null) ArticleContracts.resourceId(catalogId);
            if (author != null && (author.isBlank() || author.length() > 256))
                throw new IllegalArgumentException("invalid author");
            keyword = keyword == null || keyword.isBlank() ? "" : checkedKeyword(keyword);
        }
    }

    public record AuthorOption(String value, String label) {
    }

    public record AuthorOptions(List<AuthorOption> items, String nextCursor) {
    }

    /**
     * 站内文章元信息筛选。字数和时间区间的边界均包含。
     */
    public record Filters(String author, String catalogId, Integer minCharacterCount, Integer maxCharacterCount,
                          List<String> tagIds, List<String> tagNames, Instant updatedFrom, Instant updatedTo,
                          Instant createdFrom, Instant createdTo) {
        public Filters {
            if (author != null && (author.isBlank() || author.length() > 256))
                throw new IllegalArgumentException("invalid author");
            if (catalogId != null) ArticleContracts.resourceId(catalogId);
            if ((minCharacterCount != null && minCharacterCount < 0) || (maxCharacterCount != null && maxCharacterCount < 0)
                    || (minCharacterCount != null && maxCharacterCount != null && minCharacterCount > maxCharacterCount)
                    || (updatedFrom != null && updatedTo != null && updatedFrom.isAfter(updatedTo))
                    || (createdFrom != null && createdTo != null && createdFrom.isAfter(createdTo))) {
                throw new IllegalArgumentException("invalid article filter range");
            }
            tagIds = tagIds == null ? List.of() : List.copyOf(tagIds);
            tagNames = tagNames == null ? List.of() : List.copyOf(tagNames);
            if (tagIds.size() > 50 || tagNames.size() > 50) throw new IllegalArgumentException("too many tag filters");
            tagIds.forEach(ArticleContracts::resourceId);
            if (tagNames.stream().anyMatch(name -> name.isBlank() || name.length() > 100)) {
                throw new IllegalArgumentException("invalid tag name");
            }
        }

        public String cursorDigest() {
            return CanonicalJson.digest(CanonicalJson.fields("author", author, "catalogId", catalogId,
                    "minCharacterCount", minCharacterCount, "maxCharacterCount", maxCharacterCount,
                    "tagIds", tagIds, "tagNames", tagNames, "updatedFrom", Objects.toString(updatedFrom, null),
                    "updatedTo", Objects.toString(updatedTo, null), "createdFrom", Objects.toString(createdFrom, null),
                    "createdTo", Objects.toString(createdTo, null)));
        }
    }

    /**
     * 站内检索命中的文章及正文片段。
     *
     * @param article 文章摘要和版本信息
     * @param excerpt 命中位置附近的正文片段
     * @param nodeId 正文中稳定的节点标识
     */
    public record Match(Summary article, String excerpt, String nodeId, @JsonIgnore RankedPassage rankedPassage) {
        public Match(Summary article, String excerpt, String nodeId) {
            this(article, excerpt, nodeId, null);
        }
    }

    public record RankedPassage(String chunkId, int from, int to) {
    }

    /**
     * 站内检索的分页结果和实际查询方式。
     *
     * @param items 本页或本次操作包含的条目
     * @param nextCursor 存在下一页时使用的游标
     * @param scanLimited 是否因候选扫描上限而未读取完整结果
     * @param mode 本次操作采用的处理方式
     */
    public record Results(List<Match> items, String nextCursor, boolean scanLimited, Mode mode) {
    }

    /**
     * 公开检索可交付的文章命中。
     *
     * @param publicationId 公开发布记录标识
     * @param articleId 文章标识
     * @param revisionNo 文章正文修订号
     * @param title 文章标题或目标副本标题
     * @param excerpt 命中位置附近的正文片段
     */
    public record PublicMatch(String publicationId, String articleId, long revisionNo, String title, String excerpt) {
    }

    /**
     * 公开检索的分页结果。
     *
     * @param items 本页或本次操作包含的条目
     * @param nextCursor 存在下一页时使用的游标
     * @param scanLimited 是否因候选扫描上限而未读取完整结果
     */
    public record PublicResults(List<PublicMatch> items, String nextCursor, boolean scanLimited) {
    }

    /**
     * 文章索引重建任务的处理结果。
     *
     * @param scope 所属租户和工作空间
     * @param state 当前处理状态
     * @param activeGeneration 当前用于查询的索引代次
     * @param buildGeneration 正在构建的索引代次
     * @param version 当前记录的版本
     * @param phase 后台任务或索引构建阶段
     * @param indexedCount 已完成索引写入的记录数
     * @param errorCode 失败原因对应的错误码
     */
    public record Rebuild(Scope scope, String state, String activeGeneration, String buildGeneration, long version,
                          String phase, long indexedCount, String errorCode) {
    }

    /**
     * 文章索引当前的构建和同步状态。
     *
     * @param rebuild 当前索引重建任务
     * @param pending 尚未完成的条目或任务
     * @param failed 本次未成功处理的条目
     * @param indexed 本次是否使用索引查询
     * @param oldestPendingAt 最早待处理任务的登记时间
     * @param indexAvailable 检索索引当前是否可用
     */
    public record Status(Rebuild rebuild, long pending, long failed, long indexed, Instant oldestPendingAt,
                         boolean indexAvailable) {
    }

    /**
     * 正文修订或搜索状态变更的通知。
     *
     * @param sequence 事件或通知的递增序号
     * @param kind 记录、请求或结果的类型
     * @param createdAt 创建时间
     */
    public record Notice(long sequence, String kind, Instant createdAt) {
    }

    /**
     * 按顺序返回的一批文章变更通知。
     *
     * @param items 本页或本次操作包含的条目
     * @param next 后续处理位置或变更后的状态
     */
    public record Notices(List<Notice> items, long next) {
    }

    public static String checkedKeyword(String text) {
        String value = Objects.requireNonNull(text, "keyword").strip();
        if (value.isEmpty() || value.length() > 100 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("invalid keyword");
        }
        return value;
    }
}
