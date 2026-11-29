package com.arte.app.platform.article;

import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch.Rebuild;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;
import static com.arte.article.infrastructure.ArticleSearchStore.INITIAL_GENERATION;

/**
 * 随正式修订提交检索、语义投影、变更通知和跟随交付的数据库工作项。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 17:55 ✾
 */
final class R2dbcArticleRevisionProjections {
    private final DatabaseClient database;
    private final boolean searchEnabled;
    private final boolean indexEnabled;
    private final boolean semanticEnabled;
    private final boolean deliveryEnabled;

    R2dbcArticleRevisionProjections(DatabaseClient database, boolean searchEnabled, boolean indexEnabled, boolean semanticEnabled, boolean deliveryEnabled) {
        this.database = database;
        this.searchEnabled = searchEnabled;
        this.indexEnabled = indexEnabled;
        this.semanticEnabled = semanticEnabled;
        this.deliveryEnabled = deliveryEnabled;
    }

    Mono<Void> search(Target target, long version, Instant now) {
        if (!searchEnabled) return Mono.empty();
        return semantic(target, version, now).then(metadata(target, version, now)).then(notice(target, "REVISION", now));
    }

    Mono<Void> notice(Target target, String kind, Instant now) {
        if (!searchEnabled) return Mono.empty();
        return scoped(target, """
                INSERT INTO arte_article_notice (tenant_id, workspace_id, article_id, kind, created_at)
                VALUES (:tenant, :space, :article, :kind, :now)
                """).bind("kind", kind).bind("now", now).then();
    }

    Mono<Void> metadata(Target target, long version, Instant now) {
        return enqueue("PRIVATE", target.scope(), target.articleId(), version, now);
    }

    Mono<Void> lifecycle(Target target, long version, Instant now) {
        if (!searchEnabled) return Mono.empty();
        return semantic(target, version, now).then(metadata(target, version, now)).then(notice(target, "LIFECYCLE", now));
    }

    Mono<Rebuild> manage(Scope scope, String action, String generation, long expected, Instant now) {
        return rebuild(scope).flatMap(current -> {
            boolean valid = switch (action) {
                case "start" -> current.buildGeneration() == null;
                case "pause" -> current.buildGeneration() != null && current.state().equals("BUILDING");
                case "resume" -> current.buildGeneration() != null && List.of("PAUSED", "FAILED").contains(current.state());
                case "cancel" -> current.buildGeneration() != null;
                default -> throw new IllegalArgumentException("unknown rebuild action");
            };
            if (!valid || current.version() != expected) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
            Mono<Void> write = switch (action) {
                case "start" -> start(scope, current, generation, now);
                case "pause" -> transition(scope, expected, "PAUSED", now);
                case "resume" -> transition(scope, expected, "BUILDING", now);
                case "cancel" -> transition(scope, expected, "CANCELLED", now);
                default -> throw new IllegalArgumentException("unknown rebuild action");
            };
            if ("start".equals(action) || "resume".equals(action)) {
                write = write.then(scoped(scope, """
                        UPDATE arte_article_search_work SET state = 'PENDING', attempts = 0, run_at = :now, error_code = NULL
                        WHERE tenant_id = :tenant AND workspace_id = :space AND state = 'FAILED'
                        """).bind("now", now).then());
            }
            return write.then(Mono.defer(() -> rebuild(scope)));
        });
    }

    private Mono<Rebuild> rebuild(Scope scope) {
        return scoped(scope, """
                        SELECT state, active_generation, build_generation, version, phase, indexed_count, error_code
                        FROM arte_article_search_scope WHERE tenant_id = :tenant AND workspace_id = :space FOR UPDATE
                        """).map((row, metadata) -> rebuildRow(scope, row)).one().defaultIfEmpty(initial(scope));
    }

    static Rebuild rebuildRow(Scope scope, Row row) {
        String state = row.get("state", String.class);
        return state == null ? initial(scope)
                : new Rebuild(scope, state, row.get("active_generation", String.class), row.get("build_generation", String.class),
                row.get("version", Long.class), row.get("phase", String.class), row.get("indexed_count", Long.class), row.get("error_code", String.class));
    }

    private static Rebuild initial(Scope scope) {
        return new Rebuild(scope, "READY", INITIAL_GENERATION, null, 0, "PRIVATE", 0, null);
    }

    private Mono<Void> start(Scope scope, Rebuild current, String generation, Instant now) {
        var statement = current.version() == 0 ? scoped(scope, """
                INSERT INTO arte_article_search_scope (tenant_id, workspace_id, active_generation, build_generation, state,
                    version, phase, after_id, indexed_count, attempts, run_at, fencing)
                VALUES (:tenant, :space, :active, :build, 'BUILDING', 1, 'PRIVATE', '', 0, 0, :now, 0)
                """).bind("active", current.activeGeneration()) : scoped(scope, """
                UPDATE arte_article_search_scope SET build_generation = :build, state = 'BUILDING', version = version + 1,
                    phase = 'PRIVATE', after_id = '', indexed_count = 0, attempts = 0, run_at = :now, lease_until = NULL, error_code = NULL
                WHERE tenant_id = :tenant AND workspace_id = :space AND version = :expected
                """).bind("expected", current.version());
        return rebuildWrite(statement.bind("build", generation).bind("now", now));
    }

    private Mono<Void> transition(Scope scope, long expected, String state, Instant now) {
        return rebuildWrite(scoped(scope, """
                UPDATE arte_article_search_scope SET state = :state, version = version + 1, lease_until = NULL,
                    run_at = :now, attempts = 0, error_code = NULL,
                    build_generation = CASE WHEN :state = 'CANCELLED' THEN NULL ELSE build_generation END
                WHERE tenant_id = :tenant AND workspace_id = :space AND version = :expected
                """).bind("state", state).bind("now", now).bind("expected", expected));
    }

    private static Mono<Void> rebuildWrite(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
    }

    private Mono<Void> enqueue(String kind, Scope scope, String id, long version, Instant now) {
        if (!indexEnabled) return Mono.empty();
        return database.sql("""
                SELECT source_version FROM arte_article_search_work WHERE kind = :kind AND resource_id = :id FOR UPDATE
                """).bind("kind", kind).bind("id", id).mapValue(Long.class).one().singleOptional().flatMap(previous -> {
            if (previous.isEmpty()) {
                return database.sql("""
                        INSERT INTO arte_article_search_work (kind, resource_id, tenant_id, workspace_id, source_version, state, attempts, run_at, fencing)
                        VALUES (:kind, :id, :tenant, :space, :version, 'PENDING', 0, :now, 0)
                        """).bind("kind", kind).bind("id", id).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                        .bind("version", version).bind("now", now).then();
            }
            if (previous.get() >= version) return Mono.empty();
            return database.sql("""
                    UPDATE arte_article_search_work SET source_version = :version, state = 'PENDING', attempts = 0,
                        run_at = :now, lease_until = NULL, error_code = NULL WHERE kind = :kind AND resource_id = :id
                    """).bind("kind", kind).bind("id", id).bind("version", version).bind("now", now).then();
        });
    }

    Mono<Void> publicDelivery(Scope scope, String id, long version, Instant now) {
        return enqueue("PUBLIC", scope, id, version, now);
    }

    Mono<Void> revokeArticleDelivery(Target target, Instant now) {
        var items = scoped(target, """
                UPDATE arte_article_delivery_item SET revoked = TRUE
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revoked = FALSE
                """).then();
        var publications = searchEnabled ? scoped(target, """
                SELECT id, version FROM arte_article_delivery
                WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = 'article' AND source_id = :article
                  AND kind = 'PUBLICATION' AND state = 'ACTIVE' ORDER BY id LIMIT 100 FOR UPDATE
                """).map((row, metadata) -> Map.entry(row.get("id", String.class), row.get("version", Long.class)))
                .all().collectList() : Mono.just(List.<Map.Entry<String, Long>>of());
        return items.then(publications).flatMap(active -> scoped(target, """
                UPDATE arte_article_delivery SET state = 'REVOKED', version = version + 1, mode_epoch = mode_epoch + 1,
                    credential_generation = credential_generation + 1, updated_at = :now
                WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = 'article' AND source_id = :article AND state = 'ACTIVE'
                """).bind("now", now).then().thenMany(Flux.fromIterable(active)).concatMap(row ->
                publicDelivery(target.scope(), row.getKey(), Math.incrementExact(row.getValue()), now), 1).then());
    }

    private Mono<Void> semantic(Target target, long version, Instant now) {
        return semantic(target, version, now, null);
    }

    Mono<Void> semanticBackfill(Target target, String model, Instant now) {
        return scoped(target, """
                SELECT version FROM arte_article_document
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR UPDATE
                """).mapValue(Long.class).one().flatMap(version -> semantic(target, version, now, model));
    }

    private Mono<Void> semantic(Target target, long version, Instant now, String model) {
        if (!semanticEnabled) return Mono.empty();
        var scheduledAt = now.plusSeconds(5);
        return database.sql("SELECT source_version FROM arte_article_semantic_work WHERE article_id = :article FOR UPDATE")
                .bind("article", target.articleId()).mapValue(Long.class).one().singleOptional().flatMap(previous -> {
                    if (previous.isEmpty()) {
                        return scoped(target, """
                                INSERT INTO arte_article_semantic_work (article_id, tenant_id, workspace_id, source_version, state, attempts, fencing, run_at)
                                VALUES (:article, :tenant, :space, :version, 'PENDING', 0, 0, :now)
                                """).bind("version", version).bind("now", scheduledAt).then();
                    }
                    if (previous.get() > version || (previous.get() == version && model == null)) return Mono.empty();
                    String staleModel = model == null ? "" : """
                            OR (source_version = :version AND
                            (state = 'FAILED' OR (state = 'DONE' AND (applied_model IS NULL OR applied_model <> :model))))
                            """;
                    var update = database.sql("""
                            UPDATE arte_article_semantic_work SET source_version = :version, state = 'PENDING', attempts = 0,
                               lease_until = NULL, run_at = :now WHERE article_id = :article AND (source_version < :version
                            """ + staleModel + ")").bind("article", target.articleId()).bind("version", version).bind("now", scheduledAt);
                    return (model == null ? update : update.bind("model", model)).then();
                });
    }

    Mono<Void> delivery(Target target, long revision, Instant now) {
        if (!deliveryEnabled) return Mono.empty();
        return Flux.fromArray(DeliveryKind.values()).concatMap(kind -> scoped(target, """
                SELECT id, mode, mode_epoch FROM arte_article_delivery
                WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = 'article' AND source_id = :article
                  AND kind = :kind AND state = 'ACTIVE' ORDER BY id LIMIT 100 FOR UPDATE
                """).bind("kind", kind.name()).map((row, metadata) ->
                new Delivery(row.get("id", String.class), row.get("mode", String.class), row.get("mode_epoch", Long.class))).all()
                .filter(row -> "FOLLOW".equals(row.mode())).collectList().flatMapMany(Flux::fromIterable)
                .concatMap(row -> database.sql("""
                        INSERT INTO arte_article_delivery_candidate (delivery_id, mode_epoch, revision_no, state, updated_at)
                        VALUES (:id, :epoch, :revision, 'PENDING', :now)
                        ON DUPLICATE KEY UPDATE mode_epoch = :epoch, revision_no = :revision, state = 'PENDING', updated_at = :now
                        """).bind("id", row.id()).bind("epoch", row.epoch()).bind("revision", revision).bind("now", now).then())).then();
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return scoped(target.scope(), sql).bind("article", target.articleId());
    }

    private DatabaseClient.GenericExecuteSpec scoped(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId());
    }

    /**
     * 当前交付模式与保留的模式代次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:55 ✾
     */
    private record Delivery(String id, String mode, long epoch) {
    }
}
