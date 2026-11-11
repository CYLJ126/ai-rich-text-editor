package com.arte.article.contract;

import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.platform.PlatformChecks;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * 文章提交版本控制
 * <p>
 * 与新的正式修订同事务入 Outbox 的通知。
 * 消费者按固定修订回读可信提交主体和来源。事件本身不授予读取或交付权限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public record ArticleRevisionCommitted(Scope scope, String articleId, long articleVersion, long revisionNo) {

    public static final String EVENT_TYPE = "article:revision:committed";
    public static final int SCHEMA_VERSION = 1;

    public ArticleRevisionCommitted {
        Objects.requireNonNull(scope, "scope");
        ArticleContracts.resourceId(articleId);
        ArticleContracts.version(articleVersion);
        ArticleContracts.version(revisionNo);
        PlatformChecks.require(revisionNo > 0, "revisionNo must be positive");
    }

    public PublicEvent toPublicEvent(String eventId, Instant committedAt) {
        return new PublicEvent(eventId, new CommandScope(scope.tenantId(), scope.workspaceId()),
                EVENT_TYPE, SCHEMA_VERSION, articleVersion, committedAt,
                Map.of("articleId", articleId, "revisionNo", Long.toString(revisionNo)));
    }
}
