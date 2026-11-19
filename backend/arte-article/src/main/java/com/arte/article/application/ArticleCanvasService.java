package com.arte.article.application;

import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleCanvas.*;
import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleCanvasStore;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.CommandReceiptStore;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;

/**
 * 画布写入与文章修订、草稿和命令回执同事务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 09:42 ✾
 */
public final class ArticleCanvasService {

    public static final String SAVE_DRAFT = "article:canvas:draft:save";
    public static final String COMMIT = "article:canvas:commit";
    public static final String COPY = "article:canvas:copy";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ArticleCanvasStore store;
    private final ArticleJdbcStore articles;
    private final ArticleWritingService writing;
    private final ArticleDocumentCodec codec;
    private final ArticleOrganizationCommands commands;
    private final JdbcTransactionRunner tx;
    private final CommandReceiptStore receipts;
    private final boolean enabled;
    private final boolean handwriting;
    private final ArticleAttachmentService attachments;

    public ArticleCanvasService(ArticleCanvasStore store, ArticleJdbcStore articles, ArticleWritingService writing,
                                ArticleDocumentCodec codec, ArticleOrganizationCommands commands,
                                JdbcTransactionRunner tx, CommandReceiptStore receipts, boolean enabled) {
        this(store, articles, writing, codec, commands, tx, receipts, enabled, false, null);
    }

    public ArticleCanvasService(ArticleCanvasStore store, ArticleJdbcStore articles, ArticleWritingService writing,
                                ArticleDocumentCodec codec, ArticleOrganizationCommands commands,
                                JdbcTransactionRunner tx, CommandReceiptStore receipts, boolean enabled,
                                boolean handwriting, ArticleAttachmentService attachments) {
        this.handwriting = handwriting;
        this.attachments = attachments;
        this.store = store;
        this.articles = articles;
        this.writing = writing;
        this.codec = codec;
        this.commands = commands;
        this.tx = tx;
        this.receipts = receipts;
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean handwritingEnabled() {
        return enabled && handwriting;
    }

    public ArticleCanvasStore.Draft requireAiDraft(TrustedActor actor, Target target, Branch branch, String id,
                                                   long expectedVersion, String digest, String instance, Position position) {
        requireEnabled();
        requireRead(actor, target);
        if (!commands.allows(actor, target.scope(), ArticleCollaborationService.ref(target), ARTICLE_EDIT)) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
        readBranch(actor, target, branch);
        ArticleCanvasStore.Draft draft = ownDraft(actor, target, branch, id, tx.isTransactionActive() && !tx.isReadOnly());
        if (draft.summary().receipt().canvasDraftVersion() != expectedVersion || !draft.source().sourceDigest().equals(digest)
                || !draft.instance().equals(instance) || !draft.summary().targetNode().equals(position)) {
            throw new ArticleFailure(DRAFT_CONFLICT);
        }
        ArticleWriting.Draft articleDraft = readBranch(actor, target, branch);
        DocumentInput currentDocument;
        if (articleDraft == null) {
            ArticleWriting.Summary head = articles.head(target.scope().tenantId(), target.articleId(), false)
                    .filter(value -> value.view().scope().equals(target.scope()) && "ACTIVE".equals(value.state()))
                    .orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view();
            currentDocument = revision(target, head.revisionNo());
        } else {
            currentDocument = articleDraft.document();
        }
        checkPosition(ArticleCanvasDocument.parse(currentDocument), position, draft.targetPathDigest());
        return draft;
    }

    public DraftReceipt replaceAiDraft(TrustedActor actor, Target target, Branch branch, String id, long version,
                                       String digest, String instance, Position position, Source source) {
        tx.requireWritable();
        ArticleCanvasStore.Draft draft = requireAiDraft(actor, target, branch, id, version, digest, instance, position);
        if (!draft.source().canvasType().equals(source.canvasType())) {
            throw new ArticleFailure(CANVAS_CONFLICT);
        }
        List<String> pages = ArticleCanvasSource.validate(source);
        if (!store.updateDraft(id, version, source, pages, commands.now())) {
            throw new ArticleFailure(DRAFT_CONFLICT);
        }
        return new DraftReceipt(id, version + 1, source.sourceDigest(), commands.now());
    }

    private void requireType(Source source) {
        requireEnabled();
        if ("whiteboard".equals(source.canvasType()) && !handwritingEnabled()) {
            throw new ArticleFailure(CAPABILITY_NOT_READY);
        }
    }

    private void requireEnabled() {
        if (!enabled) throw new ArticleFailure(CAPABILITY_NOT_READY);
    }

    public Detail get(TrustedActor actor, Location location) {
        return tx.readOnly(() -> detail(actor, location));
    }

    private Detail detail(TrustedActor actor, Location location) {
        Target target = location.target();
        requireRead(actor, target);
        String subject = subject(actor);
        boolean editable = enabled && commands.allows(actor, target.scope(), ArticleCollaborationService.ref(target), ARTICLE_EDIT);
        if (location.canvasDraftId() != null) {
            readDocument(actor, target, location.branch());
            var draft = ownDraft(actor, target, location.branch(), location.canvasDraftId(), false);
            return new Detail(null, draft.summary().targetNode(), draft.source(), draft.summary(), draft.instance(), List.of(), editable);
        }
        if (location.nodeId() == null) {
            readDocument(actor, target, location.branch());
            return new Detail(null, null, null, null, null, editable
                    ? store.drafts(target, location.branch().key(), subject) : List.of(), editable);
        }
        var node = ArticleCanvasDocument.find(ArticleCanvasDocument.parse(readDocument(actor, target, location.branch())), location.nodeId());
        var reference = ArticleCanvasDocument.reference(node.value());
        VersionView version = reference == null ? null : fixed(actor, location, false).view();
        List<DraftSummary> drafts = editable ? store.drafts(target, location.branch().key(), subject).stream()
                .filter(draft -> location.nodeId().equals(draft.targetNode().nodeId())).toList() : List.of();
        return new Detail(version, node.position(), reference == null ? legacy(node) : null, null, null, drafts, editable);
    }

    public Source source(TrustedActor actor, Location location, String canvasId, String versionId) {
        return tx.readOnly(() -> {
            var version = exact(actor, location, canvasId, versionId, true);
            VersionView view = version.view();
            return new Source(view.canvasType(), view.title(), version.source(), view.sourceDigest(), view.coverPage());
        });
    }

    public Binary asset(TrustedActor actor, Location location, String canvasId, String versionId, String fileId) {
        return tx.readOnly(() -> {
            if (location.canvasDraftId() != null) {
                requireRead(actor, location.target());
                readBranch(actor, location.target(), location.branch());
                ArticleCanvasStore.Draft draft = ownDraft(actor, location.target(), location.branch(), location.canvasDraftId(), false);
                ArticleWhiteboardSource.Asset item = ArticleWhiteboardSource.validate(draft.source().source()).stream()
                        .filter(value -> value.fileId().equals(fileId)).findFirst().orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                if (attachments == null) {
                    throw new ArticleFailure(NOT_FOUND);
                }
                return attachments.canvasAsset(location.target(), item.attachmentId(), "CANVAS_DRAFT", location.canvasDraftId(), draft.summary().receipt().canvasDraftVersion());
            }
            ArticleCanvasStore.Version version = exact(actor, location, canvasId, versionId, true);
            if (!"whiteboard".equals(version.view().canvasType()) || attachments == null) {
                throw new ArticleFailure(NOT_FOUND);
            }
            ArticleWhiteboardSource.Asset asset = ArticleWhiteboardSource.validate(version.source()).stream()
                    .filter(value -> value.fileId().equals(fileId)).findFirst().orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            return attachments.canvasAsset(location.target(), asset.attachmentId(), "CANVAS_VERSION", versionId, version.number());
        });
    }

    public byte[] nativeSource(TrustedActor actor, Location location, String canvasId, String versionId) {
        Source source = source(actor, location, canvasId, versionId);
        if (!"whiteboard".equals(source.canvasType())) {
            return source.source().getBytes(StandardCharsets.UTF_8);
        }
        JsonNode root = JSON.readTree(source.source());
        ObjectNode nativeFile = JSON.createObjectNode();
        nativeFile.put("type", "excalidraw");
        nativeFile.put("version", 2);
        nativeFile.put("source", "arte-article");
        nativeFile.set("elements", root.path("scene").path("elements"));
        nativeFile.set("appState", root.path("scene").path("appState"));
        ObjectNode files = JSON.createObjectNode();
        for (ArticleWhiteboardSource.Asset item : ArticleWhiteboardSource.validate(source.source())) {
            Binary binary = asset(actor, location, canvasId, versionId, item.fileId());
            ObjectNode file = JSON.createObjectNode();
            file.put("id", item.fileId());
            file.put("mimeType", binary.mediaType());
            file.put("dataURL", "data:" + binary.mediaType() + ";base64," + Base64.getEncoder().encodeToString(binary.bytes()));
            file.put("created", 0);
            files.set(item.fileId(), file);
        }
        nativeFile.set("files", files);
        byte[] bytes = JSON.writeValueAsBytes(nativeFile);
        if (bytes.length > 24 * 1024 * 1024) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        return bytes;
    }

    public ArticleCanvasStore.Preview preview(TrustedActor actor, Location location, String canvasId, String versionId,
                                              int page, String size) {
        return tx.readOnly(() -> {
            var version = exact(actor, location, canvasId, versionId, false).view();
            checkPreview(version, page, size);
            return store.preview(versionId, page, size).orElse(new ArticleCanvasStore.Preview("PENDING", null));
        });
    }

    public void putPreview(TrustedActor actor, Location location, String canvasId, String versionId,
                           int page, String size, byte[] supplied) {
        requireEnabled();
        Target target = location.target();
        requireRead(actor, target);
        if (!commands.allows(actor, target.scope(), ArticleCollaborationService.ref(target), ARTICLE_EDIT)) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
        byte[] png = supplied.length == 0 ? null : ArticleCanvasPreview.png(supplied, size);
        commands.guarded(actor, editGates(target), () -> {
            var version = exact(actor, location, canvasId, versionId, false).view();
            checkPreview(version, page, size);
            store.lockPreviewVersion(versionId);
            var existing = store.preview(versionId, page, size, true);
            if (existing.isEmpty() || !"READY".equals(existing.get().state())) {
                store.savePreview(versionId, page, size, png == null ? "FAILED" : "READY", png, commands.now());
            }
            return null;
        });
    }

    private static void checkPreview(VersionView version, int page, String size) {
        if (page < 1 || page > version.pages().size() || !List.of("thumbnail", "large").contains(size)) {
            throw new IllegalArgumentException("invalid preview request");
        }
    }

    public CommandReceipt<DraftReceipt> saveDraft(TrustedActor actor, CommandMeta meta, SaveDraft original) {
        requireType(original.data());
        SaveDraft input = canonicalDraft(original);
        Source data = input.data();
        String canonical = data.source().equals(original.data().source()) ? null : data.source();
        var pages = ArticleCanvasSource.validate(input.data());
        Target target = input.target();
        return commands.execute(actor, target.scope(), meta, SAVE_DRAFT, ArticleCanvas.DRAFT_RESULT, DraftReceipt.class, draftDigestFields(input),
                editGates(target), receipt -> readBranch(actor, target, input.branch()), operation -> {
                    var branchDraft = readBranch(actor, target, input.branch());
                    var now = commands.now();
                    String id = input.canvasDraftId() == null ? operation : input.canvasDraftId();
                    var existing = store.draft(target, input.branch().key(), subject(actor), id, true);
                    if (existing.isEmpty()) {
                        if (input.canvasDraftVersion() != 0 || input.canvasDraftId() != null)
                            throw new ArticleFailure(DRAFT_CONFLICT);
                        store.insertDraft(target, input, subject(actor), id,
                                positionPath(actor, target, input.branch(), input.targetNode()), pages, now);
                    } else {
                        var draft = existing.get();
                        if (!draft.instance().equals(input.editorInstance()) || draft.summary().baseRevision() != input.branch().revisionNo()
                                || !draft.summary().targetNode().equals(input.targetNode())
                                || !draft.source().canvasType().equals(input.data().canvasType())
                                || draft.summary().receipt().canvasDraftVersion() != input.canvasDraftVersion()) {
                            throw new ArticleFailure(DRAFT_CONFLICT);
                        }
                        if (branchDraft != null) {
                            checkPosition(ArticleCanvasDocument.parse(branchDraft.document()), input.targetNode(), draft.targetPathDigest());
                        }
                        if (draft.source().equals(input.data())) {
                            return new Result<>(new DraftReceipt(id, input.canvasDraftVersion(), data.sourceDigest(), now, canonical), input.canvasDraftVersion());
                        }
                        if (!store.updateDraft(id, input.canvasDraftVersion(), input.data(), pages, now)) {
                            throw new ArticleFailure(DRAFT_CONFLICT);
                        }
                    }
                    long next = input.canvasDraftVersion() + 1;
                    if ("whiteboard".equals(data.canvasType()) && attachments != null) {
                        attachments.bindCanvas(actor, target, "CANVAS_DRAFT", id, next, data.source(), target);
                    }
                    return new Result<>(new DraftReceipt(id, next, input.data().sourceDigest(), now, canonical), next);
                });
    }

    /** 归一化白板源数据，正文和附件引用继续由业务事务校验。 */
    public static SaveDraft canonicalDraft(SaveDraft original) {
        var source = original.data();
        ArticleCanvasSource.validate(source);
        if (!"whiteboard".equals(source.canvasType())) return original;
        String canonical = ArticleWhiteboardSource.canonical(source.source());
        var data = new Source(source.canvasType(), source.title(), canonical,
                ArticleAnchors.digest(canonical.getBytes(StandardCharsets.UTF_8)), source.coverPage());
        return new SaveDraft(original.scope(), original.articleId(), original.branch(), original.targetNode(), original.editorInstance(),
                original.canvasDraftId(), original.canvasDraftVersion(), data);
    }

    public static boolean draftUsesAttachments(Source source) {
        if (!"whiteboard".equals(source.canvasType())) return false;
        ArticleCanvasSource.validate(source);
        return !ArticleWhiteboardSource.validate(source.source()).isEmpty();
    }

    /** 画布草稿的幂等摘要沿用固定字段和 JSON 编码。 */
    public static List<String> draftDigestFields(SaveDraft input) {
        return Arrays.asList(input.articleId(), JSON.writeValueAsString(input.branch()), JSON.writeValueAsString(input.targetNode()),
                input.editorInstance(), input.canvasDraftId(), Long.toString(input.canvasDraftVersion()),
                input.data().canvasType(), input.data().title(), input.data().sourceDigest(), Integer.toString(input.data().coverPage()));
    }

    /** 校验画布的纯源数据并返回原始页列表，不访问数据库或附件字节。 */
    public static List<String> validateDraftSource(Source source) {
        return ArticleCanvasSource.validate(source);
    }

    public void validateSource(TrustedActor actor, Target target, Branch branch, Source source) {
        requireType(source);
        requireRead(actor, target);
        if (!commands.allows(actor, target.scope(), ArticleCollaborationService.ref(target), ARTICLE_EDIT)) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
        tx.readOnly(() -> readBranch(actor, target, branch));
        ArticleCanvasSource.validate(source);
    }

    public CommandReceipt<CommitReceipt> commit(TrustedActor actor, CommandMeta meta, Commit input) {
        requireEnabled();
        Target target = input.target();
        return commands.execute(actor, target.scope(), meta, COMMIT, ArticleCanvas.COMMIT_RESULT, CommitReceipt.class,
                commitDigestFields(input), editGates(target),
                receipt -> readBranch(actor, target, input.branch()), operation -> {
                    readBranch(actor, target, input.branch());
                    var draft = ownDraft(actor, target, input.branch(), input.canvasDraftId(), true);
                    if (draft.summary().receipt().canvasDraftVersion() != input.canvasDraftVersion()
                            || draft.summary().baseRevision() != input.branch().revisionNo()
                            || !draft.summary().targetNode().equals(input.targetNode()))
                        throw new ArticleFailure(DRAFT_CONFLICT);
                    var receipt = apply(actor, target, input.branch(), input.targetNode(), draft.targetPathDigest(), draft.source(), draft.pages(),
                            input.expectedArticleVersion(), input.expectedDraftRevision(), operation, target);
                    store.deleteDraft(input.canvasDraftId());
                    if (attachments != null) {
                        attachments.clearCanvasDraft(target, input.canvasDraftId());
                    }
                    return new Result<>(receipt, receipt.draftRevision() == null ? receipt.articleVersion() : receipt.draftRevision());
                });
    }

    public static List<String> commitDigestFields(Commit input) {
        return List.of(JSON.writeValueAsString(input));
    }

    public CommandReceipt<CommitReceipt> copy(TrustedActor actor, CommandMeta meta, Copy input) {
        requireEnabled();
        Target target = input.target(), source = input.source().target();
        if (!target.scope().equals(source.scope())) throw new ArticleFailure(CAPABILITY_NOT_READY);
        var gates = new ArrayList<>(editGates(target));
        gates.add(request(source.scope(), ArticleCollaborationService.ref(source), ARTICLE_READ));
        return commands.execute(actor, target.scope(), meta, COPY, ArticleCanvas.COMMIT_RESULT, CommitReceipt.class,
                copyDigestFields(input), gates,
                receipt -> {
                    readBranch(actor, target, input.branch());
                    readBranch(actor, source, input.source().branch());
                }, operation -> {
                    var from = fixed(actor, input.source(), true);
                    var view = from.view();
                    var data = new Source(view.canvasType(), view.title(), from.source(), view.sourceDigest(), view.coverPage());
                    var result = apply(actor, target, input.branch(), input.targetNode(),
                            positionPath(actor, target, input.branch(), input.targetNode()), data, view.pages(),
                            null, null, operation, source);
                    return new Result<>(result, result.draftRevision() == null ? result.articleVersion() : result.draftRevision());
                });
    }

    public static List<String> copyDigestFields(Copy input) {
        return List.of(JSON.writeValueAsString(input));
    }

    private CommitReceipt apply(TrustedActor actor, Target target, Branch branch, Position position, String targetPathDigest, Source source,
                                List<String> pages, Long expectedVersion, Long expectedDraft, String operation, Target inherited) {
        requireType(source);
        var head = articles.head(target.scope().tenantId(), target.articleId(), true)
                .filter(value -> value.view().scope().equals(target.scope()) && "ACTIVE".equals(value.state()))
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view();
        ArticleWriting.Draft draft = branch.draftId() == null ? null : readBranch(actor, target, branch);
        long revision = draft == null ? head.revisionNo() : draft.draft().draftRevision();
        if (expectedVersion != null && expectedVersion > head.articleVersion()
                || draft != null && (branch.revisionNo() > revision || expectedDraft != null && expectedDraft > revision)) {
            throw new ArticleFailure(draft == null ? CANVAS_CONFLICT : DRAFT_CONFLICT);
        }
        var current = ArticleCanvasDocument.parse(draft == null ? revision(target, revision) : draft.document());
        checkPosition(current, position, targetPathDigest);
        String canvasId = position.canvasId() == null ? commands.id() : position.canvasId();
        String nodeId = "REPLACE".equals(position.kind()) ? position.nodeId() : commands.id();
        var previous = position.previousCanvasVersionId() == null ? null
                : store.version(target, position.previousCanvasVersionId(), false).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        if (previous != null) {
            var version = previous.view();
            if (!version.canvasType().equals(source.canvasType())) throw new ArticleFailure(CANVAS_CONFLICT);
            if (version.sourceDigest().equals(source.sourceDigest()) && version.title().equals(source.title())
                    && version.coverPage() == source.coverPage()) {
                return new CommitReceipt(target.articleId(), head.articleVersion(), head.revisionNo(), branch.draftId(),
                        draft == null ? null : revision, nodeId, version, true);
            }
        }
        var now = commands.now();
        if (previous == null) store.createCanvas(target, canvasId, source.canvasType(), subject(actor), now);
        String versionId = commands.id();
        long number = store.latestNumber(canvasId) + 1;
        store.createVersion(canvasId, versionId, number, position.previousCanvasVersionId(), source, pages, now);
        if ("whiteboard".equals(source.canvasType()) && attachments != null) {
            attachments.bindCanvas(actor, target, "CANVAS_VERSION", versionId, number, source.source(), inherited);
        }
        var version = new VersionView(canvasId, versionId, source.canvasType(), source.title(), source.sourceDigest(), pages, source.coverPage());
        var document = codec.validate(ArticleCanvasDocument.patch(current, position, nodeId, version));
        store.link(target, branch.key(), revision + 1, nodeId, versionId);
        commands.changed(actor, target.scope(), "article:canvas:preview:queued", operation, versionId, number);
        if (draft == null) writing.saveCanvasFormal(actor, target, head, document, operation);
        else writing.saveCanvasDraft(actor, target, draft, document);
        return new CommitReceipt(target.articleId(), head.articleVersion() + (draft == null ? 1 : 0),
                head.revisionNo() + (draft == null ? 1 : 0), branch.draftId(), draft == null ? null : revision + 1,
                nodeId, version, false);
    }

    public CommandReceipt<?> receipt(TrustedActor actor, Scope scope, String type, String key) {
        if (!List.of(SAVE_DRAFT, COMMIT, COPY).contains(type))
            throw new IllegalArgumentException("invalid canvas command");
        return tx.readOnly(() -> {
            var identity = new com.arte.core.pojo.platform.CommandIdentity(subject(actor),
                    ArticleOrganizationCommands.commandScope(scope), type, key);
            var saved = receipts.find(identity).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            var value = saved.receipt().value();
            if (value instanceof CommitReceipt commit) {
                Target target = new Target(scope, commit.articleId());
                requireRead(actor, target);
                if (commit.draftId() != null)
                    readBranch(actor, target, new Branch("DRAFT", commit.draftRevision(), commit.draftId()));
            } else {
                // 草稿写入回执通过原键重送查询，重送会复核其文章权限。
                throw new ArticleFailure(NOT_FOUND);
            }
            return saved.receipt();
        });
    }

    ArticleCanvasStore.Version exact(TrustedActor actor, Location location, String canvas, String version, boolean bytes) {
        Target target = location.target();
        requireRead(actor, target);
        var branch = location.branch();
        var draft = readBranch(actor, target, branch);
        if (draft != null && draft.draft().draftRevision() != branch.revisionNo()
                || !store.linked(target, branch.key(), branch.revisionNo(), location.nodeId(), version)) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return store.version(target, version, bytes).filter(found -> found.view().canvasId().equals(canvas))
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private ArticleCanvasStore.Version fixed(TrustedActor actor, Location location, boolean bytes) {
        Target target = location.target();
        requireRead(actor, target);
        var doc = readDocument(actor, target, location.branch());
        var node = ArticleCanvasDocument.find(ArticleCanvasDocument.parse(doc), location.nodeId());
        var ref = ArticleCanvasDocument.reference(node.value());
        if (ref == null || !store.linked(target, location.branch().key(), location.branch().revisionNo(), ref.nodeId(), ref.version())) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return store.version(target, ref.version(), bytes).filter(v -> v.view().canvasId().equals(ref.canvasId()))
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private String positionPath(TrustedActor actor, Target target, Branch branch, Position position) {
        var doc = ArticleCanvasDocument.parse(readDocument(actor, target, branch));
        return ArticleCanvasDocument.positionPathDigest(doc, position);
    }

    private static void checkPosition(JsonNode current, Position position, String pathDigest) {
        if (!ArticleCanvasDocument.positionPathDigest(current, position).equals(pathDigest)) {
            throw new ArticleFailure(CANVAS_CONFLICT);
        }
    }

    private Source legacy(ArticleCanvasDocument.Node node) {
        var attrs = node.value().path("attrs");
        if (!"canvasBlock".equals(node.value().path("type").asString())) return null;
        String type = attrs.path("canvasType").asString();
        String encoded = attrs.path("data").asString("");
        if ("whiteboard".equals(type) && encoded.isBlank()) {
            String empty = ArticleWhiteboardSource.empty();
            return new Source(type, attrs.path("title").asString("手绘白板"), empty,
                    ArticleAnchors.digest(empty.getBytes(StandardCharsets.UTF_8)), 1);
        }
        if (!List.of("drawio", "mindmap", "whiteboard").contains(type) || encoded.isBlank()) return null;
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            Source source = new Source(type, attrs.path("title").asString(""), new String(bytes, StandardCharsets.UTF_8),
                    ArticleAnchors.digest(bytes), 1);
            ArticleCanvasSource.validate(source);
            return source;
        } catch (IllegalArgumentException | ArticleFailure invalid) {
            return null;
        }
    }

    private DocumentInput readDocument(TrustedActor actor, Target target, Branch branch) {
        var draft = readBranch(actor, target, branch);
        if (draft == null) return revision(target, branch.revisionNo());
        if (draft.draft().draftRevision() != branch.revisionNo()) throw new ArticleFailure(DRAFT_CONFLICT);
        return draft.document();
    }

    private ArticleWriting.Draft readBranch(TrustedActor actor, Target target, Branch branch) {
        return branch.draftId() == null ? null : articles.draft(target, branch.draftId(), subject(actor), tx.isTransactionActive() && !tx.isReadOnly())
                .filter(draft -> "EDITING".equals(draft.draft().state())).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private DocumentInput revision(Target target, long revision) {
        return articles.revision(target, revision).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view().document();
    }

    private ArticleCanvasStore.Draft ownDraft(TrustedActor actor, Target target, Branch branch, String id, boolean lock) {
        return store.draft(target, branch.key(), subject(actor), id, lock).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    void requireRead(TrustedActor actor, Target target) {
        if (!commands.allows(actor, target.scope(), ArticleCollaborationService.ref(target), ARTICLE_READ))
            throw new ArticleFailure(NOT_FOUND);
    }

    private static String subject(TrustedActor actor) {
        return actor.principal().subjectId();
    }

    private static List<com.arte.core.pojo.access.AccessRequest> editGates(Target target) {
        var ref = ArticleCollaborationService.ref(target);
        return List.of(request(target.scope(), ref, ARTICLE_READ), request(target.scope(), ref, ARTICLE_EDIT));
    }
}
