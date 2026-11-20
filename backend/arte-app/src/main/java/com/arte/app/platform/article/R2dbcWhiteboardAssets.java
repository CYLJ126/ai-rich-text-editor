package com.arte.app.platform.article;

import com.arte.article.application.ArticleAttachmentService;
import com.arte.article.application.ArticleWhiteboardSource.Asset;
import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Principal;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.List;

import static com.arte.article.application.ArticleAttachmentService.PART_BYTES;
import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT;

/**
 * 用当前附件权限取得白板素材，事务外检查字节，落库前重新核验并固定引用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 21:16 ✾
 */
final class R2dbcWhiteboardAssets {
    private final DatabaseClient database;
    private final R2dbcArticleWriteAccess access;
    private final ObjectProvider<ArticlePrivateObjectStore> objects;

    R2dbcWhiteboardAssets(DatabaseClient database, R2dbcArticleWriteAccess access, ObjectProvider<ArticlePrivateObjectStore> objects) {
        this.database = database;
        this.access = access;
        this.objects = objects;
    }

    Mono<List<Snapshot>> prepare(Principal principal, WorkspaceSnapshot workspace, Target article, Target inherited, List<Asset> assets) {
        return Flux.fromIterable(assets).concatMap(asset -> lockAsset(article, asset, true).flatMap(row ->
                authorize(principal, workspace, article, inherited, asset, row.descriptor())
                        .then(readParts(asset, row.storage()))
                        .map(parts -> new Snapshot(asset, row.descriptor().version(), row.storage(), row.payload(), parts))), 1).collectList();
    }

    Mono<List<Proof>> verify(List<Snapshot> snapshots) {
        return Flux.fromIterable(snapshots).concatMap(snapshot -> bytes(snapshot)
                .map(bytes -> new Proof(snapshot.asset(), snapshot.version(), imagePixels(snapshot.asset(), bytes))), 1)
                .collectList().map(proofs -> {
                    if (proofs.stream().mapToLong(Proof::pixels).sum() > 32_000_000L)
                        throw ArticleFailure.invalidCanvas("assets.totalPixels");
                    return proofs;
                });
    }

    Mono<Download> linkedDownload(Target target, Asset asset, String kind, String reference, long version) {
        return scoped(target, """
                        SELECT attachment_id FROM arte_article_attachment_link WHERE tenant_id = :tenant AND workspace_id = :space
                          AND article_id = :article AND reference_kind = :kind AND reference_id = :reference
                          AND reference_version = :version AND attachment_id = :attachment LIMIT 1
                        """).bind("kind", kind).bind("reference", reference).bind("version", version).bind("attachment", asset.attachmentId())
                .mapValue(String.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .then(Mono.defer(() -> lockAsset(target, asset, true))).flatMap(row -> readParts(asset, row.storage())
                        .map(parts -> new Download(row.name(), new Snapshot(asset, row.descriptor().version(), row.storage(), row.payload(), parts))));
    }

    Mono<Binary> download(Download download) {
        return bytes(download.snapshot()).map(payload -> new Binary(download.name(), download.snapshot().asset().mediaType(), payload));
    }

    Mono<Void> bind(Principal principal, WorkspaceSnapshot workspace, Target article, Target inherited,
                    String kind, String id, long version, List<Proof> proofs) {
        return Flux.fromIterable(proofs).concatMap(proof -> lockAsset(article, proof.asset(), false).flatMap(row -> {
            var asset = proof.asset();
            if (row.descriptor().version() != proof.version())
                return Mono.error(ArticleFailure.invalidCanvas("assets." + asset.fileId() + ".metadata"));
            return authorize(principal, workspace, article, inherited, asset, row.descriptor())
                    .then(scoped(article, """
                            INSERT INTO arte_article_attachment_link (tenant_id, workspace_id, article_id, attachment_id, reference_kind,
                                reference_id, reference_version, node_id)
                            VALUES (:tenant, :space, :article, :attachment, :kind, :id, :version, :node)
                            """).bind("attachment", asset.attachmentId()).bind("kind", kind).bind("id", id)
                            .bind("version", version).bind("node", asset.fileId()).then());
        }), 1).then(scoped(article, """
                        DELETE FROM arte_article_attachment_link WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                          AND reference_kind = :kind AND reference_id = :id AND reference_version <> :version
                        """).bind("kind", kind).bind("id", id).bind("version", version).then());
    }

    private Mono<AssetRow> lockAsset(Target target, Asset asset, boolean payload) {
        return database.sql("""
                        SELECT owner_id, file_name, media_type, byte_size, digest, version, storage_state, %s AS bytes
                        FROM arte_article_attachment WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id AND state = 'READY' FOR UPDATE
                        """.formatted(payload ? "payload" : "NULL")).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                .bind("id", asset.attachmentId()).map((row, metadata) -> {
                    if (!asset.mediaType().equals(row.get("media_type", String.class)) || asset.size() != row.get("byte_size", Long.class)
                            || !asset.sha256().equals(row.get("digest", String.class)))
                        throw ArticleFailure.invalidCanvas("assets." + asset.fileId() + ".metadata");
                    if (asset.size() > ArticleAttachmentService.packagedLimit(asset.mediaType())) throw new ArticleFailure(LIMIT_EXCEEDED);
                    var descriptor = new ResourceDescriptor(new ResourceRef(target.scope().tenantId(), ARTICLE_ATTACHMENT, asset.attachmentId()),
                            new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, target.scope().tenantId(), target.scope().workspaceId()),
                            "READY", row.get("version", Long.class), row.get("owner_id", String.class));
                    return new AssetRow(descriptor, row.get("file_name", String.class), row.get("storage_state", String.class),
                            payload ? row.get("bytes", byte[].class) : null);
                }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Void> authorize(Principal principal, WorkspaceSnapshot workspace, Target article, Target inherited,
                                 Asset asset, ResourceDescriptor descriptor) {
        return referenced(article, asset.attachmentId()).flatMap(allowed -> allowed || inherited == null || inherited.equals(article)
                        ? Mono.just(allowed) : referenced(inherited, asset.attachmentId()))
                .flatMap(allowed -> allowed ? Mono.empty() : access.requireAttachment(principal, article, workspace, descriptor));
    }

    private Mono<Boolean> referenced(Target target, String attachment) {
        return scoped(target, """
                        SELECT attachment_id FROM arte_article_attachment_link WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                          AND attachment_id = :attachment AND reference_kind IN ('CANVAS_DRAFT', 'CANVAS_VERSION') LIMIT 1
                        """).bind("attachment", attachment).mapValue(String.class).one().hasElement();
    }

    private Mono<List<Part>> readParts(Asset asset, String storage) {
        if (!storage.endsWith("_PARTS")) return Mono.just(List.of());
        return database.sql("""
                        SELECT part_no, digest, payload FROM arte_article_attachment_part WHERE attachment_id = :id ORDER BY part_no
                        """).bind("id", asset.attachmentId()).map((row, metadata) ->
                        new Part(row.get("part_no", Integer.class), row.get("digest", String.class), row.get("payload", byte[].class)))
                .all().collectList();
    }

    private Mono<byte[]> bytes(Snapshot snapshot) {
        var asset = snapshot.asset();
        if (!snapshot.storage().endsWith("_PARTS")) {
            return ("EXTERNAL".equals(snapshot.storage()) ? object(ArticleAttachmentService.objectKey(asset.attachmentId()), asset.size())
                    : Mono.justOrEmpty(snapshot.payload())).switchIfEmpty(Mono.error(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE)))
                    .map(value -> verified(value, asset.size(), asset.sha256()));
        }
        long expected = (asset.size() + PART_BYTES - 1) / PART_BYTES;
        if (snapshot.parts().size() != expected) return Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE));
        return Flux.fromIterable(snapshot.parts()).index().concatMap(indexed -> {
                    int index = Math.toIntExact(indexed.getT1());
                    var part = indexed.getT2();
                    if (index != part.index()) return Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE));
                    long size = Math.min(PART_BYTES, asset.size() - (long) index * PART_BYTES);
                    return (part.payload() == null ? object(ArticleAttachmentService.partKey(asset.attachmentId(), index), size)
                            : Mono.just(part.payload())).map(value -> verified(value, size, part.digest()));
                }, 1).collect(() -> ByteBuffer.allocate(Math.toIntExact(asset.size())), ByteBuffer::put)
                .map(buffer -> verified(buffer.array(), asset.size(), asset.sha256()));
    }

    private Mono<byte[]> object(String key, long size) {
        return Mono.defer(() -> {
            var store = objects.getIfAvailable();
            return store == null ? Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE)) : store.readAsync(key, size)
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE)));
        });
    }

    private static byte[] verified(byte[] value, long size, String digest) {
        try {
            if (value.length != size || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)).equals(digest))
                throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
            return value;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static long imagePixels(Asset asset, byte[] value) {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(value))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw ArticleFailure.invalidCanvas("assets." + asset.fileId() + ".image");
            var reader = readers.next();
            try {
                reader.setInput(stream);
                return (long) reader.getWidth(0) * reader.getHeight(0);
            } finally {
                reader.dispose();
            }
        } catch (IOException failure) {
            throw ArticleFailure.invalidCanvas("assets." + asset.fileId() + ".image");
        }
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                .bind("article", target.articleId());
    }

    /**
     * 当前事务中读到的素材元数据和本地字节。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 21:16 ✾
     */
    private record AssetRow(ResourceDescriptor descriptor, String name, String storage, byte[] payload) {
    }

    /**
     * 可在事务外读取和解码的素材快照。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 21:16 ✾
     */
    record Snapshot(Asset asset, long version, String storage, byte[] payload, List<Part> parts) {
        boolean usesObjectStore() {
            return "EXTERNAL".equals(storage) || parts.stream().anyMatch(part -> part.payload() == null);
        }
    }

    /**
     * 固定画布附件的文件名和事务内读取的字节索引。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 08:59 ✾
     */
    record Download(String name, Snapshot snapshot) {
    }

    /**
     * 单个素材分片的物理数据或外部引用。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 21:16 ✾
     */
    private record Part(int index, String digest, byte[] payload) {
    }

    /**
     * 已校验摘要和图像尺寸的素材凭据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 21:16 ✾
     */
    record Proof(Asset asset, long version, long pixels) {
    }
}
