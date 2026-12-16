package com.arte.app.platform.article;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.article.application.ArticleAttachmentService;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleMarkdownArchive;
import com.arte.article.application.ArticleMarkdownArchive.Asset;
import com.arte.article.application.ArticleMarkdownArchive.Document;
import com.arte.article.application.ArticleMarkdownArchive.FileReview;
import com.arte.article.application.ArticleMarkdownArchive.Parsed;
import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleFailure;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static com.arte.app.platform.article.ArticleImportTask.*;
import static com.arte.article.contract.ArticleErrorCode.INVALID_DOCUMENT;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;

/**
 * 管理批量 Markdown 导入的本地工作区、归档预览材料和待提交文件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 18:39 ✾
 */
final class ArticleImportFiles {
    static final int VERSION = 1;
    static final long PLAN_LIMIT = 512L * 1024 * 1024;
    static final int REVIEW_LIMIT = 24 * 1024 * 1024;
    private static final int MANIFEST_LIMIT = 4 * 1024 * 1024;
    private static final long DISK_BUDGET = 2048L * 1024 * 1024;
    private static final String DIRECTORY_PREFIX = "job-";

    /** 冻结归档校验结果，供后台在异机恢复时重建提交材料。 */
    record Plan(int version, String sourceSha256, List<DocumentEntry> documents, List<AssetEntry> assets) {}
    /** 归档中文章的源路径、相对目录和标题。 */
    record DocumentEntry(String path, List<String> folders, String title) {}
    /** 待提交附件的源路径、导入映射和完整性信息。 */
    record AssetEntry(String path, String id, String name, String mediaType, long size, String sha256) {}
    /** 从归档提取的逐篇诊断和归档级告警。 */
    record Details(List<FileReview> reviews, List<String> warnings) {}
    /** 校验阶段生成的预览摘要和待上传的本地文件。 */
    record Scan(Preview preview, Path plan, Path review, String reviewDigest) {}
    /** 完整接收并计算摘要的上传文件。 */
    record LocalFile(Path path, long size, String sha256) {}

    private final Path root;
    private final ArticleDocumentCodec codec;
    private final PlatformJson json;
    private final boolean folders;
    private long reservedBytes;

    ArticleImportFiles(Path root, ArticleDocumentCodec codec, PlatformJson json, boolean folders) {
        this.root = root;
        this.codec = codec;
        this.json = json;
        this.folders = folders;
    }

    synchronized Area open(long reserve) throws IOException {
        Files.createDirectories(root);
        if (Files.getFileStore(root).getUsableSpace() - reservedBytes < reserve) {
            throw new IOException("Article import disk capacity exhausted");
        }
        Path path = Files.createTempDirectory(root, DIRECTORY_PREFIX);
        FileChannel marker = FileChannel.open(path.resolve(".active"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            Area area = new Area(path, marker, marker.lock(), () -> release(reserve));
            reservedBytes += reserve;
            return area;
        } catch (IOException | RuntimeException failure) {
            marker.close();
            throw failure;
        }
    }

    private synchronized void release(long reserve) {
        reservedBytes -= reserve;
    }

    Area open() throws IOException {
        return open(DISK_BUDGET);
    }

    void sweep() throws IOException {
        Files.createDirectories(root);
        Instant stale = Instant.now().minusSeconds(3600);
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path path : dirs.filter(p -> p.getFileName().toString().startsWith(DIRECTORY_PREFIX)).toList()) {
                try {
                    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                            || !Files.getLastModifiedTime(path).toInstant().isBefore(stale)) {
                        continue;
                    }
                    try (FileChannel marker = FileChannel.open(path.resolve(".active"), StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                         FileLock lock = marker.tryLock()) {
                        if (lock != null) {
                            remove(path);
                        }
                    }
                } catch (OverlappingFileLockException | NoSuchFileException ignored) {
                    // A local owner is active or has already removed this area.
                }
            }
        }
    }

    /** 带进程锁的本地工作区，关闭后释放文件和磁盘额度。 */
    record Area(Path path, FileChannel marker, FileLock lock, Runnable release) implements AutoCloseable {
        synchronized Path local(String name) {
            return path.resolve(name);
        }

        synchronized <T> T use(Callable<T> operation) throws Exception {
            return operation.call();
        }

        @Override
        public synchronized void close() throws IOException {
            if (!marker.isOpen()) {
                return;
            }
            try {
                remove(path);
            } finally {
                try {
                    lock.close();
                } finally {
                    try {
                        marker.close();
                    } finally {
                        release.run();
                    }
                }
            }
        }
    }

    static LocalFile receive(InputStream input, Area area, long expected) throws IOException {
        Path path = area.local("source.zip");
        MessageDigest digest = sha256();
        try (DigestInputStream checked = new DigestInputStream(input, digest); OutputStream output = Files.newOutputStream(path)) {
            long size = copy(checked, output, expected);
            if (size != expected) {
                throw new EOFException("ZIP upload ended early");
            }
            return new LocalFile(path, size, HexFormat.of().formatHex(digest.digest()));
        }
    }

    Scan scan(Path source, String sourceDigest, Area area) throws IOException {
        Parsed archive = ArticleMarkdownArchive.parse(source, area.path(), codec, folders, ArticleMarkdownArchive.MAX_EXPANDED_BYTES);
        Plan plan = new Plan(VERSION, sourceDigest,
                archive.documents().stream().map(d -> new DocumentEntry(d.path(), d.folders(), d.title())).toList(),
                archive.assets().stream().map(a -> new AssetEntry(a.sourcePath(), a.id(), a.name(), a.mediaType(), a.size(), a.digest())).toList());
        Path planFile = area.local("plan.pack");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(planFile))) {
            byte[] bytes = json.write(plan).getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MANIFEST_LIMIT) {
                throw new ArticleFailure(LIMIT_EXCEEDED);
            }
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(bytes);
            zip.closeEntry();
            long left = PLAN_LIMIT - bytes.length;
            for (int i = 0; i < archive.documents().size(); i++) {
                zip.putNextEntry(new ZipEntry("document-" + i));
                try (InputStream input = Files.newInputStream(archive.documents().get(i).canonicalFile())) {
                    left -= copy(input, zip, left);
                }
                zip.closeEntry();
            }
        }
        if (Files.size(planFile) > PLAN_LIMIT) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        Path reviewFile = area.local("review.json.gz");
        byte[] details = json.write(new Details(archive.reviews(), archive.warnings())).getBytes(StandardCharsets.UTF_8);
        if (details.length > REVIEW_LIMIT) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        try (GZIPOutputStream gzip = new GZIPOutputStream(Files.newOutputStream(reviewFile))) {
            gzip.write(details);
        }
        int compatible = (int) archive.reviews().stream().filter(rev -> rev.compatibilityCount() > 0).count();
        int repaired = archive.reviews().stream().mapToInt(FileReview::repairedCount).sum();
        int blocking = archive.reviews().stream().mapToInt(FileReview::blockingCount).sum();
        List<Mode> modes = blocking > 0 ? List.of() : List.of(compatible > 0 ? Mode.COMPATIBLE : Mode.STANDARD);
        return new Scan(new Preview(VERSION, checksum(planFile), archive.reviews().size(), archive.assets().size(),
                compatible, repaired, blocking, plan.documents().stream().anyMatch(d -> !d.folders().isEmpty()), modes),
                planFile, reviewFile, checksum(reviewFile));
    }

    Details details(Path review) throws IOException {
        try (GZIPInputStream gzip = new GZIPInputStream(Files.newInputStream(review))) {
            byte[] bytes = gzip.readNBytes(REVIEW_LIMIT + 1);
            if (bytes.length > REVIEW_LIMIT) {
                throw new IOException("Import review exceeds its byte limit");
            }
            return json.read(new String(bytes, StandardCharsets.UTF_8), Details.class);
        }
    }

    Parsed prepare(Row task, Path source, Path packed, Area area, String sourceHash) throws IOException {
        try (ZipFile zip = new ZipFile(packed.toFile()); ZipFile original = new ZipFile(source.toFile())) {
            Plan plan;
            try (InputStream input = zip.getInputStream(required(zip, "manifest.json"))) {
                byte[] bytes = input.readNBytes(MANIFEST_LIMIT + 1);
                if (bytes.length > MANIFEST_LIMIT) {
                    throw invalidPlan();
                }
                plan = json.read(new String(bytes, StandardCharsets.UTF_8), Plan.class);
            }
            if (plan.version() != task.preview().planVersion() || plan.version() != VERSION || !sourceHash.equals(plan.sourceSha256())
                    || plan.documents().isEmpty() || plan.documents().size() > 50 || plan.assets().size() > 1024) {
                throw invalidPlan();
            }
            List<Document> docs = new ArrayList<>();
            long left = PLAN_LIMIT;
            for (int i = 0; i < plan.documents().size(); i++) {
                DocumentEntry doc = plan.documents().get(i);
                Path target = area.local("prepared-doc-" + i);
                try (InputStream input = zip.getInputStream(required(zip, "document-" + i)); OutputStream out = Files.newOutputStream(target)) {
                    left -= copy(input, out, left);
                }
                docs.add(new Document(doc.path(), doc.folders(), doc.title(), target));
            }
            List<Asset> assets = new ArrayList<>();
            for (AssetEntry asset : plan.assets()) {
                if (asset.size() < 1 || asset.size() > ArticleAttachmentService.INLINE_BYTES) {
                    throw invalidPlan();
                }
                UUID.fromString(asset.id());
                Path target = area.local("prepared-asset-" + assets.size());
                Attachment manifest = new Attachment(task.scope(), asset.id(), asset.name(), asset.mediaType(), asset.size(),
                        asset.sha256(), "UPLOADING", 0, null);
                try (InputStream input = original.getInputStream(required(original, asset.path()))) {
                    byte[] raw = input.readNBytes(Math.toIntExact(asset.size()) + 1);
                    byte[] ready = ArticleAttachmentService.prepareInlineUpload(manifest, raw);
                    Files.write(target, ready);
                }
                assets.add(new Asset(asset.id(), asset.name(), asset.mediaType(), asset.size(), asset.sha256(), target, asset.path()));
            }
            return new Parsed(List.copyOf(docs), List.copyOf(assets), List.of(), List.of());
        }
    }

    private static ZipEntry required(ZipFile zip, String name) {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null || entry.isDirectory()) {
            throw invalidPlan();
        }
        return entry;
    }

    static ArticleFailure invalidPlan() {
        return ArticleFailure.withReason(INVALID_DOCUMENT, "导入暂存内容校验失败，请重新发起导入。");
    }

    static String checksum(Path file) throws IOException {
        MessageDigest digest = sha256();
        try (DigestInputStream input = new DigestInputStream(Files.newInputStream(file), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static long copy(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        for (int count; (count = input.read(buffer)) != -1; ) {
            total += count;
            if (total > limit) {
                throw new ArticleFailure(LIMIT_EXCEEDED);
            }
            output.write(buffer, 0, count);
        }
        return total;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void remove(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> entries = Files.walk(path)) {
            for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
        }
    }
}
