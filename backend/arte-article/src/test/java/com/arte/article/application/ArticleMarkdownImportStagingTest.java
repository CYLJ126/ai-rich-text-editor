package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.core.pojo.platform.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.arte.article.contract.ArticleErrorCode.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ArticleMarkdownImportStagingTest {
    private static final Scope SCOPE = new Scope("tenant", "workspace");
    private static final ArticleDocumentCodec CODEC = new ArticleDocumentCodec(ArticleContentLimits.defaults(), true);

    @TempDir
    Path temp;
    private final TestClock clock = new TestClock();

    @Test
    void stagesOnlyReferencedAssetsAndRetainsThePreviewOnRollback() throws Exception {
        var staging = new ArticleMarkdownImportStaging(clock, temp.resolve("staging"));
        Path zip = temp.resolve("markdown.zip");
        try (var output = new ZipOutputStream(Files.newOutputStream(zip))) {
            entry(output, "folder/a.md", "[附件](../linked.txt)".getBytes(UTF_8));
            entry(output, "b.md", "[同一个附件](linked.txt)".getBytes(UTF_8));
            entry(output, "linked.txt", "original".getBytes(UTF_8));
            entry(output, "unused.png", new byte[]{1, 2, 3});
        }

        var upload = staging.begin("owner", SCOPE);
        ArticleFileExchangeService.BatchImportPreview preview;
        try (var input = Files.newInputStream(zip)) {
            preview = staging.prepare(upload, input, -1, CODEC, true);
        }
        staging.ready(upload);
        assertEquals(java.util.List.of("b.md", "folder/a.md"), preview.paths());
        assertEquals(1, preview.attachmentCount());
        var asset = upload.archive().assets().getFirst();
        assertEquals(3, fileCount(asset.file().getParent()), "two documents and the one referenced attachment");
        for (var document : upload.archive().documents()) {
            assertTrue(document.input().canonicalJson().contains(asset.id()));
        }
        assertCode(MARKDOWN_IMPORT_EXPIRED, () -> staging.checkout(preview.uploadId(), preview.digest(), "other", SCOPE));
        assertCode(VERSION_CONFLICT, () -> staging.checkout(preview.uploadId(), "wrong", "owner", SCOPE));
        assertSame(upload, staging.checkout(preview.uploadId(), preview.digest(), "owner", SCOPE));
        assertCode(OVERLOADED, () -> staging.checkout(preview.uploadId(), preview.digest(), "owner", SCOPE));
        staging.finish(upload, false);
        assertSame(upload, staging.checkout(preview.uploadId(), preview.digest(), "owner", SCOPE));
        try (var input = asset.open()) {
            assertArrayEquals("original".getBytes(UTF_8), input.readAllBytes());
        }
        staging.finish(upload, true);
        assertFalse(Files.exists(asset.file()));
        assertCode(MARKDOWN_IMPORT_EXPIRED, () -> staging.checkout(preview.uploadId(), preview.digest(), "owner", SCOPE));

        try (var input = Files.newInputStream(zip)) {
            var cancelled = staging.begin("owner", SCOPE);
            var candidate = staging.prepare(cancelled, input, Files.size(zip), CODEC, true);
            staging.ready(cancelled);
            staging.cancel(candidate.uploadId(), "owner", SCOPE);
            assertFalse(Files.exists(cancelled.archive().assets().getFirst().file()));
        }
        try (var input = Files.newInputStream(zip)) {
            var expired = staging.begin("owner", SCOPE);
            staging.prepare(expired, input, Files.size(zip), CODEC, true);
            staging.ready(expired);
            clock.now = clock.now.plusSeconds(1801);
            staging.purge();
            assertFalse(Files.exists(expired.archive().assets().getFirst().file()));
        }
    }

    @Test
    void enforcesTheStreamedUploadAndExpandedSizeBoundaries() throws Exception {
        var staging = new ArticleMarkdownImportStaging(clock, temp.resolve("staging"));
        var oversized = staging.begin("owner", SCOPE);
        try (var body = new Zeros(ArticleMarkdownArchive.MAX_UPLOAD_BYTES + 1L)) {
            assertCode(LIMIT_EXCEEDED, () -> staging.prepare(oversized, body, -1, CODEC, true));
        } finally {
            staging.remove(oversized);
        }

        Path zip = temp.resolve("large.zip");
        byte[] markdown = "# Exact limit".getBytes(UTF_8);
        try (var output = new ZipOutputStream(Files.newOutputStream(zip))) {
            entry(output, "a.md", markdown);
            byte[] buffer = new byte[64 * 1024];
            long remaining = ArticleMarkdownArchive.MAX_EXPANDED_BYTES - markdown.length;
            for (int index = 0; remaining > 0; index++) {
                int size = (int) Math.min(ArticleAttachmentService.INLINE_BYTES, remaining);
                output.putNextEntry(new ZipEntry("unused-" + index + ".png"));
                for (int written = 0; written < size; written += buffer.length) {
                    output.write(buffer, 0, Math.min(buffer.length, size - written));
                }
                output.closeEntry();
                remaining -= size;
            }
        }
        try (var exact = ArticleMarkdownImportStaging.Directory.create(temp.resolve("exact"))) {
            assertEquals(1, ArticleMarkdownArchive.parse(zip, exact.path, CODEC, true,
                    ArticleMarkdownArchive.MAX_EXPANDED_BYTES).documents().size());
        }
        try (var overflow = ArticleMarkdownImportStaging.Directory.create(temp.resolve("overflow"))) {
            assertCode(MARKDOWN_ARCHIVE_EXPANDED_LIMIT, () -> ArticleMarkdownArchive.parse(zip, overflow.path,
                    CODEC, true, ArticleMarkdownArchive.MAX_EXPANDED_BYTES - 1));
        }
    }

    private static long fileCount(Path directory) throws Exception {
        try (var files = Files.list(directory)) {
            return files.filter(path -> !path.getFileName().toString().equals(".active")).count();
        }
    }

    private static void entry(ZipOutputStream output, String name, byte[] content) throws Exception {
        output.putNextEntry(new ZipEntry(name));
        output.write(content);
        output.closeEntry();
    }

    private static void assertCode(com.arte.article.contract.ArticleErrorCode code,
                                   org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(ArticleFailure.class, action).code());
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.now();

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static final class Zeros extends InputStream {
        private long remaining;

        private Zeros(long size) {
            remaining = size;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (remaining == 0) return -1;
            int read = (int) Math.min(length, remaining);
            Arrays.fill(buffer, offset, offset + read, (byte) 0);
            remaining -= read;
            return read;
        }

        @Override
        public int read() {
            if (remaining == 0) return -1;
            remaining--;
            return 0;
        }
    }
}
