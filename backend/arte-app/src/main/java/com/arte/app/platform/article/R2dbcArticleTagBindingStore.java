package com.arte.app.platform.article;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.ContentDigests;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.NOT_FOUND;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.VERSION_CONFLICT;

/**
 * 在调用方事务中变更文章标签绑定，推进文章版本并按资源 ID 读取绑定候选。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:43 ✾
 */
final class R2dbcArticleTagBindingStore {
    private final DatabaseClient database;

    R2dbcArticleTagBindingStore(DatabaseClient database) {
        this.database = database;
    }

    Mono<Void> remove(Target target, String tag) {
        return scoped(target, """
                        DELETE FROM arte_platform_resource_tag WHERE tenant_id = :tenant AND workspace_id = :space
                          AND resource_type = 'article' AND resource_id = :article AND tag_id = :tag
                        """).bind("tag", tag).then();
    }

    Mono<Void> insert(Target target, String actor, String tag, Instant now) {
        Scope scope = target.scope();
        String key = ContentDigests.key(scope.tenantId(), scope.workspaceId(), ARTICLE.value(), target.articleId(), tag);
        return written(scoped(target, """
                INSERT INTO arte_platform_resource_tag (binding_key, tenant_id, workspace_id, resource_type, resource_id, tag_id, bound_by, bound_at)
                VALUES (:key, :tenant, :space, 'article', :article, :tag, :actor, :now)
                """).bind("key", key).bind("tag", tag).bind("actor", actor).bind("now", now));
    }

    Mono<Void> advanceVersion(Target target, long expected, long next) {
        return written(scoped(target, """
                        UPDATE arte_article_document SET version = :next WHERE tenant_id = :tenant AND workspace_id = :space
                          AND id = :article AND state = 'ACTIVE' AND version = :expected
                        """).bind("next", next).bind("expected", expected));
    }

    Mono<Void> audit(Target target, CommandIdentity identity, String operation, Instant now, String auditId, String action) {
        DatabaseClient.GenericExecuteSpec audit = scoped(target, """
                INSERT INTO arte_platform_audit (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                VALUES (:id, :actor, :tenant, :space, :type, :operation, :article, :sec, :nano)
                """).bind("id", auditId).bind("actor", identity.actorSubjectId()).bind("type", action).bind("operation", operation)
                .bind("sec", now.getEpochSecond()).bind("nano", now.getNano());
        return written(audit);
    }

    Mono<List<String>> resources(Scope scope, String tag, String after, int limit) {
        return database.sql("""
                        SELECT resource_id FROM arte_platform_resource_tag WHERE tenant_id = :tenant AND workspace_id = :space
                          AND tag_id = :tag AND resource_type = 'article' AND resource_id > :after ORDER BY resource_id LIMIT :limit FOR SHARE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("tag", tag).bind("after", after).bind("limit", limit)
                .mapValue(String.class).all().collectList();
    }

    Mono<Long> version(Target target) {
        return scoped(target, """
                        SELECT version FROM arte_article_document WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR UPDATE
                        """).mapValue(Long.class).one().switchIfEmpty(Mono.error(() -> failure(NOT_FOUND)));
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    private static Mono<Void> written(DatabaseClient.GenericExecuteSpec sql) {
        return sql.fetch().rowsUpdated().filter(updated -> updated == 1).switchIfEmpty(Mono.error(() -> failure(VERSION_CONFLICT))).then();
    }

    private static PlatformException failure(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-tags");
    }
}
