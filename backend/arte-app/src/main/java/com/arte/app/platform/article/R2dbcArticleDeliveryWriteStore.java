package com.arte.app.platform.article;

import com.arte.article.contract.ArticleCollaboration.Delivery;
import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleCollaboration.DeliveryMode;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.infrastructure.ArticleDeliveryStore.Candidate;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.changedOne;
import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.written;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 在交付事务内保存发布和链接状态、代次、凭据摘要与跟随任务推进结果。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:33 ✾
 */
final class R2dbcArticleDeliveryWriteStore {
    private final DatabaseClient database;

    R2dbcArticleDeliveryWriteStore(DatabaseClient database) {
        this.database = database;
    }

    Mono<Void> insertDelivery(Delivery view, String owner, String secretDigest, CommandMeta meta) {
        DatabaseClient.GenericExecuteSpec insert = deliveryKey(view.source(), view.kind(), view.id(), """
                        INSERT INTO arte_article_delivery (id, tenant_id, workspace_id, source_kind, source_id, kind, state, mode, mode_epoch,
                            version, content_generation, credential_generation, secret_digest, expires_at, label, owner_id, follow_actor,
                            published_at, updated_at, allow_copy)
                        VALUES (:id, :tenant, :space, :sourceKind, :source, :kind, 'ACTIVE', :mode, 0, 0, 1, 0,
                            :digest, :expiry, :label, :owner, :follow, :published, :now, :copy)
                        """).bind("mode", view.mode().name()).bind("label", view.label()).bind("owner", owner)
                .bind("now", view.updatedAt()).bind("copy", view.allowCopy());
        insert = secretDigest == null ? insert.bindNull("digest", String.class) : insert.bind("digest", secretDigest);
        insert = view.expiresAt() == null ? insert.bindNull("expiry", Instant.class) : insert.bind("expiry", view.expiresAt());
        insert = view.mode() == DeliveryMode.FOLLOW ? insert.bind("follow", owner) : insert.bindNull("follow", String.class);
        insert = view.kind() == DeliveryKind.PUBLICATION ? insert.bind("published", view.updatedAt()) : insert.bindNull("published", Instant.class);
        return written(insert, meta);
    }

    Mono<Delivery> lockedDelivery(Container source, DeliveryKind kind, String id) {
        return deliveryKey(source, kind, id, """
                        SELECT mode, state, version, content_generation, expires_at, label, updated_at, allow_copy FROM arte_article_delivery
                        WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = :sourceKind AND source_id = :source
                          AND kind = :kind AND id = :id FOR UPDATE
                        """).map((row, metadata) -> new Delivery(id, source, kind, DeliveryMode.valueOf(row.get("mode", String.class)),
                        row.get("state", String.class), row.get("version", Long.class), row.get("content_generation", Long.class),
                        row.get("expires_at", Instant.class), row.get("label", String.class), row.get("updated_at", Instant.class),
                        null, List.of(), false, Boolean.TRUE.equals(row.get("allow_copy", Boolean.class)))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Void> advanceDeliverySnapshot(Delivery next, long expected, int epochDelta) {
        return changedOne(deliveryKey(next.source(), next.kind(), next.id(), """
                        UPDATE arte_article_delivery SET published_at = CASE WHEN kind = 'PUBLICATION' THEN :now ELSE published_at END,
                            version = :version, content_generation = :generation, mode_epoch = mode_epoch + :epoch, updated_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = :sourceKind AND source_id = :source
                          AND kind = :kind AND id = :id AND version = :expected AND state = 'ACTIVE'
                        """).bind("now", next.updatedAt()).bind("version", next.version()).bind("generation", next.contentGeneration())
                .bind("epoch", epochDelta).bind("expected", expected));
    }

    Mono<StoredDelivery> storedDelivery(String id, boolean lock) {
        return database.sql("""
                        SELECT tenant_id, workspace_id, source_kind, source_id, kind, mode, state, version, content_generation,
                               expires_at, label, updated_at, allow_copy, mode_epoch, follow_actor
                        FROM arte_article_delivery WHERE id = :id
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", id).map((row, metadata) -> {
                    Scope scope = new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class));
                    Container source = new Container(scope, new ResourceRef(scope.tenantId(), new ResourceType(row.get("source_kind", String.class)),
                            row.get("source_id", String.class)));
                    Delivery delivery = new Delivery(id, source, DeliveryKind.valueOf(row.get("kind", String.class)),
                            DeliveryMode.valueOf(row.get("mode", String.class)), row.get("state", String.class),
                            row.get("version", Long.class), row.get("content_generation", Long.class), row.get("expires_at", Instant.class),
                            row.get("label", String.class), row.get("updated_at", Instant.class), null, List.of(), false,
                            Boolean.TRUE.equals(row.get("allow_copy", Boolean.class)));
                    return new StoredDelivery(delivery, row.get("mode_epoch", Long.class), row.get("follow_actor", String.class));
                }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Long> finishDeliveryCandidate(Candidate candidate, String state, Instant now) {
        return database.sql("""
                        UPDATE arte_article_delivery_candidate SET state = :state, updated_at = :now
                        WHERE delivery_id = :id AND mode_epoch = :epoch AND revision_no = :revision AND state = 'PENDING'
                        """).bind("state", state).bind("now", now).bind("id", candidate.deliveryId())
                .bind("epoch", candidate.epoch()).bind("revision", candidate.revisionNo()).fetch().rowsUpdated();
    }

    Mono<Void> settings(Delivery next, long expected, boolean rotate, boolean changeMode, String follower, String secretDigest) {
        DatabaseClient.GenericExecuteSpec update = deliveryKey(next.source(), next.kind(), next.id(), """
                        UPDATE arte_article_delivery SET version = :version, mode = :mode, mode_epoch = mode_epoch + :epoch,
                            credential_generation = credential_generation + :rotation, secret_digest = COALESCE(:digest, secret_digest),
                            allow_copy = :copy, follow_actor = CASE WHEN :changeMode = 1 THEN :follower ELSE follow_actor END, updated_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = :sourceKind AND source_id = :source
                          AND kind = :kind AND id = :id AND version = :expected AND state = 'ACTIVE'
                        """).bind("version", next.version()).bind("rotation", rotate ? 1 : 0).bind("copy", next.allowCopy())
                .bind("mode", next.mode().name()).bind("epoch", rotate || changeMode ? 1 : 0).bind("changeMode", changeMode ? 1 : 0)
                .bind("now", next.updatedAt()).bind("expected", expected);
        update = follower == null ? update.bindNull("follower", String.class) : update.bind("follower", follower);
        update = secretDigest == null ? update.bindNull("digest", String.class) : update.bind("digest", secretDigest);
        return changedOne(update);
    }

    Mono<Void> revoke(Delivery next, long expected, boolean singleItem) {
        return changedOne(deliveryKey(next.source(), next.kind(), next.id(), """
                            UPDATE arte_article_delivery SET state = :state, version = :version, mode_epoch = mode_epoch + 1,
                                credential_generation = credential_generation + :rotate, updated_at = :now
                            WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = :sourceKind AND source_id = :source
                              AND kind = :kind AND id = :id AND version = :expected AND state = 'ACTIVE'
                            """).bind("state", next.state()).bind("version", next.version()).bind("rotate", singleItem ? 0 : 1)
                            .bind("now", next.updatedAt()).bind("expected", expected));
    }

    private DatabaseClient.GenericExecuteSpec deliveryKey(Container source, DeliveryKind kind, String id, String sql) {
        return database.sql(sql).bind("tenant", source.scope().tenantId()).bind("space", source.scope().workspaceId())
                .bind("sourceKind", source.resource().type().value()).bind("source", source.resource().resourceId())
                .bind("kind", kind.name()).bind("id", id);
    }

    /**
     * 交付指针、模式代次及跟随主体。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 20:05 ✾
     */
    record StoredDelivery(Delivery delivery, long epoch, String follower) {
        boolean matches(Candidate candidate) {
            return follower != null && epoch == candidate.epoch() && delivery.mode() == DeliveryMode.FOLLOW
                    && "ACTIVE".equals(delivery.state()) && ARTICLE.equals(delivery.source().resource().type());
        }
    }
}
