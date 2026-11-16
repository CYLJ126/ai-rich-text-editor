package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Draft;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAttachmentStore;
import com.arte.article.infrastructure.ArticleAttachmentStore.Reference;
import com.arte.article.infrastructure.ArticleAttachmentStore.Row;
import com.arte.article.infrastructure.ArticleAttachmentStore.StorageTask;
import com.arte.article.infrastructure.ArticleAttachmentStore.Stored;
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
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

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
public final class ArticleAttachmentService {

    public static final int MAX_BYTES = 8 * 1024 * 1024;
    static final int MAX_PACKAGED_IMAGE_BYTES = 16 * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    public static final String DOWNLOAD_MEDIA_TYPE = "application/octet-stream";
    private static final Map<String, String> MEDIA_BY_EXTENSION = Map.ofEntries(
            Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"), Map.entry("wav", "audio/wav"), Map.entry("mp3", "audio/mpeg"),
            Map.entry("mp4", "video/mp4"), Map.entry("m4v", "video/mp4"),
            Map.entry("mov", "video/quicktime"), Map.entry("webm", "video/webm"));
    private static final Set<String> MEDIA = Set.copyOf(MEDIA_BY_EXTENSION.values());
    private static final long MAX_IMAGE_PIXELS = 16_000_000L;
    private static final String COVER = "COVER";
    private final ArticleAttachmentStore store;
    private final ArticleJdbcStore articles;
    private final ArticleOrganizationCommands commands;
    private final ArticleResourceAccess descriptors;
    private final ResourceRegistrationService registration;
    private final PublicTransactionRunner transactions;
    private final ArticlePrivateObjectStore objectStore;

    public ArticleAttachmentService(ArticleAttachmentStore store, ArticleJdbcStore articles, ArticleOrganizationCommands commands,
                                    ArticleResourceAccess descriptors, ResourceRegistrationService registration,
                                    PublicTransactionRunner transactions) {
        this(store, articles, commands, descriptors, registration, transactions, null);
    }

    public ArticleAttachmentService(ArticleAttachmentStore store, ArticleJdbcStore articles, ArticleOrganizationCommands commands,
                                    ArticleResourceAccess descriptors, ResourceRegistrationService registration,
                                    PublicTransactionRunner transactions, ArticlePrivateObjectStore objectStore) {
        this.objectStore = objectStore;
        this.store = store;
        this.articles = articles;
        this.commands = commands;
        this.descriptors = descriptors;
        this.registration = registration;
        this.transactions = transactions;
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
                            "UPLOADING", 0, now.plus(15, ChronoUnit.MINUTES));
                    store.create(ticket, subject(actor), now);
                    registration.registerCreated(actor, descriptors.findCurrent(ref(scope, ticket.id())).orElseThrow(),
                            new CommandMeta(operation, meta.traceId()));
                    commands.changed(actor, scope, "article:attachment:ticket", operation, ticket.id(), 0);
                    return new Result<>(ticket, 0);
                });
    }

    static String validateManifest(String name, String media, long size, String digest) {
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
        return complete(actor, scope, meta, id, bytes, MAX_BYTES);
    }

    String storePackaged(TrustedActor actor, Scope scope, CommandMeta meta, String name, String media, byte[] bytes) {
        int limit = packagedLimit(media);
        Attachment ticket = ticket(actor, scope, meta, name, media, bytes.length, ArticleAnchors.digest(bytes), limit).value();
        return complete(actor, scope, meta, ticket.id(), bytes, limit).value().id();
    }

    static int packagedLimit(String media) {
        // 一张公开派生 PNG 可能比原始图片大。恢复其包或创建副本时保留交付字节。
        return "image/png".equals(media) ? MAX_PACKAGED_IMAGE_BYTES : MAX_BYTES;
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
                    Binary file = bytes(source, id);
                    String key = DefaultCommandExecutor.digest(List.of("article:attachment:paste", meta.operationKey(),
                            source.tenantId(), source.workspaceId(), target.articleId(), id));
                    targetId = storePackaged(actor, destination, new CommandMeta(key, meta.traceId()),
                            file.name(), file.mediaType(), file.bytes());
                    commands.requireCurrent(actor, destination, ref(destination, targetId), ARTICLE_ATTACHMENT_ATTACH);
                    requireReady(destination, targetId);
                }
                mapping.put(id, new ClipboardAttachment(targetId, original.mediaType()));
            }
            return new ClipboardAttachments(mapping);
        });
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
        String digest = ArticleAnchors.digest(bytes);
        if (snapshot.view().size() != bytes.length || !snapshot.view().digest().equals(digest)) {
            throw new ArticleFailure(ATTACHMENT_UPLOAD_MISMATCH);
        }
        inspect(snapshot.view().mediaType(), bytes);
        return commands.execute(actor, scope, meta, "article:attachment:complete", ATTACHMENT_RESULT, Attachment.class,
                List.of(id, digest), List.of(request(scope, workspace(scope), ARTICLE_ATTACHMENT_CREATE)),
                value -> owned(actor, scope, value.id(), true), operation -> {
                    Attachment old = owned(actor, scope, id, true).view();
                    expect(old.state().equals("UPLOADING") && old.expiresAt().isAfter(commands.now()));
                    expect(store.ready(scope, id, bytes, commands.now().plus(1, ChronoUnit.DAYS), objectStore != null));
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
            if (!commands.allows(actor, scope, ref(scope, id), ARTICLE_ATTACHMENT_READ)) {
                throw new ArticleFailure(NOT_FOUND);
            }
            return bytes(scope, id);
        });
    }

    public Binary referenced(TrustedActor actor, Target target, String id, long revision, String draftId) {
        ArticleContracts.version(revision);
        ArticleContracts.resourceId(id);
        return transactions.readOnly(() -> {
            if (!commands.allows(actor, target.scope(), ArticleCollaborationService.ref(target), ARTICLE_READ)) {
                throw new ArticleFailure(NOT_FOUND);
            }
            if (draftId != null) {
                Draft draft = articles.draft(target, draftId, subject(actor), false).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                if (draft.draft().draftRevision() != revision || !draft.draft().state().equals("EDITING")) {
                    throw new ArticleFailure(NOT_FOUND);
                }
            }
            if (draftId == null && store.contains(target, COVER, target.articleId(), revision, id, false)) {
                return bytes(target.scope(), id);
            }
            return requireReference(target, id, revision, draftId);
        });
    }

    Binary requireReference(Target target, String id, long revision, String draftId) {
        if (!store.contains(target, draftId == null ? "REVISION" : "DRAFT",
                draftId == null ? target.articleId() : draftId, revision, id, false)) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return bytes(target.scope(), id);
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

    private record LocatedReference(Reference reference, List<Integer> path) {
    }

    private static List<LocatedReference> locatedReferences(String canonical) {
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
                transactions.required(() -> {
                    store.lockStorage(task).ifPresent(file -> {
                        String key = objectKey(task.id());
                        if (task.state().equals("PENDING")) {
                            objectStore.write(key, file.payload());
                            verify(file, objectStore.read(key, file.size()));
                        } else {
                            objectStore.delete(key);
                        }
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

    private Binary bytes(Scope scope, String id) {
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

    private static String objectKey(String id) {
        return "arte-article/v1/" + ArticleAnchors.digest(id.getBytes(StandardCharsets.UTF_8));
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

    private static boolean compatible(String node, String media) {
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
            try (MemoryCacheImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) {
                    throw new ArticleFailure(ATTACHMENT_IMAGE_INVALID);
                }
                ImageReader reader = readers.next();
                try {
                    reader.setInput(input, true, true);
                    String detected = "image/" + reader.getFormatName().toLowerCase(Locale.ROOT);
                    if (!detected.equals(expected)) {
                        throw new ArticleFailure(ATTACHMENT_IMAGE_INVALID);
                    }
                    if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_IMAGE_PIXELS) {
                        throw new ArticleFailure(ATTACHMENT_IMAGE_TOO_LARGE);
                    }
                    if (reader.read(0) == null) {
                        throw new ArticleFailure(ATTACHMENT_IMAGE_INVALID);
                    }
                } finally {
                    reader.dispose();
                }
            } catch (IOException | IllegalArgumentException failure) {
                throw new ArticleFailure(ATTACHMENT_IMAGE_INVALID);
            }
            return;
        }
        if (!DOWNLOAD_MEDIA_TYPE.equals(expected) && !matchesMedia(expected, bytes)) {
            throw new ArticleFailure(INVALID_DOCUMENT);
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
