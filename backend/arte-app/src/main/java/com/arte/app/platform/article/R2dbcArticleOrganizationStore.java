package com.arte.app.platform.article;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.CollectionView;
import com.arte.article.contract.ArticleOrganization.Folder;
import com.arte.article.contract.ArticleOrganization.Position;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleOrganizationStore.CatalogRank;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.changedOne;
import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.written;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;
import static com.arte.article.contract.ArticleOrganization.MAX_FOLDER_DEPTH;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;

/**
 * 在调用方的目录授权事务内读取和更新文件夹、文章位置、知识集合和成员关系。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:33 ✾
 */
final class R2dbcArticleOrganizationStore {
    private final DatabaseClient database;

    R2dbcArticleOrganizationStore(DatabaseClient database) {
        this.database = database;
    }

    Mono<Void> insertFolder(Target target, Folder folder, String subject, Instant now, CommandMeta meta) {
        DatabaseClient.GenericExecuteSpec insert = scoped(target, """
                INSERT INTO arte_article_folder (id, tenant_id, workspace_id, parent_id, name, sort_rank, state, version,
                    created_by, updated_by, created_at, updated_at)
                VALUES (:article, :tenant, :space, :parent, :name, :rank, 'ACTIVE', 0, :subject, :subject, :now, :now)
                """).bind("name", folder.name()).bind("rank", folder.rank()).bind("subject", subject).bind("now", now);
        insert = folder.parentId() == null ? insert.bindNull("parent", String.class) : insert.bind("parent", folder.parentId());
        return written(insert, meta);
    }

    Mono<CurrentFolder> lockedFolder(Target target) {
        return scoped(target, """
                        SELECT parent_id, name, sort_rank, state, version FROM arte_article_folder
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR UPDATE
                        """).map((row, metadata) -> new CurrentFolder(new Folder(target.scope(), target.articleId(),
                        row.get("parent_id", String.class), row.get("name", String.class), row.get("sort_rank", Long.class),
                        row.get("version", Long.class)), row.get("state", String.class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Void> updateFolder(Target target, Folder next, String state, String actor, long expected, Instant now, CommandMeta meta) {
        DatabaseClient.GenericExecuteSpec sql = scoped(target, """
                UPDATE arte_article_folder SET parent_id = :parent, name = :name, sort_rank = :rank, state = :state,
                    version = :version, updated_by = :actor, updated_at = :now
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND version = :expected
                """).bind("name", next.name()).bind("rank", next.rank()).bind("state", state).bind("version", next.version())
                .bind("actor", actor).bind("now", now).bind("expected", expected);
        String parent = next.parentId();
        DatabaseClient.GenericExecuteSpec update = parent == null ? sql.bindNull("parent", String.class) : sql.bind("parent", parent);
        return written(update, meta);
    }

    Mono<List<String>> lockFolderChildren(Target folder, int limit, long offset) {
        return scoped(folder, """
                        SELECT id FROM arte_article_folder WHERE tenant_id = :tenant AND workspace_id = :space
                          AND parent_id = :article AND state = 'ACTIVE' ORDER BY sort_rank, id LIMIT :limit OFFSET :offset FOR UPDATE
                        """).bind("limit", limit).bind("offset", offset).mapValue(String.class).all().collectList();
    }

    Mono<Void> requireEmptyFolder(Target folder) {
        return scoped(folder, """
                        SELECT id FROM arte_article_folder WHERE tenant_id = :tenant AND workspace_id = :space
                          AND parent_id = :article AND state = 'ACTIVE' LIMIT 1 FOR UPDATE
                        """).mapValue(String.class).one().switchIfEmpty(scoped(folder, """
                        SELECT article_id FROM arte_article_location WHERE tenant_id = :tenant AND workspace_id = :space
                          AND folder_id = :article LIMIT 1 FOR UPDATE
                        """).mapValue(String.class).one()).hasElement().flatMap(occupied -> occupied
                        ? Mono.error(new ArticleFailure(VERSION_CONFLICT)) : Mono.empty());
    }

    Mono<List<CatalogRank>> lockCatalogRanks(Scope scope, String parent, boolean folders) {
        String candidates = folders ? """
                        SELECT id, sort_rank FROM arte_article_folder WHERE tenant_id = :tenant AND workspace_id = :space
                          AND state = 'ACTIVE' AND parent_id <=> :parent ORDER BY sort_rank, id FOR UPDATE
                        """ : """
                        SELECT l.article_id AS id, l.sort_rank FROM arte_article_location l
                        WHERE l.tenant_id = :tenant AND l.workspace_id = :space AND l.folder_id <=> :parent AND EXISTS (
                            SELECT 1 FROM arte_article_document d WHERE d.tenant_id = l.tenant_id AND d.workspace_id = l.workspace_id
                                AND d.id = l.article_id AND d.state = 'ACTIVE')
                        ORDER BY l.sort_rank, l.article_id FOR UPDATE
                        """;
        DatabaseClient.GenericExecuteSpec query = database.sql(candidates).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId());
        return (parent == null ? query.bindNull("parent", String.class) : query.bind("parent", parent))
                .map((row, metadata) -> new CatalogRank(row.get("id", String.class), row.get("sort_rank", Long.class))).all().collectList();
    }

    Mono<Void> relabelCatalogRanks(Scope scope, List<CatalogRank> ranks, boolean folders) {
        String table = folders ? "arte_article_folder" : "arte_article_location";
        String id = folders ? "id" : "article_id";
        return Flux.fromIterable(ranks).concatMap(rank -> scoped(new Target(scope, rank.id()), """
                        UPDATE %s SET sort_rank = :rank, version = version + 1
                        WHERE tenant_id = :tenant AND workspace_id = :space AND %s = :article
                        """.formatted(table, id)).bind("rank", rank.rank()).then(), 1).then();
    }

    Mono<Position> position(Target target, boolean lock) {
        return scoped(target, """
                        SELECT folder_id, sort_rank, version FROM arte_article_location
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                        """ + (lock ? " FOR UPDATE" : " FOR SHARE")).map((row, metadata) -> new Position(target.articleId(), row.get("folder_id", String.class),
                        row.get("sort_rank", Long.class), row.get("version", Long.class))).one();
    }

    Mono<Void> updatePosition(Target target, Position next, long expectedVersion, boolean moved, Instant now, CommandMeta meta) {
        DatabaseClient.GenericExecuteSpec sql = scoped(target, """
                UPDATE arte_article_location SET folder_id = :folder, sort_rank = :rank, version = :next, updated_at = :now,
                    membership_generation = membership_generation + :generationIncrement
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND version = :expected
                """).bind("rank", next.rank()).bind("next", next.version()).bind("now", now).bind("expected", expectedVersion)
                .bind("generationIncrement", moved ? 1 : 0);
        String folder = next.folderId();
        DatabaseClient.GenericExecuteSpec update = folder == null ? sql.bindNull("folder", String.class) : sql.bind("folder", folder);
        return written(update, meta);
    }

    Mono<Void> restorePosition(Target target, String folder, long expectedVersion, Instant now) {
        DatabaseClient.GenericExecuteSpec statement = scoped(target, """
                UPDATE arte_article_location SET folder_id = :folder, sort_rank = 0, version = :next, updated_at = :now,
                    membership_generation = membership_generation + 1
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND version = :expected
                """).bind("next", Math.incrementExact(expectedVersion)).bind("expected", expectedVersion).bind("now", now);
        return changedOne(folder == null ? statement.bindNull("folder", String.class) : statement.bind("folder", folder));
    }

    Mono<Void> insertCollection(Target target, String title, String description, String cover, String subject, Instant accepted, CommandMeta meta) {
        DatabaseClient.GenericExecuteSpec insert = scoped(target, """
                INSERT INTO arte_article_collection (id, tenant_id, workspace_id, name, description, cover_ref, state,
                    version, membership_version, created_by, updated_at)
                VALUES (:article, :tenant, :space, :name, :description, :cover, 'ACTIVE', 0, 0, :subject, :now)
                """).bind("name", title).bind("description", description).bind("subject", subject).bind("now", accepted);
        insert = cover == null ? insert.bindNull("cover", String.class) : insert.bind("cover", cover);
        return written(insert, meta);
    }

    Mono<Void> updateCollection(Target target, CollectionView updated, String state, long expected, Instant now, CommandMeta meta) {
        ResourceCollection collection = updated.collection();
        String cover = updated.cover();
        DatabaseClient.GenericExecuteSpec sql = scoped(target, """
                UPDATE arte_article_collection SET name = :name, description = :description, cover_ref = :cover,
                    state = :state, version = :version, updated_at = :time
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND version = :expected
                """).bind("name", collection.name()).bind("description", collection.description()).bind("state", state).bind("version", collection.version())
                .bind("time", now).bind("expected", expected);
        DatabaseClient.GenericExecuteSpec update = cover == null ? sql.bindNull("cover", String.class) : sql.bind("cover", cover);
        return written(update, meta);
    }

    Mono<CurrentCollection> currentCollection(Target target, ResourceRef ref) {
        return scoped(target, """
                        SELECT name, description, cover_ref, state, version, membership_version FROM arte_article_collection
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR UPDATE
                        """).map((row, metadata) -> new CurrentCollection(new CollectionView(new ResourceCollection(target.scope(), ref, ARTICLE,
                        row.get("name", String.class), row.get("description", String.class), row.get("version", Long.class),
                        row.get("membership_version", Long.class)), row.get("cover_ref", String.class)), row.get("state", String.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Void> advanceCollectionMembers(Target target, long expected, long next, CommandMeta meta) {
        return written(scoped(target, """
                UPDATE arte_article_collection SET membership_version = :next
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND membership_version = :expected
                """).bind("next", next).bind("expected", expected), meta);
    }

    Mono<List<CollectionRelation>> selectedRelations(Target target, List<ResourceRef> members) {
        if (members.isEmpty()) {
            return Mono.just(List.of());
        }
        return scoped(target, """
                        SELECT article_id, sort_rank FROM arte_article_collection_item
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND active_slot = 1
                          AND article_id IN (:members) ORDER BY sort_rank, article_id FOR UPDATE
                        """).bind("members", members.stream().map(ResourceRef::resourceId).toList())
                .map((row, metadata) -> new CollectionRelation(row.get("article_id", String.class), row.get("sort_rank", Long.class)))
                .all().collectList();
    }

    Mono<Void> reorderCollectionMembers(Target target, List<ResourceRef> actual, List<CollectionRelation> original) {
        return Flux.range(0, actual.size()).concatMap(index -> scoped(target, """
                        UPDATE arte_article_collection_item SET sort_rank = :rank
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND article_id = :member AND active_slot = 1
                        """).bind("rank", original.get(index).rank()).bind("member", actual.get(index).resourceId()).then(), 1).then();
    }

    Mono<Long> lastCollectionRank(Target target) {
        return scoped(target, """
                        SELECT sort_rank FROM arte_article_collection_item
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND active_slot = 1
                        ORDER BY sort_rank DESC LIMIT 1 FOR UPDATE
                        """).mapValue(Long.class).one().defaultIfEmpty(0L);
    }

    Mono<Long> nextCollectionGeneration(Target target, String article) {
        return scoped(target, """
                                    SELECT relation_generation FROM arte_article_collection_item
                                    WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND article_id = :member
                                    ORDER BY relation_generation DESC LIMIT 1 FOR UPDATE
                                    """).bind("member", article).mapValue(Long.class).one().defaultIfEmpty(0L).map(Math::incrementExact);
    }

    Mono<Void> addCollectionMember(Target target, String article, long generation, long rank, String actor, Instant now, CommandMeta meta) {
        return written(scoped(target, """
                                            INSERT INTO arte_article_collection_item (tenant_id, workspace_id, collection_id, article_id,
                                                relation_generation, active_slot, sort_rank, added_by, added_at)
                                            VALUES (:tenant, :space, :article, :member, :generation, 1, :rank, :actor, :now)
                                            """).bind("member", article).bind("generation", generation).bind("rank", rank).bind("actor", actor).bind("now", now), meta);
    }

    Mono<Void> removeCollectionMember(Target target, ResourceRef member, CommandMeta meta) {
        return written(scoped(target, """
                        UPDATE arte_article_collection_item SET active_slot = NULL
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND article_id = :member AND active_slot = 1
                        """).bind("member", member.resourceId()), meta);
    }

    Mono<List<Folder>> folderEntries(Scope scope, String parent, boolean trashed, long offset, int limit) {
        String condition = trashed ? "state = 'TRASHED' ORDER BY updated_at DESC, id" : "state = 'ACTIVE' AND parent_id <=> :parent ORDER BY sort_rank, id";
        DatabaseClient.GenericExecuteSpec query = database.sql("""
                        SELECT id, parent_id, name, sort_rank, version FROM arte_article_folder
                        WHERE tenant_id = :tenant AND workspace_id = :space AND
                        """ + condition + " LIMIT :limit OFFSET :offset" + (trashed ? " FOR SHARE" : ""))
                .bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("limit", limit).bind("offset", offset);
        if (!trashed) {
            query = parent == null ? query.bindNull("parent", String.class) : query.bind("parent", parent);
        }
        return query.map((row, metadata) -> new Folder(scope, row.get("id", String.class), row.get("parent_id", String.class),
                row.get("name", String.class), row.get("sort_rank", Long.class), row.get("version", Long.class))).all().collectList();
    }

    Mono<List<Folder>> folderAncestors(Scope scope, String folderId) {
        return database.sql("""
                        WITH RECURSIVE ancestors (id, parent_id, name, sort_rank, version, depth) AS (
                            SELECT id, parent_id, name, sort_rank, version, 1
                            FROM arte_article_folder
                            WHERE tenant_id = :tenant AND workspace_id = :space AND id = :folder AND state = 'ACTIVE'
                            UNION ALL
                            SELECT parent.id, parent.parent_id, parent.name, parent.sort_rank, parent.version, child.depth + 1
                            FROM ancestors child JOIN arte_article_folder parent ON parent.id = child.parent_id
                            WHERE parent.tenant_id = :tenant AND parent.workspace_id = :space AND parent.state = 'ACTIVE'
                              AND child.depth <= :maxDepth
                        )
                        SELECT id, parent_id, name, sort_rank, version FROM ancestors ORDER BY depth
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                .bind("folder", folderId).bind("maxDepth", MAX_FOLDER_DEPTH)
                .map((row, metadata) -> new Folder(scope, row.get("id", String.class), row.get("parent_id", String.class),
                        row.get("name", String.class), row.get("sort_rank", Long.class), row.get("version", Long.class)))
                .all().collectList();
    }

    Mono<List<FolderArticleCandidate>> folderArticleCandidates(Scope scope, String parent, long offset, int limit) {
        DatabaseClient.GenericExecuteSpec query = database.sql("""
                        SELECT l.article_id, d.state, d.version, d.created_by, d.access_restriction_mode
                        FROM arte_article_location l JOIN arte_article_document d
                          ON d.tenant_id = l.tenant_id AND d.workspace_id = l.workspace_id AND d.id = l.article_id
                        WHERE l.tenant_id = :tenant AND l.workspace_id = :space AND d.state = 'ACTIVE' AND l.folder_id <=> :parent
                        ORDER BY l.sort_rank, l.article_id LIMIT :limit OFFSET :offset
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("limit", limit).bind("offset", offset);
        return (parent == null ? query.bindNull("parent", String.class) : query.bind("parent", parent))
                .map((row, metadata) -> new FolderArticleCandidate(row.get("article_id", String.class), row.get("state", String.class),
                        row.get("version", Long.class), row.get("created_by", String.class), row.get("access_restriction_mode", String.class)))
                .all().collectList();
    }

    /**
     * 按目录顺序读取的文章及同次查询取得的验权事实。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/10 ✾
     */
    record FolderArticleCandidate(String articleId, String state, long version, String creator, String restriction) {}

    Mono<List<Summary>> folderArticleSummaries(Scope scope, List<String> ids) {
        if (ids.isEmpty()) {
            return Mono.just(List.of());
        }
        return database.sql("""
                        SELECT d.id, d.title, d.author_display, d.updated_by, d.version, d.current_revision, d.updated_at, r.metadata_snapshot
                        FROM arte_article_document d LEFT JOIN arte_article_revision r ON r.tenant_id = d.tenant_id
                          AND r.workspace_id = d.workspace_id AND r.article_id = d.id AND r.revision_no = d.current_revision
                        WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id IN (:ids)
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("ids", ids).map((row, metadata) -> {
                    Summary summary = new Summary(scope, row.get("id", String.class), row.get("title", String.class), row.get("author_display", String.class),
                            row.get("updated_by", String.class), row.get("version", Long.class), row.get("current_revision", Long.class),
                            row.get("updated_at", Instant.class), null);
                    String saved = row.get("metadata_snapshot", String.class);
                    return saved == null ? summary : summary.withMetadata(ArticleDocumentCodec.readRevisionMetadata(saved).metadata());
                }).all().collectMap(Summary::articleId).map(summaries -> {
                    if (summaries.size() != ids.size()) {
                        throw new ArticleFailure(NOT_FOUND);
                    }
                    return ids.stream().map(summaries::get).toList();
                });
    }

    Mono<CollectionView> collection(Target target, ResourceRef ref) {
        return scoped(target, """
                        SELECT name, description, cover_ref, version, membership_version FROM arte_article_collection
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR SHARE
                        """).map((row, metadata) -> collectionRow(target.scope(), ref, row)).one();
    }

    Mono<List<CollectionView>> collectionCandidates(Scope scope, boolean trashed, String after, int limit) {
        return database.sql("""
                        SELECT id, name, description, cover_ref, version, membership_version FROM arte_article_collection
                        WHERE tenant_id = :tenant AND workspace_id = :space AND state = :state AND id > :after
                        ORDER BY id LIMIT :limit FOR SHARE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("state", trashed ? "TRASHED" : "ACTIVE")
                .bind("after", after).bind("limit", limit).map((row, metadata) -> collectionRow(scope,
                        new ResourceRef(scope.tenantId(), COLLECTION, row.get("id", String.class)), row)).all().collectList();
    }

    private static CollectionView collectionRow(Scope scope, ResourceRef ref, Row row) {
        ResourceCollection collection = new ResourceCollection(scope, ref, ARTICLE, row.get("name", String.class), row.get("description", String.class),
                row.get("version", Long.class), row.get("membership_version", Long.class));
        return new CollectionView(collection, row.get("cover_ref", String.class));
    }

    Mono<Long> membershipVersion(Target target) {
        return scoped(target, """
                        SELECT membership_version FROM arte_article_collection
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR SHARE
                        """).mapValue(Long.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<List<String>> collectionMembers(Target container, int limit, long offset) {
        return scoped(container, """
                        SELECT article_id FROM arte_article_collection_item
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND active_slot = 1
                        ORDER BY sort_rank, article_id LIMIT :limit OFFSET :offset FOR SHARE
                        """).bind("limit", limit).bind("offset", offset).mapValue(String.class).all().collectList();
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    /**
     * 同一事务中锁定的目录资料与当前状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:40 ✾
     */
    record CurrentFolder(Folder folder, String state) { }

    /**
     * 同一事务内锁定的集合资料及生命周期状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:22 ✾
     */
    record CurrentCollection(CollectionView view, String state) { }

    /**
     * 集合中当前成员的文章标识和排序位置。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:28 ✾
     */
    record CollectionRelation(String articleId, long rank) { }
}
