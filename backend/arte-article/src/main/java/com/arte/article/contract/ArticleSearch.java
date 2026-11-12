package com.arte.article.contract;

import com.arte.article.contract.ArticleContracts.HomeQuery;
import com.arte.article.contract.ArticleOrganization.FeedView;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.core.pojo.platform.Scope;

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

    public enum Mode {SQL, INDEXED}

    public enum Kind {PRIVATE, PUBLIC}

    public record Query(List<Scope> workspaceFilters, String keyword, String cursor, int limit, Mode mode,
                        FeedView view, String tag) {
        public Query {
            HomeQuery home = new HomeQuery(workspaceFilters == null ? List.of() : workspaceFilters, cursor, limit);
            workspaceFilters = home.workspaceFilters();
            keyword = checkedKeyword(keyword);
            mode = mode == null ? Mode.SQL : mode;
            view = view == null ? FeedView.ALL : view;
            if (tag != null && tag.length() > 100) {
                throw new IllegalArgumentException("invalid article tag");
            }
        }
    }

    public record Match(Summary article, String excerpt, String nodeId) {
    }

    public record Results(List<Match> items, String nextCursor, boolean scanLimited, Mode mode) {
    }

    public record PublicMatch(String publicationId, String articleId, long revisionNo, String title, String excerpt) {
    }

    public record PublicResults(List<PublicMatch> items, String nextCursor, boolean scanLimited) {
    }

    public record Rebuild(Scope scope, String state, String activeGeneration, String buildGeneration, long version,
                          String phase, long indexedCount, String errorCode) {
    }

    public record Status(Rebuild rebuild, long pending, long failed, long indexed, Instant oldestPendingAt,
                         boolean indexAvailable) {
    }

    public record Notice(long sequence, String kind, Instant createdAt) {
    }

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
