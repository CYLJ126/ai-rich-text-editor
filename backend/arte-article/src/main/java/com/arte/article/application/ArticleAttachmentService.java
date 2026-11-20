package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Draft;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAttachmentStore;
import com.arte.article.infrastructure.ArticleAttachmentStore.*;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.FileImageInputStream;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleOrganizationCommands.expect;
import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleCollaboration.ATTACHMENT_RESULT;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT;
import static com.arte.core.constant.platform.PlatformResourceTypes.WORKSPACE;

/**
 * 处理私有附件上传、正文引用和受权下载。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleAttachmentService implements AutoCloseable {

    /**
     * 正文附件上传上限为 512 MiB。
     */
    public static final int MAX_BYTES = 512 * 1024 * 1024;
    /**
     * 附件以内联方式存储时允许的最大字节数。
     */
    public static final int INLINE_BYTES = 8 * 1024 * 1024;
    /**
     * 超过内联存储上限的附件按 4 MiB 分块保存。
     */
    public static final int PART_BYTES = 4 * 1024 * 1024;
    /**
     * 单张打包 PNG 和一次公开交付的派生图片总量共用此字节上限。
     */
    static final int MAX_PACKAGED_IMAGE_BYTES = 16 * 1024 * 1024;
    /**
     * 用于解析文章正文 JSON 并提取附件引用。
     */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /**
     * 普通下载附件使用的 MIME 类型。
     */
    public static final String DOWNLOAD_MEDIA_TYPE = "application/octet-stream";
    /**
     * 根据受支持的文件扩展名查找对应的媒体 MIME 类型。
     */
    private static final Map<String, String> MEDIA_BY_EXTENSION = Map.ofEntries(
            Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"), Map.entry("wav", "audio/wav"), Map.entry("mp3", "audio/mpeg"),
            Map.entry("mp4", "video/mp4"), Map.entry("m4v", "video/mp4"),
            Map.entry("mov", "video/quicktime"), Map.entry("webm", "video/webm"));
    /**
     * 上传时允许作为图片、音频或视频识别的 MIME 类型集合。
     */
    private static final Set<String> MEDIA = Set.copyOf(MEDIA_BY_EXTENSION.values());
    /**
     * 图片解码前校验的像素总数上限。
     */
    private static final long MAX_IMAGE_PIXELS = 16_000_000L;
    /**
     * 标识附件引用表中的文章封面引用。
     */
    private static final String COVER = "COVER";
    private final ArticleAttachmentStore store;
    private final ArticleJdbcStore articles;
    private final ArticleOrganizationCommands commands;
    private final ArticleResourceAccess descriptors;
    private final ResourceRegistrationService registration;
    private final JdbcTransactionRunner transactions;
    private final ArticlePrivateObjectStore objectStore;
    private final ArticleDownloadPrefetch downloadPrefetch = new ArticleDownloadPrefetch();

    public ArticleAttachmentService(ArticleAttachmentStore store, ArticleJdbcStore articles, ArticleOrganizationCommands commands,
                                    ArticleResourceAccess descriptors, ResourceRegistrationService registration,
                                    JdbcTransactionRunner transactions) {
        this(store, articles, commands, descriptors, registration, transactions, null);
    }

    public ArticleAttachmentService(ArticleAttachmentStore store, ArticleJdbcStore articles, ArticleOrganizationCommands commands,
                                    ArticleResourceAccess descriptors, ResourceRegistrationService registration,
                                    JdbcTransactionRunner transactions, ArticlePrivateObjectStore objectStore) {
        this.objectStore = objectStore;
        this.store = store;
        this.articles = articles;
        this.commands = commands;
        this.descriptors = descriptors;
        this.registration = registration;
        this.transactions = transactions;
    }

    @Override
    public void close() {
        downloadPrefetch.close();
    }

    public CommandReceipt<Attachment> ticket(TrustedActor actor, Scope scope, CommandMeta meta,
                                             String name, String media, long size, String digest) {
        return ticket(actor, scope, meta, name, media, size, digest, MAX_BYTES);
    }

    private CommandReceipt<Attachment> ticket(TrustedActor actor, Scope scope, CommandMeta meta, String name,
                                              String media, long size, String digest, int maxBytes) {
        String safe = validateManifest(name, media, size, digest, maxBytes);
        return commands.execute(actor, scope, meta, "article:attachment:ticket", ATTACHMENT_RESULT, Attachment.class,
                List.of(safe, media, Long.toString(size), digest), List.of(request(scope, workspace(scope), ARTICLE_ATTACHMENT_CREATE)),
                value -> owned(actor, scope, value.id(), true), operation -> {
                    Instant now = commands.now();
                    Attachment ticket = new Attachment(scope, commands.id(), safe, media, size, digest,
                            "UPLOADING", 0, now.plus(size > INLINE_BYTES ? 60 : 15, ChronoUnit.MINUTES));
                    store.create(ticket, subject(actor), now);
                    registration.registerCreated(actor, descriptors.findCurrent(ref(scope, ticket.id())).orElseThrow(),
                            new CommandMeta(operation, meta.traceId()));
                    commands.changed(actor, scope, "article:attachment:ticket", operation, ticket.id(), 0);
                    return new Result<>(ticket, 0);
                });
    }

    public static String validateManifest(String name, String media, long size, String digest) {
        return validateManifest(name, media, size, digest, MAX_BYTES);
    }

    static String validateManifest(String name, String media, long size, String digest, int maxBytes) {
        String safe = name == null ? "" : name.strip();
        if (safe.isEmpty() || safe.length() > 200 || safe.chars().anyMatch(c -> Character.isISOControl(c) || c == '/' || c == '\\')
                || media == null || (!MEDIA.contains(media) && !DOWNLOAD_MEDIA_TYPE.equals(media))
                || size < 1 || size > maxBytes || digest == null
                || !digest.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("invalid upload manifest");
        }
        return safe;
    }

    public CommandReceipt<Attachment> complete(TrustedActor actor, Scope scope, CommandMeta meta, String id, byte[] bytes) {
        if (bytes.length > INLINE_BYTES) {
            return complete(actor, scope, meta, id, new ByteArrayInputStream(bytes), bytes.length, () -> actor);
        }
        return complete(actor, scope, meta, id, bytes, MAX_BYTES);
    }

    public CommandReceipt<Attachment> complete(TrustedActor actor, Scope scope, CommandMeta meta, String id,
                                               InputStream body, long declaredSize, Supplier<TrustedActor> currentActor) {
        if (declaredSize > MAX_BYTES) throw new ArticleFailure(LIMIT_EXCEEDED);
        Attachment snapshot = transactions.readOnly(() -> {
            if (!commands.allows(actor, scope, workspace(scope), ARTICLE_ATTACHMENT_CREATE)) {
                throw new ArticleFailure(ACCESS_DENIED);
            }
            return owned(actor, scope, id, false).view();
        });
        if (declaredSize >= 0 && snapshot.size() != declaredSize) throw new ArticleFailure(ATTACHMENT_UPLOAD_MISMATCH);
        if (snapshot.size() <= INLINE_BYTES) {
            try {
                byte[] bytes = body.readNBytes((int) snapshot.size() + 1);
                return transactions.required(() -> complete(currentActor.get(), scope, meta, id, bytes, INLINE_BYTES));
            } catch (IOException failure) {
                throw new ArticleFailure(INVALID_DOCUMENT);
            }
        }
        try (var staged = ArticleUploadFile.create()) {
            staged.receive(body, snapshot.size(), MAX_BYTES);
            return completeStaged(currentActor, scope, meta, snapshot, staged);
        } catch (IOException failure) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
    }

    private CommandReceipt<Attachment> completeStaged(Supplier<TrustedActor> currentActor, Scope scope, CommandMeta meta,
                                                      Attachment snapshot, ArticleUploadFile staged) throws IOException {
        String id = snapshot.id();
        validateStagedUpload(snapshot, staged);
        return transactions.required(() -> completeReady(currentActor.get(), scope, meta, id, snapshot.digest(), until -> {
            try (var input = Files.newInputStream(staged.path())) {
                for (int part = 0; part < partCount(snapshot.size()); part++) {
                    int size = partSize(snapshot.size(), part);
                    byte[] bytes = input.readNBytes(size);
                    if (bytes.length != size) throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
                    store.appendPart(id, part, ArticleAnchors.digest(bytes), bytes);
                }
                return store.readyParts(scope, id, until, objectStore != null);
            } catch (IOException failure) {
                throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
            }
        }));
    }

    public static void validateStagedUpload(Attachment attachment, ArticleUploadFile staged) throws IOException {
        if (Files.size(staged.path()) != attachment.size() || !staged.digest().equals(attachment.digest())) {
            throw new ArticleFailure(ATTACHMENT_UPLOAD_MISMATCH);
        }
        inspect(attachment.mediaType(), staged);
    }

    String storePackaged(TrustedActor actor, Scope scope, CommandMeta meta, String name, String media, byte[] bytes) {
        int limit = packagedLimit(media);
        Attachment ticket = ticket(actor, scope, meta, name, media, bytes.length, ArticleAnchors.digest(bytes), limit).value();
        return complete(actor, scope, meta, ticket.id(), bytes, limit).value().id();
    }

    public static int packagedLimit(String media) {
        // 一张公开派生 PNG 可能比原始图片大。恢复其包或创建副本时保留交付字节。
        return "image/png".equals(media) ? MAX_PACKAGED_IMAGE_BYTES : INLINE_BYTES;
    }

    public record ClipboardAttachment(String id, String mediaType) {
    }

    public record ClipboardAttachments(Map<String, ClipboardAttachment> attachments) {
    }

    public ClipboardAttachments copyForPaste(TrustedActor actor, Scope source, Target target,
                                             CommandMeta meta, List<String> attachmentIds) {
        Objects.requireNonNull(source);
        if (attachmentIds == null || attachmentIds.isEmpty() || attachmentIds.size() > 32) {
            throw new IllegalArgumentException("invalid clipboard attachments");
        }
        attachmentIds.forEach(ArticleContracts::resourceId);
        var ids = attachmentIds.stream().distinct().sorted().toList();
        Scope destination = target.scope();
        boolean crossWorkspace = !source.equals(destination);
        var checks = new ArrayList<>(List.of(request(destination, ArticleCollaborationService.ref(target), ARTICLE_EDIT)));
        if (crossWorkspace) {
            checks.add(request(destination, workspace(destination), ARTICLE_ATTACHMENT_CREATE));
        }
        for (String id : ids) {
            checks.add(request(source, ref(source, id), ARTICLE_ATTACHMENT_READ));
            if (!crossWorkspace) {
                checks.add(request(destination, ref(destination, id), ARTICLE_ATTACHMENT_ATTACH));
            }
        }
        return commands.guarded(actor, checks, () -> {
            Map<String, ClipboardAttachment> mapping = new LinkedHashMap<>();
            for (String id : ids) {
                Attachment original = requireReady(source, id);
                String targetId = id;
                if (crossWorkspace) {
                    String key = DefaultCommandExecutor.digest(List.of("article:attachment:paste", meta.operationKey(),
                            source.tenantId(), source.workspaceId(), target.articleId(), id));
                    targetId = copyBytes(actor, original, destination, new CommandMeta(key, meta.traceId()));
                    commands.requireCurrent(actor, destination, ref(destination, targetId), ARTICLE_ATTACHMENT_ATTACH);
                    requireReady(destination, targetId);
                }
                mapping.put(id, new ClipboardAttachment(targetId, original.mediaType()));
            }
            return new ClipboardAttachments(mapping);
        });
    }

    private String copyBytes(TrustedActor actor, Attachment original, Scope destination, CommandMeta meta) {
        if (original.size() <= INLINE_BYTES) {
            Binary file = bytes(original.scope(), original.id());
            return storePackaged(actor, destination, meta, file.name(), file.mediaType(), file.bytes());
        }
        try (var staged = ArticleUploadFile.create()) {
            try (var out = Files.newOutputStream(staged.path())) {
                transfer(original.scope(), original.id(), 0, original.size(), out, false);
            }
            Attachment copy = ticket(actor, destination, meta, original.name(), original.mediaType(), original.size(), original.digest()).value();
            return completeStaged(() -> actor, destination, meta, copy, staged).value().id();
        } catch (IOException failure) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
    }

    private Attachment requireReady(Scope scope, String id) {
        Attachment attachment = get(scope, id, true).view();
        if (!attachment.state().equals("READY")) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return attachment;
    }

    private CommandReceipt<Attachment> complete(TrustedActor actor, Scope scope, CommandMeta meta, String id,
                                                byte[] bytes, int maxBytes) {
        if (bytes.length > maxBytes) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        Row snapshot = transactions.isTransactionActive() ? owned(actor, scope, id, false)
                : transactions.readOnly(() -> owned(actor, scope, id, false));
        validateInlineUpload(snapshot.view(), bytes);
        return completeReady(actor, scope, meta, id, snapshot.view().digest(),
                until -> store.ready(scope, id, bytes, until, objectStore != null));
    }

    public static void validateInlineUpload(Attachment attachment, byte[] bytes) {
        if (attachment.size() != bytes.length || !attachment.digest().equals(ArticleAnchors.digest(bytes))) {
            throw new ArticleFailure(ATTACHMENT_UPLOAD_MISMATCH);
        }
        inspect(attachment.mediaType(), bytes);
    }

    private CommandReceipt<Attachment> completeReady(TrustedActor actor, Scope scope, CommandMeta meta, String id, String digest,
                                                     Predicate<Instant> readyWriter) {
        return commands.execute(actor, scope, meta, "article:attachment:complete", ATTACHMENT_RESULT, Attachment.class,
                List.of(id, digest), List.of(request(scope, workspace(scope), ARTICLE_ATTACHMENT_CREATE)),
                value -> owned(actor, scope, value.id(), true), operation -> {
                    Attachment old = owned(actor, scope, id, true).view();
                    expect(old.state().equals("UPLOADING") && old.expiresAt().isAfter(commands.now()));
                    expect(readyWriter.test(commands.now().plus(1, ChronoUnit.DAYS)));
                    Attachment ready = owned(actor, scope, id, true).view();
                    commands.changed(actor, scope, "article:attachment:ready", operation, id, ready.version());
                    return new Result<>(ready, ready.version());
                });
    }

    public CommandReceipt<Attachment> retire(TrustedActor actor, Scope scope, CommandMeta meta, String id, long expected) {
        ArticleContracts.version(expected);
        return commands.execute(actor, scope, meta, "article:attachment:retire", ATTACHMENT_RESULT, Attachment.class,
                List.of(id, Long.toString(expected)), List.of(request(scope, workspace(scope), WORKSPACE_READ)),
                value -> owned(actor, scope, value.id(), true), operation -> {
                    commands.requireCurrent(actor, scope, ref(scope, id), ARTICLE_ATTACHMENT_DELETE);
                    Attachment old = owned(actor, scope, id, true).view();
                    expect(old.version() == expected && !store.referenced(id));
                    expect(store.retire(scope, id, expected, commands.now(), subject(actor)));
                    commands.changed(actor, scope, "article:attachment:retired", operation, id, expected + 1);
                    return new Result<>(owned(actor, scope, id, true).view(), expected + 1);
                });
    }

    public Binary independent(TrustedActor actor, Scope scope, String id) {
        return transactions.readOnly(() -> {
            requireIndependent(actor, scope, id);
            return bytes(scope, id);
        });
    }

    public Binary referenced(TrustedActor actor, Target target, String id, long revision, String draftId) {
        return transactions.readOnly(() -> {
            requireReferenced(actor, target, id, revision, draftId);
            return bytes(target.scope(), id);
        });
    }

    @FunctionalInterface
    public interface Transfer {
        void write(long offset, long length, OutputStream output) throws IOException;
    }

    public record Download(String name, String mediaType, long size, Transfer transfer) {
    }

    public Download download(TrustedActor actor, Scope scope, String id, String articleId, Long revision, String draftId) {
        return transactions.readOnly(() -> {
            if (articleId == null && revision == null && draftId == null) requireIndependent(actor, scope, id);
            else {
                if (articleId == null || revision == null)
                    throw new IllegalArgumentException("attachment reference required");
                requireReferenced(actor, new Target(scope, articleId), id, revision, draftId);
            }
            Content file = content(scope, id);
            return new Download(file.name(), file.mediaType(), file.size(), (offset, length, output) -> {
                try {
                    transactions.readOnly(() -> {
                        try {
                            transfer(scope, id, offset, length, output, true);
                            return null;
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                    });
                } catch (UncheckedIOException failure) {
                    throw failure.getCause();
                }
            });
        });
    }

    private void requireIndependent(TrustedActor actor, Scope scope, String id) {
        ArticleContracts.resourceId(id);
        if (!commands.allows(actor, scope, ref(scope, id), ARTICLE_ATTACHMENT_READ))
            throw new ArticleFailure(NOT_FOUND);
    }

    private void requireReferenced(TrustedActor actor, Target target, String id, long revision, String draftId) {
        ArticleContracts.version(revision);
        ArticleContracts.resourceId(id);
        if (!commands.allows(actor, target.scope(), ArticleCollaborationService.ref(target), ARTICLE_READ)) {
            throw new ArticleFailure(NOT_FOUND);
        }
        if (draftId != null) {
            Draft draft = articles.draft(target, draftId, subject(actor), false).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            if (draft.draft().draftRevision() != revision || !draft.draft().state().equals("EDITING")) {
                throw new ArticleFailure(NOT_FOUND);
            }
        }
        if (draftId == null && store.contains(target, COVER, target.articleId(), revision, id, false)) return;
        requireLink(target, id, revision, draftId);
    }

    Binary requireReference(Target target, String id, long revision, String draftId) {
        requireLink(target, id, revision, draftId);
        return bytes(target.scope(), id);
    }

    private void requireLink(Target target, String id, long revision, String draftId) {
        if (!store.contains(target, draftId == null ? "REVISION" : "DRAFT",
                draftId == null ? target.articleId() : draftId, revision, id, false)) {
            throw new ArticleFailure(NOT_FOUND);
        }
    }

    void bindCover(TrustedActor actor, Target target, long revision, String attachmentId, Target source, long sourceRevision) {
        Row row = get(target.scope(), attachmentId, true);
        if (!row.view().state().equals("READY") || !compatible("image", row.view().mediaType())) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
        boolean inherited = sourceRevision > 0 && store.contains(source, COVER, source.articleId(), sourceRevision,
                attachmentId, true);
        if (!inherited) {
            commands.requireCurrent(actor, target.scope(), ref(target.scope(), attachmentId), ARTICLE_ATTACHMENT_ATTACH);
        }
        store.link(target, COVER, target.articleId(), revision, new Reference("cover", attachmentId, "image"));
    }

    /**
     * 由画布服务在文章授权与事务门控内调用，固定素材生命周期。
     */
    void bindCanvas(TrustedActor actor, Target target, String kind, String reference, long version, String source, Target inherited) {
        long pixels = 0;
        for (ArticleWhiteboardSource.Asset asset : ArticleWhiteboardSource.validate(source)) {
            Attachment attachment = requireReady(target.scope(), asset.attachmentId());
            if (!attachment.mediaType().equals(asset.mediaType()) || attachment.size() != asset.size()
                    || !attachment.digest().equals(asset.sha256())) {
                throw ArticleFailure.invalidCanvas("assets." + asset.fileId() + ".metadata");
            }
            if (!store.canvasReferenced(target, asset.attachmentId()) && (inherited == null || !store.canvasReferenced(inherited, asset.attachmentId()))) {
                commands.requireCurrent(actor, target.scope(), ref(target.scope(), attachment.id()), ARTICLE_ATTACHMENT_ATTACH);
            }
            Binary binary = bytes(target.scope(), asset.attachmentId());
            try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(binary.bytes()))) {
                Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
                if (!readers.hasNext()) {
                    throw ArticleFailure.invalidCanvas("assets." + asset.fileId() + ".image");
                }
                ImageReader reader = readers.next();
                try {
                    reader.setInput(stream);
                    pixels += (long) reader.getWidth(0) * reader.getHeight(0);
                } finally {
                    reader.dispose();
                }
            } catch (IOException failure) {
                throw ArticleFailure.invalidCanvas("assets." + asset.fileId() + ".image");
            }
            if (pixels > 32_000_000L) {
                throw ArticleFailure.invalidCanvas("assets.totalPixels");
            }
            store.link(target, kind, reference, version, new Reference(asset.fileId(), attachment.id(), "image"));
        }
        store.clearCanvasLinks(target, kind, reference, version);
    }

    void clearCanvasDraft(Target target, String id) {
        store.clearCanvasLinks(target, "CANVAS_DRAFT", id, null);
    }

    Binary canvasAsset(Target target, String id, String kind, String reference, long version) {
        if (!store.contains(target, kind, reference, version, id, false)) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return bytes(target.scope(), id);
    }

    void bind(TrustedActor actor, Target target, ArticleDocumentCodec.Document content, String draftId, long version,
              long inheritedRevision, String inheritedDraft, Long inheritedDraftVersion) {
        var references = locatedReferences(content.json()).stream()
                .sorted(Comparator.comparing(item -> item.reference().attachmentId())).toList();
        for (LocatedReference located : references) {
            Reference reference = located.reference();
            Row row = get(target.scope(), reference.attachmentId(), true);
            Attachment attachment = row.view();
            if (!attachment.state().equals("READY")) {
                throw ArticleFailure.invalidDocument(located.path(), "此处引用的附件不可用，请重新上传或插入附件。");
            }
            if (!compatible(reference.nodeType(), attachment.mediaType())) {
                throw ArticleFailure.invalidDocument(located.path(), "此处引用的附件类型与内容块不匹配，请重新插入附件。");
            }
            boolean inherited = inheritedRevision > 0 && store.contains(target, "REVISION", target.articleId(),
                    inheritedRevision, attachment.id(), true);
            if (!inherited && inheritedDraft != null && inheritedDraftVersion != null) {
                inherited = store.contains(target, "DRAFT", inheritedDraft, inheritedDraftVersion, attachment.id(), true);
            }
            if (!inherited) {
                commands.requireCurrent(actor, target.scope(), ref(target.scope(), attachment.id()), ARTICLE_ATTACHMENT_ATTACH);
            }
            store.link(target, draftId == null ? "REVISION" : "DRAFT",
                    draftId == null ? target.articleId() : draftId, version, reference);
        }
    }

    static List<Reference> references(String canonical) {
        return locatedReferences(canonical).stream().map(LocatedReference::reference).toList();
    }

    /**
     * 正文附件及其在文档中的位置。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:54 ✾
     */
    public record LocatedReference(Reference reference, List<Integer> path) {
    }

    public static List<LocatedReference> locatedReferences(String canonical) {
        List<LocatedReference> found = new ArrayList<>();
        collectReferences(JSON.readTree(canonical), new ArrayList<>(), found);
        if (found.size() > 32) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        return List.copyOf(found);
    }

    private static void collectReferences(JsonNode node, List<Integer> path, List<LocatedReference> found) {
        JsonNode attrs = node.path("attrs");
        String id = attrs.path("attachmentId").asString(null);
        if (id != null) {
            String nodeId = attrs.path("nodeId").asString(null);
            if (nodeId == null) {
                throw ArticleFailure.invalidDocument(path, "此处的附件缺少有效的块标识，请重新插入附件。");
            }
            if (!attrs.path("src").asString("").isEmpty()) {
                throw ArticleFailure.invalidDocument(path, "此处同时包含附件和外部地址，请重新选择一种来源后插入。");
            }
            found.add(new LocatedReference(new Reference(nodeId, id, node.path("type").asString()), List.copyOf(path)));
        }
        JsonNode children = node.path("content");
        for (int i = 0; i < children.size(); i++) {
            path.add(i + 1);
            collectReferences(children.get(i), path, found);
            path.removeLast();
        }
    }

    @Scheduled(fixedDelay = 60000)
    public void cleanTemporary() {
        List<Row> expired = transactions.readOnly(() -> store.expired(commands.now()));
        for (Row candidate : expired) {
            transactions.required(() -> {
                Attachment sample = candidate.view();
                Attachment locked = get(sample.scope(), sample.id(), true).view();
                if (!locked.expiresAt().isAfter(commands.now()) && !store.referenced(locked.id())) {
                    store.retire(locked.scope(), locked.id(), locked.version(), commands.now(), "article-attachment-cleanup");
                }
                return null;
            });
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void processStorage() {
        if (objectStore == null) {
            return;
        }
        List<StorageTask> tasks = transactions.readOnly(() -> store.storageTasks(commands.now()));
        for (StorageTask task : tasks) {
            try {
                if (task.state().equals("PENDING_PARTS")) {
                    migrateParts(task);
                    continue;
                }
                transactions.required(() -> {
                    store.lockStorage(task).ifPresent(file -> {
                        syncStorage(task, file);
                        store.finishStorage(task);
                    });
                    return null;
                });
            } catch (RuntimeException failure) {
                transactions.required(() -> {
                    store.retryStorage(task, commands.now().plusSeconds(60));
                    return null;
                });
            }
        }
    }

    private void migrateParts(StorageTask task) {
        String id = task.id();
        long size = transactions.required(() -> store.lockStorage(task).map(Stored::size).orElse(0L));
        for (int part = 0; part < partCount(size); part++) {
            int index = part;
            // 每次只持锁迁移一个分块，已校验成功的分块可在失败后复用。
            boolean current = transactions.required(() -> {
                if (store.lockStorage(task).isEmpty()) return false;
                var stored = store.part(id, index).orElseThrow(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE));
                if (stored.payload() == null) return true;
                byte[] payload = stored.payload();
                String key = partKey(id, index);
                objectStore.write(key, payload);
                if (!Arrays.equals(payload, objectStore.read(key, payload.length))) {
                    throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
                }
                store.finishPartStorage(id, index);
                return true;
            });
            if (!current) return;
        }
        transactions.required(() -> {
            store.lockStorage(task).ifPresent(file -> store.finishStorage(task));
            return null;
        });
    }

    private void syncStorage(StorageTask task, Stored file) {
        String id = task.id();
        switch (task.state()) {
            case "PENDING" -> {
                objectStore.write(objectKey(id), file.payload());
                verify(file, objectStore.read(objectKey(id), file.size()));
            }
            case "DELETE_PARTS" -> {
                for (int part = 0; part < partCount(file.size()); part++) objectStore.delete(partKey(id, part));
            }
            default -> objectStore.delete(objectKey(id));
        }
    }

    private Content content(Scope scope, String id) {
        return store.content(scope, id).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    public static int partCount(long size) {
        return (int) ((size + PART_BYTES - 1) / PART_BYTES);
    }

    public static int partSize(long size, int part) {
        return (int) Math.min(PART_BYTES, size - (long) part * PART_BYTES);
    }

    private byte[] readPart(String id, int part, int size) {
        var stored = store.part(id, part).orElseThrow(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE));
        boolean external = stored.payload() == null;
        if (external && objectStore == null) throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        byte[] bytes = external ? objectStore.read(partKey(id, part), size) : stored.payload();
        return verifyPart(bytes, size, external ? stored.digest() : null);
    }

    private static byte[] verifyPart(byte[] bytes, int size, String digest) {
        if (bytes == null || bytes.length != size || digest != null && !ArticleAnchors.digest(bytes).equals(digest)) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
        return bytes;
    }

    private ArticleDownloadPrefetch.Pending prefetchPart(String id, int part, int size) {
        if (objectStore == null) return null;
        String digest = store.externalPartDigest(id, part).orElse(null);
        if (digest == null) return null;
        return objectStore.prepareRead(partKey(id, part), size)
                .map(request -> downloadPrefetch.start(request, bytes -> verifyPart(bytes, size, digest))).orElse(null);
    }

    private void transfer(Scope scope, String id, long offset, long length, OutputStream output, boolean download) throws IOException {
        Content file = content(scope, id);
        if (offset < 0 || length < 0 || length > file.size() - offset)
            throw new IllegalArgumentException("invalid attachment range");
        if (!file.storage().endsWith("_PARTS")) {
            byte[] bytes = inlineBytes(scope, id).bytes();
            output.write(bytes, (int) offset, (int) length);
            return;
        }
        ArticleDownloadPrefetch.Pending next = null;
        try {
            while (length > 0) {
                int part = (int) (offset / PART_BYTES);
                int start = (int) (offset % PART_BYTES);
                byte[] bytes;
                if (next == null) bytes = readPart(id, part, partSize(file.size(), part));
                else {
                    bytes = next.await();
                    next.close();
                    next = null;
                }
                int count = (int) Math.min(length, bytes.length - start);
                offset += count;
                length -= count;
                if (download && length > 0 && !file.storage().equals("LOCAL_PARTS")) {
                    next = prefetchPart(id, part + 1, partSize(file.size(), part + 1));
                }
                output.write(bytes, start, count);
                if (download) output.flush();
            }
        } finally {
            if (next != null) next.close();
        }
    }

    private Binary bytes(Scope scope, String id) {
        Content file = content(scope, id);
        // 打包导出和公开派生图均继续受原有的单文件上限约束。
        if (file.size() > packagedLimit(file.mediaType())) throw new ArticleFailure(LIMIT_EXCEEDED);
        if (!file.storage().endsWith("_PARTS")) return inlineBytes(scope, id);
        try (var output = new ByteArrayOutputStream((int) file.size())) {
            transfer(scope, id, 0, file.size(), output, false);
            return new Binary(file.name(), file.mediaType(), output.toByteArray());
        } catch (IOException failure) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
    }

    private Binary inlineBytes(Scope scope, String id) {
        Stored file = store.bytes(scope, id).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        byte[] payload = file.payload();
        if (file.storage().equals("EXTERNAL")) {
            if (objectStore == null) {
                throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
            }
            payload = objectStore.read(objectKey(id), file.size());
            verify(file, payload);
        }
        return new Binary(file.name(), file.mediaType(), payload);
    }

    private static void verify(Stored file, byte[] bytes) {
        if (bytes == null || bytes.length != file.size() || !ArticleAnchors.digest(bytes).equals(file.digest())) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
    }

    public static String objectKey(String id) {
        return "arte-article/v1/" + ArticleAnchors.digest(id.getBytes(StandardCharsets.UTF_8));
    }

    public static String partKey(String id, int part) {
        return objectKey(id + "/part/" + part);
    }

    private Row owned(TrustedActor actor, Scope scope, String id, boolean current) {
        Row row = get(scope, id, current);
        if (!row.owner().equals(subject(actor))) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return row;
    }

    private Row get(Scope scope, String id, boolean current) {
        ArticleContracts.resourceId(id);
        return store.get(scope.tenantId(), id, current).filter(row -> row.view().scope().equals(scope))
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    public static boolean compatible(String node, String media) {
        return switch (node) {
            case "image" -> media.startsWith("image/");
            case "audio" -> media.startsWith("audio/");
            case "video" -> media.startsWith("video/");
            case "fileAttachment" -> DOWNLOAD_MEDIA_TYPE.equals(media);
            default -> false;
        };
    }

    static void inspect(String expected, byte[] bytes) {
        if (expected.startsWith("image/")) {
            inspectImage(expected, new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes)));
            return;
        }
        if (!DOWNLOAD_MEDIA_TYPE.equals(expected) && !matchesMedia(expected, bytes)) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
    }

    private static void inspect(String expected, ArticleUploadFile staged) throws IOException {
        if (expected.startsWith("image/")) {
            inspectImage(expected, new FileImageInputStream(staged.path().toFile()));
        } else {
            try (var input = Files.newInputStream(staged.path())) {
                inspect(expected, input.readNBytes(256));
            }
        }
    }

    private static void inspectImage(String expected, ImageInputStream input) {
        try (input) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new ArticleFailure(ATTACHMENT_IMAGE_INVALID);
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                String detected = "image/" + reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!detected.equals(expected)) throw new ArticleFailure(ATTACHMENT_IMAGE_INVALID);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_IMAGE_PIXELS) {
                    throw new ArticleFailure(ATTACHMENT_IMAGE_TOO_LARGE);
                }
                if (reader.read(0) == null) throw new ArticleFailure(ATTACHMENT_IMAGE_INVALID);
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException failure) {
            throw new ArticleFailure(ATTACHMENT_IMAGE_INVALID);
        }
    }

    static String mediaTypeForName(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? DOWNLOAD_MEDIA_TYPE
                : MEDIA_BY_EXTENSION.getOrDefault(name.substring(dot + 1).toLowerCase(Locale.ROOT), DOWNLOAD_MEDIA_TYPE);
    }

    private static boolean matchesMedia(String media, byte[] bytes) {
        String header = new String(bytes, 0, Math.min(bytes.length, 16), StandardCharsets.ISO_8859_1);
        return switch (media) {
            case "audio/wav" -> header.startsWith("RIFF") && header.startsWith("WAVE", 8);
            case "audio/mpeg" -> bytes.length >= 4 && (bytes.length >= 10 && header.startsWith("ID3")
                    || (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xe0) == 0xe0
                    && (bytes[1] & 0x18) != 0x08 && (bytes[1] & 0x06) != 0
                    && (bytes[2] & 0xf0) != 0xf0 && (bytes[2] & 0x0c) != 0x0c);
            case "video/mp4" -> header.length() >= 12 && header.startsWith("ftyp", 4);
            case "video/quicktime" -> header.length() >= 12 && (header.startsWith("ftyp", 4)
                    || header.startsWith("moov", 4) || header.startsWith("mdat", 4) || header.startsWith("wide", 4));
            case "video/webm" -> bytes.length >= 8 && (bytes[0] & 0xff) == 0x1a && (bytes[1] & 0xff) == 0x45
                    && (bytes[2] & 0xff) == 0xdf && (bytes[3] & 0xff) == 0xa3
                    && new String(bytes, 4, Math.min(bytes.length - 4, 252), StandardCharsets.ISO_8859_1)
                    .contains("\u0042\u0082\u0084webm");
            default -> false;
        };
    }

    private static ResourceRef ref(Scope scope, String id) {
        return new ResourceRef(scope.tenantId(), ARTICLE_ATTACHMENT, id);
    }

    private static ResourceRef workspace(Scope scope) {
        return new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
    }

    private static String subject(TrustedActor actor) {
        return actor.principal().subjectId();
    }
}
