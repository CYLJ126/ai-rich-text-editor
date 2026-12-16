package com.arte.article.application;

import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.Create;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleContracts.SaveReceipt;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAttachmentStore.Reference;
import com.arte.article.infrastructure.ArticleDocumentStore;
import com.arte.article.infrastructure.ArticleExportStore;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import org.springframework.dao.DataAccessException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleCollaboration.*;
import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.article.contract.ArticleWriting.SAVE_RESULT_SCHEMA;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.WORKSPACE;

/**
 * 预览并导入文章文件，生成和下载导出产物。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleFileExchangeService {

    public static final int MAX_BYTES = 24 * 1024 * 1024;
    private static final int MAX_ZIP_ATTACHMENT_REFERENCES = 32;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(256).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    private final ArticleExportStore exports;
    private final ArticleDocumentStore articles;
    private final ArticleWritingService writing;
    private final ArticleAttachmentService attachments;
    private final ArticleDocumentCodec codec;
    private final ArticleOrganizationCommands commands;
    private final SynchronousTransactionRunner tx;
    private final WorkspaceWriteGuard guard;
    private final IdentityProvider identities;
    private final ArticleOrganizationService organization;
    private final ArticleDeliveryService deliveries;
    private final WorkspaceGovernanceLocks locks;

    public ArticleFileExchangeService(ArticleExportStore exports, ArticleDocumentStore articles, ArticleWritingService writing,
                                      ArticleAttachmentService attachments, ArticleDocumentCodec codec,
                                      ArticleOrganizationCommands commands, SynchronousTransactionRunner tx,
                                      WorkspaceWriteGuard guard, IdentityProvider identities,
                                      ArticleOrganizationService organization, ArticleDeliveryService deliveries,
                                      WorkspaceGovernanceLocks locks) {
        this.exports = exports;
        this.articles = articles;
        this.writing = writing;
        this.attachments = attachments;
        this.codec = codec;
        this.commands = commands;
        this.tx = tx;
        this.guard = guard;
        this.identities = identities;
        this.organization = organization;
        this.deliveries = deliveries;
        this.locks = locks;
    }

    /**
     * 确认导入前显示的正文和附件检查结果。
     *
     * @param digest          内容或原操作的校验摘要
     * @param title           文章标题或目标副本标题
     * @param canonicalJson   规范化后的正文 JSON
     * @param warnings        需要向用户说明的导入或处理提示
     * @param attachmentCount 附件数量
     */
    public record ImportPreview(String digest, String title, String canonicalJson, List<String> warnings,
                                int attachmentCount) {
    }

    /**
     * 可以打包导出或导入的文章内容。
     *
     * @param schemaVersion 正文或协议采用的结构版本
     * @param title         文章标题或目标副本标题
     * @param document      正文结构及其内容
     */
    public record Portable(String schemaVersion, String title, JsonNode document) {
    }

    /**
     * 导出包中一项附件的清单记录。
     *
     * @param id        当前记录的标识
     * @param name      用于显示的名称
     * @param mediaType 附件或导出产物的媒体类型
     * @param size      附件文件字节数
     * @param digest    内容或原操作的校验摘要
     */
    public record Entry(String id, String name, String mediaType, long size, String digest) {
    }

    /**
     * 文章导出包的格式、正文和附件清单。
     *
     * @param attachments 正文关联的附件或交付附件标识
     */
    public record Manifest(List<Entry> attachments) {
    }

    /**
     * 导入包中已经读取的附件。
     *
     * @param entry 清单中的对应记录
     * @param payload 本次处理的原始正文或文件数据
     */
    public record ImportedFile(Entry entry, byte[] payload) {
    }

    /**
     * 解析后的导入正文、附件和提示。
     *
     * @param preview 向用户显示的操作结果预览
     * @param files 导入包中的附件清单或已读取文件
     */
    public record Parsed(ImportPreview preview, List<ImportedFile> files) {
    }

    public ImportPreview preview(TrustedActor actor, Scope scope, ExportFormat format, byte[] bytes) {
        if (!commands.allows(actor, scope, workspace(scope), ARTICLE_CREATE)) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
        return parseImport(codec, format, bytes).preview();
    }

    public CommandReceipt<SaveReceipt> commit(TrustedActor actor, Scope scope, CommandMeta meta, ExportFormat format,
                                              byte[] bytes, String digest, String title, String folder,
                                              String sharingConfirmation) {
        Parsed input = parseImportCommit(codec, format, bytes, digest);
        List<AccessRequest> checks = new ArrayList<>(List.of(request(scope, workspace(scope), ARTICLE_CREATE)));
        if (!input.files().isEmpty()) {
            checks.add(request(scope, workspace(scope), ARTICLE_ATTACHMENT_CREATE));
        }
        return commands.execute(actor, scope, meta, "article:import", SAVE_RESULT_SCHEMA, SaveReceipt.class,
                Arrays.asList(format.name(), digest, title, folder, sharingConfirmation), checks,
                value -> commands.requireCurrent(actor, scope, ref(new Target(scope, value.articleId())), ARTICLE_READ),
                operation -> {
                    Map<String, String> mapping = new HashMap<>();
                    for (ImportedFile file : input.files()) {
                        Entry entry = file.entry();
                        CommandMeta fileMeta = derived(operation, entry.id(), meta);
                        mapping.put(entry.id(), attachments.storePackaged(actor, scope, fileMeta, entry.name(), entry.mediaType(), file.payload()));
                    }
                    DocumentInput document = remapImport(input.preview().canonicalJson(), mapping);
                    SaveReceipt saved = writing.create(actor, new Create(derived(operation, "create", meta), scope, folder,
                            title, document, sharingConfirmation)).value();
                    return new Result<>(saved, saved.articleVersion());
                });
    }

    public record BatchImportPreview(String uploadId, String digest, List<String> paths, List<String> warnings,
                                     int attachmentCount, List<ArticleMarkdownArchive.FileReview> reviews) {
    }

    public record ExportSelection(String articleId, long revisionNo) {
        public ExportSelection {
            ArticleContracts.resourceId(articleId);
            if (revisionNo < 1) throw new IllegalArgumentException("revision required");
        }
    }

    public BatchImportPreview previewMarkdownArchive(TrustedActor actor, Scope scope, byte[] bytes) {
        if (!commands.allows(actor, scope, workspace(scope), ARTICLE_CREATE)) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
        try (var directory = ArticleMarkdownImportStaging.Directory.create(null)) {
            var archive = markdownArchive(bytes, directory);
            for (AccessRequest check : importGates(scope, archive)) {
                if (!commands.allows(actor, scope, check.resource(), check.action())) {
                    throw new ArticleFailure(ACCESS_DENIED);
                }
            }
            return archivePreview(null, ArticleAnchors.digest(bytes), archive);
        }
    }

    public CommandReceipt<ImportBatch> importMarkdownArchive(TrustedActor actor, Scope scope, CommandMeta meta,
                                                             byte[] bytes, String digest) {
        if (!ArticleAnchors.digest(bytes).equals(digest)) throw new ArticleFailure(VERSION_CONFLICT);
        try (var directory = ArticleMarkdownImportStaging.Directory.create(null)) {
            var archive = markdownArchive(bytes, directory);
            archive.requireConfirmation(false);
            return commands.execute(actor, scope, meta, "article:import-markdown-archive", IMPORT_BATCH_RESULT, ImportBatch.class,
                    List.of(digest), importGates(scope, archive), result -> result.articles().forEach(article ->
                            commands.requireCurrent(actor, scope, ref(new Target(scope, article.articleId())), ARTICLE_READ)),
                    operation -> {
                        Map<String, String> folders = new HashMap<>();
                        Map<String, String> assetIds = new HashMap<>();
                        List<ImportedArticle> imported = new ArrayList<>();
                        for (var asset : archive.assets()) {
                            String id = attachments.storePackaged(actor, scope, derived(operation, "asset/" + asset.id(), meta),
                                    asset.name(), asset.mediaType(), readArchiveAsset(asset));
                            assetIds.put(asset.id(), id);
                        }
                        for (var document : archive.documents()) {
                            String folder = importFolder(actor, scope, meta, operation, folders, document.folders());
                            DocumentInput input = ArticlePortableDocument.remap(document.input(), assetIds::get);
                            var saved = writing.create(actor, new Create(derived(operation, "document/" + document.path(), meta),
                                    scope, folder, document.title(), input)).value();
                            imported.add(new ImportedArticle(document.path(), saved.articleId()));
                        }
                        return new Result<>(new ImportBatch(List.copyOf(imported)), 0);
                    });
        }
    }

    public CommandReceipt<SaveReceipt> copyPublication(TrustedActor actor, Scope scope, CommandMeta meta,
                                                       String publicationId, long generation, String articleId) {
        ArticleContracts.resourceId(articleId);
        if (generation < 1) throw new IllegalArgumentException("content generation required");
        Scope source = deliveries.publicCopyScope(publicationId);
        locks.scopes(subject(actor), List.of(source, scope));
        return commands.execute(actor, scope, meta, "article:publication:copy", SAVE_RESULT_SCHEMA, SaveReceipt.class,
                List.of(publicationId, Long.toString(generation), articleId),
                List.of(request(scope, workspace(scope), ARTICLE_CREATE)),
                value -> commands.requireCurrent(actor, scope, ref(new Target(scope, value.articleId())), ARTICLE_READ),
                operation -> {
                    var snapshot = deliveries.publicCopySnapshot(publicationId, generation, articleId);
                    Map<String, String> assetIds = new HashMap<>();
                    for (String id : attachmentIds(snapshot.canonical())) {
                        Binary asset = deliveries.copyAsset(snapshot, id);
                        assetIds.put(id, attachments.storePackaged(actor, scope, derived(operation, "asset/" + id, meta),
                                asset.name(), asset.mediaType(), asset.bytes()));
                    }
                    DocumentInput input = ArticlePortableDocument.remap(new DocumentInput(SCHEMA_VERSION,
                            snapshot.canonical()), assetIds::get);
                    var saved = writing.create(actor, new Create(derived(operation, "create", meta), scope,
                            null, snapshot.title(), input)).value();
                    Target target = new Target(scope, saved.articleId());
                    deliveries.recordPublicCopy(target, snapshot);
                    commands.changed(actor, scope, "article:publication:copied", operation, target.articleId(), saved.articleVersion());
                    return new Result<>(saved, saved.articleVersion());
                });
    }

    public Binary exportMarkdownBatch(TrustedActor actor, Scope scope, List<ExportSelection> items) {
        validateBatchExport(items);
        return guard.inCurrentTransaction(actor, items.stream()
                .flatMap(item -> exportGates(new Target(scope, item.articleId())).stream()).toList(), () -> {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (ExportSelection item : items) {
                var source = revision(new Target(scope, item.articleId()), item.revisionNo()).view();
                appendMarkdownExport(bytes, source.summary().title(), source.document().canonicalJson());
            }
            return markdownBatchFile(bytes);
        });
    }

    /** 校验批量导出条目数量和文章去重。 */
    public static void validateBatchExport(List<ExportSelection> items) {
        if (items.isEmpty() || items.size() > 50
                || items.stream().map(ExportSelection::articleId).distinct().count() != items.size()) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
    }

    /** 追加固定修订的 Markdown 并执行既有总字节限制。 */
    public static void appendMarkdownExport(ByteArrayOutputStream bytes, String title, String canonical) {
        String lineTitle = title.replaceAll("\\R", " ");
        String section = (bytes.size() == 0 ? "" : "\n\n---\n\n") + "# " + ArticlePortableDocument.escape(lineTitle)
                + "\n\n" + ArticlePortableDocument.markdown(canonical);
        byte[] part = section.getBytes(StandardCharsets.UTF_8);
        if (bytes.size() + part.length > MAX_BYTES) throw new ArticleFailure(LIMIT_EXCEEDED);
        bytes.writeBytes(part);
    }

    /** 完成批量 Markdown 文件的媒体类型和名称。 */
    public static Binary markdownBatchFile(ByteArrayOutputStream bytes) {
        return new Binary("articles.md", "text/markdown;charset=UTF-8", bytes.toByteArray());
    }

    private ArticleMarkdownArchive.Parsed markdownArchive(byte[] bytes, ArticleMarkdownImportStaging.Directory directory) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) throw new ArticleFailure(LIMIT_EXCEEDED);
        try {
            var file = Files.write(directory.path.resolve("archive.zip"), bytes);
            return ArticleMarkdownArchive.parse(file, directory.path, codec, organization != null, MAX_BYTES);
        } catch (IOException failure) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        } catch (ArticleFailure failure) {
            if (failure.code() == MARKDOWN_ARCHIVE_EXPANDED_LIMIT) throw new ArticleFailure(LIMIT_EXCEEDED);
            throw failure;
        }
    }

    private static byte[] readArchiveAsset(ArticleMarkdownArchive.Asset asset) {
        try (var input = asset.open()) {
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
    }

    /**
     * 返回预览和确认阶段共用的暂存标识及内容摘要。
     */
    public static BatchImportPreview archivePreview(String uploadId, String digest, ArticleMarkdownArchive.Parsed archive) {
        return new BatchImportPreview(uploadId, digest,
                archive.documents().stream().map(ArticleMarkdownArchive.Document::path).toList(),
                archive.warnings(), archive.assets().size(), archive.reviews());
    }

    private static List<AccessRequest> importGates(Scope scope, ArticleMarkdownArchive.Parsed archive) {
        List<AccessRequest> checks = new ArrayList<>(List.of(request(scope, workspace(scope), ARTICLE_CREATE)));
        if (archive.documents().stream().anyMatch(document -> !document.folders().isEmpty())) {
            checks.add(request(scope, workspace(scope), ARTICLE_FOLDER_CREATE));
        }
        if (!archive.assets().isEmpty()) checks.add(request(scope, workspace(scope), ARTICLE_ATTACHMENT_CREATE));
        return checks;
    }

    private String importFolder(TrustedActor actor, Scope scope, CommandMeta meta, String operation,
                                Map<String, String> folders, List<String> parts) {
        String parent = null;
        for (int count = 1; count <= parts.size(); count++) {
            String path = String.join("/", parts.subList(0, count));
            String existing = folders.get(path);
            if (existing == null) {
                existing = organization.createFolder(actor, scope, derived(operation, "folder/" + path, meta),
                        parts.get(count - 1), parent, 0).value().id();
                folders.put(path, existing);
            }
            parent = existing;
        }
        return parent;
    }

    public CommandReceipt<Export> create(TrustedActor actor, Target target, CommandMeta meta, long revision, ExportFormat format) {
        Objects.requireNonNull(format);
        return commands.execute(actor, target.scope(), meta, "article:export", EXPORT_RESULT, Export.class,
                List.of(target.articleId(), Long.toString(revision), format.name()), exportGates(target),
                value -> own(actor, target.scope(), value.id(), true), operation -> {
                    var source = revision(target, revision);
                    requireExportFormat(source.view().document(), format);
                    Export job = new Export(commands.id(), target, revision, format, "PENDING");
                    exports.create(job, subject(actor), commands.now());
                    commands.changed(actor, target.scope(), "article:export:queued", operation, target.articleId(), revision);
                    return new Result<>(job, revision);
                });
    }

    /** 画布固定源使用既有的导出格式限制。 */
    public static void requireExportFormat(DocumentInput source, ExportFormat format) {
        if ((format == ExportFormat.ZIP || format == ExportFormat.JSON)
                && ArticleCanvasDocument.hasFixedCanvas(ArticleCanvasDocument.parse(source))) {
            throw new ArticleFailure(CANVAS_PACKAGE_UNAVAILABLE);
        }
    }

    public Export status(TrustedActor actor, Scope scope, String id) {
        return tx.readOnly(() -> {
            Export job = own(actor, scope, id, false).view();
            requireRead(actor, job.target());
            return job;
        });
    }

    public Binary download(TrustedActor actor, Scope scope, String id) {
        return tx.readOnly(() -> {
            Export job = own(actor, scope, id, false).view();
            requireRead(actor, job.target());
            byte[] payload = exports.bytes(id).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            return exportFile(job, payload);
        });
    }

    /** 按任务固定的导出格式生成文件名、媒体类型及字节响应数据。 */
    public static Binary exportFile(Export job, byte[] payload) {
        String media = switch (job.format()) {
            case ZIP -> "application/zip";
            case JSON -> "application/json";
            case TEXT, MARKDOWN -> "text/plain;charset=UTF-8";
        };
        String extension = switch (job.format()) {
            case ZIP -> "zip";
            case JSON -> "json";
            case TEXT -> "txt";
            case MARKDOWN -> "md";
        };
        return new Binary("article-r" + job.revisionNo() + "." + extension, media, payload);
    }

    public void process() {
        for (ArticleExportStore.Row row : tx.readOnly(exports::pending)) {
            Export job = row.view();
            try {
                TrustedActor actor = actor(row.subject());
                byte[] payload = tx.readOnly(() -> {
                    requireRead(actor, job.target());
                    return render(job);
                });
                tx.required(() -> guard.inCurrentTransaction(actor, exportGates(job.target()), () ->
                        exports.finish(job.id(), "READY", payload)));
            } catch (ArticleFailure | PlatformException exception) {
                fail(job, "DENIED");
            } catch (DataAccessException exception) {
                // 数据库短暂不可用时由下一次扫描接手。
            } catch (RuntimeException exception) {
                fail(job, "FAILED");
            }
        }
    }

    private void fail(Export job, String state) {
        tx.required(() -> exports.finish(job.id(), state, null));
    }

    private byte[] render(Export job) {
        ArticleReadData.RevisionData revision = revision(job.target(), job.revisionNo());
        return renderExport(job, revision.view().summary().title(), revision.view().document().canonicalJson(),
                revision.plainText(), id -> attachments.requireReference(job.target(), id, job.revisionNo(), null));
    }

    /** 将固定修订及其附件编码为导出任务选择的格式。 */
    public static byte[] renderExport(Export job, String title, String canonical, String plainText,
                                      Function<String, Binary> files) {
        Portable portable = new Portable(SCHEMA_VERSION, title, JSON.readTree(canonical));
        return switch (job.format()) {
            case TEXT -> plainText.getBytes(StandardCharsets.UTF_8);
            case MARKDOWN -> ArticlePortableDocument.markdown(canonical).getBytes(StandardCharsets.UTF_8);
            case JSON -> JSON.writeValueAsBytes(portable);
            case ZIP -> zip(canonical, portable, files);
        };
    }

    private static byte[] zip(String canonical, Portable portable, Function<String, Binary> files) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer, StandardCharsets.UTF_8)) {
            byte[] document = JSON.writeValueAsBytes(portable);
            write(zip, "article.json", document);
            long size = document.length;
            List<Entry> manifest = new ArrayList<>();
            Set<String> written = new HashSet<>();
            for (String id : zipAttachmentIds(canonical)) {
                Binary file = files.apply(id);
                String digest = ArticleAnchors.digest(file.bytes());
                if (written.add(digest)) {
                    size += file.bytes().length;
                    if (size > MAX_BYTES - 64 * 1024) {
                        throw new IllegalArgumentException("article package exceeds size limit");
                    }
                    write(zip, "attachments/" + digest, file.bytes());
                }
                manifest.add(new Entry(id, file.name(), file.mediaType(), file.bytes().length, digest));
            }
            write(zip, "manifest.json", JSON.writeValueAsBytes(new Manifest(manifest)));
        } catch (IOException exception) {
            throw new IllegalArgumentException("article package generation failed", exception);
        }
        return buffer.toByteArray();
    }

    /** 校验导入预览摘要并读取待保存的文件。 */
    public static Parsed parseImportCommit(ArticleDocumentCodec codec, ExportFormat format, byte[] bytes, String digest) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) throw new ArticleFailure(LIMIT_EXCEEDED);
        if (!ArticleAnchors.digest(bytes).equals(digest)) throw new ArticleFailure(VERSION_CONFLICT);
        return parseImport(codec, format, bytes);
    }

    /** 解析导入文件并执行既有正文、清单和字节限制。 */
    public static Parsed parseImport(ArticleDocumentCodec codec, ExportFormat format, byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        Set<String> warnings = new LinkedHashSet<>();
        List<ImportedFile> files = new ArrayList<>();
        DocumentInput input;
        String title = "导入文章";
        try {
            switch (format) {
                case TEXT -> input = ArticlePortableDocument.fromText(decode(bytes));
                case MARKDOWN -> input = ArticlePortableDocument.fromMarkdown(decode(bytes), warnings);
                case JSON, ZIP -> {
                    Map<String, byte[]> archive = format == ExportFormat.ZIP ? unpack(bytes) : Map.of();
                    byte[] document = format == ExportFormat.ZIP ? required(archive, "article.json") : bytes;
                    Portable portable = JSON.readValue(document, Portable.class);
                    title = portable.title();
                    input = new DocumentInput(portable.schemaVersion(), portable.document().toString());
                    String canonical = codec.validate(input).json();
                    if (format == ExportFormat.ZIP) {
                        Manifest manifest = JSON.readValue(required(archive, "manifest.json"), Manifest.class);
                        readManifest(archive, manifest, zipAttachmentIds(canonical), files);
                    } else if (!attachmentIds(canonical).isEmpty()) {
                        throw new ArticleFailure(INVALID_DOCUMENT);
                    }
                }
                default -> throw new ArticleFailure(INVALID_DOCUMENT);
            }
        } catch (IOException | tools.jackson.core.JacksonException | NullPointerException exception) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
        String canonical = codec.validate(input).json();
        return new Parsed(new ImportPreview(ArticleAnchors.digest(bytes), title, canonical, List.copyOf(warnings), files.size()), files);
    }

    private static void readManifest(Map<String, byte[]> archive, Manifest manifest, Set<String> references,
                                     List<ImportedFile> files) {
        if (manifest.attachments() == null || manifest.attachments().size() != references.size()) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
        Set<String> entries = new HashSet<>();
        Set<String> paths = new HashSet<>(List.of("article.json", "manifest.json"));
        for (Entry entry : manifest.attachments()) {
            if (!references.contains(entry.id()) || !entries.add(entry.id()) || entry.digest() == null
                    || !entry.digest().matches("[a-f0-9]{64}")) {
                throw new ArticleFailure(INVALID_DOCUMENT);
            }
            String path = "attachments/" + entry.digest();
            paths.add(path);
            byte[] payload = required(archive, path);
            ArticleAttachmentService.validateManifest(entry.name(), entry.mediaType(), entry.size(), entry.digest(),
                    ArticleAttachmentService.packagedLimit(entry.mediaType()));
            if (payload.length != entry.size() || !ArticleAnchors.digest(payload).equals(entry.digest())) {
                throw new ArticleFailure(INVALID_DOCUMENT);
            }
            ArticleAttachmentService.inspect(entry.mediaType(), payload);
            files.add(new ImportedFile(entry, payload));
        }
        if (!paths.equals(archive.keySet())) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
    }

    private static Map<String, byte[]> unpack(byte[] bytes) throws IOException {
        Map<String, byte[]> entries = new HashMap<>();
        int remaining = MAX_BYTES;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                String name = entry.getName();
                if (entries.size() >= MAX_ZIP_ATTACHMENT_REFERENCES + 2 || entry.isDirectory() || entries.containsKey(name)
                        || !name.equals("article.json") && !name.equals("manifest.json") && !name.matches("attachments/[a-f0-9]{64}")) {
                    throw new ArticleFailure(INVALID_DOCUMENT);
                }
                int cap = Math.min(remaining, name.startsWith("attachments/") ? ArticleAttachmentService.MAX_PACKAGED_IMAGE_BYTES : MAX_BYTES);
                byte[] payload = zip.readNBytes(cap + 1);
                if (payload.length > cap) {
                    throw new ArticleFailure(LIMIT_EXCEEDED);
                }
                entries.put(name, payload);
                remaining -= payload.length;
            }
        }
        return entries;
    }

    private static void write(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
    }

    private static byte[] required(Map<String, byte[]> archive, String name) {
        byte[] result = archive.get(name);
        if (result == null) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
        return result;
    }

    static String decode(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }

    /** 按正文出现顺序去重取得附件标识。 */
    public static Set<String> attachmentIds(String canonical) {
        return attachmentIds(ArticleAttachmentService.references(canonical));
    }

    /**
     * 文档包沿用独立的附件引用上限。
     */
    public static Set<String> zipAttachmentIds(String canonical) {
        var references = ArticleAttachmentService.references(canonical);
        if (references.size() > MAX_ZIP_ATTACHMENT_REFERENCES) throw new ArticleFailure(LIMIT_EXCEEDED);
        return attachmentIds(references);
    }

    private static Set<String> attachmentIds(List<Reference> references) {
        Set<String> ids = new LinkedHashSet<>();
        references.forEach(reference -> ids.add(reference.attachmentId()));
        return ids;
    }

    private ArticleReadData.RevisionData revision(Target target, long version) {
        return articles.revision(target, version).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private ArticleExportStore.Row own(TrustedActor actor, Scope scope, String id, boolean current) {
        return exports.get(id, current).filter(row -> row.subject().equals(subject(actor))
                && row.view().target().scope().equals(scope)).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private TrustedActor actor(String subject) {
        return identities.findBySubjectId(subject).filter(principal -> principal.subjectId().equals(subject))
                .map(principal -> new TrustedActor(principal, commands.now())).orElseThrow(() -> new ArticleFailure(ACCESS_DENIED));
    }

    private void requireRead(TrustedActor actor, Target target) {
        if (!commands.allows(actor, target.scope(), ref(target), ARTICLE_READ)
                || !commands.allows(actor, target.scope(), ref(target), ARTICLE_EXPORT)) {
            throw new ArticleFailure(ACCESS_DENIED);
        }
    }

    private static List<AccessRequest> exportGates(Target target) {
        return List.of(request(target.scope(), ref(target), ARTICLE_READ), request(target.scope(), ref(target), ARTICLE_EXPORT));
    }

    private static ResourceRef ref(Target target) {
        return new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
    }

    private static ResourceRef workspace(Scope scope) {
        return new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
    }

    private static String subject(TrustedActor actor) {
        return actor.principal().subjectId();
    }

    /** 使用本次导入生成的附件标识替换原包引用。 */
    public static DocumentInput remapImport(String canonical, Map<String, String> attachments) {
        return ArticlePortableDocument.remap(new DocumentInput(SCHEMA_VERSION, canonical), attachments::get);
    }

    /** 使用父操作和导入条目生成原有的幂等键。 */
    public static CommandMeta derived(String operation, String part, CommandMeta original) {
        return new CommandMeta(ArticleAnchors.digest((operation + "/" + part).getBytes(StandardCharsets.UTF_8)), original.traceId());
    }
}
