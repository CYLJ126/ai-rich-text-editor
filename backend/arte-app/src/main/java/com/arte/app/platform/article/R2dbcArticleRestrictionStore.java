package com.arte.app.platform.article;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.Restriction;
import com.arte.article.contract.ArticleOrganization.RestrictionMode;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.written;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 在文章授权事务内锁定并保存访问限制及显式授权记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:45 ✾
 */
final class R2dbcArticleRestrictionStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcArticleRestrictionStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    Mono<Restriction> lockedRestriction(Target target) {
        ResourceRef ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        return scoped(target, """
                        SELECT d.access_restriction_mode, d.version, a.acl_version
                        FROM arte_article_document d JOIN arte_platform_resource_access a ON a.resource_key = :key
                        WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article FOR UPDATE
                        """).bind("key", PlatformJson.resourceKey(ref)).map((row, metadata) -> new Restriction(target.articleId(),
                        RestrictionMode.valueOf(row.get("access_restriction_mode", String.class)), List.of(), row.get("version", Long.class),
                        row.get("acl_version", Long.class))).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(current -> scoped(target, """
                                SELECT subject_id FROM arte_article_access_restriction_subject
                                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article ORDER BY subject_id FOR UPDATE
                                """).mapValue(String.class).all().collectList().map(subjects -> new Restriction(current.articleId(),
                                current.mode(), List.copyOf(subjects), current.articleVersion(), current.aclVersion())));
    }

    Mono<Void> verifyRestrictionMembers(Scope scope, List<String> subjects) {
        if (subjects.isEmpty()) {
            return Mono.empty();
        }
        return database.sql("""
                        SELECT subject_id FROM arte_platform_workspace_member
                        WHERE tenant_id = :tenant AND workspace_id = :space AND state = :active AND subject_id IN (:subjects)
                        ORDER BY subject_id FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("active", MembershipStateEnum.ACTIVE.getValue())
                .bind("subjects", subjects).mapValue(String.class).all().count()
                .filter(count -> count == subjects.size()).switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).then();
    }

    Mono<Boolean> hasActiveDelivery(Target target, Instant now) {
        return scoped(target, """
                        SELECT d.id FROM arte_article_delivery d JOIN arte_article_delivery_item i
                          ON i.delivery_id = d.id AND i.content_generation = d.content_generation
                        WHERE i.tenant_id = :tenant AND i.workspace_id = :space AND i.article_id = :article AND i.revoked = FALSE
                          AND d.state = 'ACTIVE' AND (d.expires_at IS NULL OR d.expires_at > :now) LIMIT 1 FOR UPDATE
                        """).bind("now", now).mapValue(String.class).one().hasElement();
    }

    Mono<Void> replace(Target target, RestrictionMode mode, List<String> selected, long expected,
                       long version, CommandMeta meta) {
        return scoped(target, """
                        DELETE FROM arte_article_access_restriction_subject
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                        """).then().thenMany(Flux.fromIterable(selected).concatMap(subject -> written(scoped(target, """
                                INSERT INTO arte_article_access_restriction_subject (tenant_id, workspace_id, article_id, subject_id)
                                VALUES (:tenant, :space, :article, :subject)
                                """).bind("subject", subject), meta), 1))
                .then(written(scoped(target, """
                        UPDATE arte_article_document SET access_restriction_mode = :mode, version = :next
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND version = :expected
                        """).bind("mode", mode.name()).bind("next", version).bind("expected", expected), meta));
    }

    Mono<Void> insertGrant(ResourceGrant grant, CommandMeta meta) {
        return written(database.sql("""
                        INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                        VALUES (:id, :key, :source, :payload, 0)
                        """).bind("id", grant.id()).bind("key", PlatformJson.resourceKey(grant.resource()))
                .bind("source", PlatformJson.resourceGrantSourceKey(grant)).bind("payload", json.write(grant)), meta)
                .onErrorMap(DuplicateKeyException.class, ignored -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, "resource-acl"));
    }

    Mono<Void> revokeRecord(ResourceGrant grant, CommandMeta meta) {
        ResourceGrant next = new ResourceGrant(grant.id(), grant.resource(), grant.target(), grant.action(), GrantStateEnum.REVOKED,
                grant.expiresAt(), grant.source(), grant.sourceOperationId(), grant.issuedBy(), grant.createdAt(), Math.incrementExact(grant.version()));
        return written(database.sql("""
                        UPDATE arte_platform_resource_grant SET payload = :payload, version = :next
                        WHERE resource_key = :key AND id = :id AND version = :previous
                        """).bind("payload", json.write(next)).bind("next", next.version()).bind("key", PlatformJson.resourceKey(grant.resource()))
                .bind("id", grant.id()).bind("previous", grant.version()), meta);
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }
}
