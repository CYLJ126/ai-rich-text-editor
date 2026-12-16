package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;
import com.arte.core.pojo.platform.Scope;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.arte.article.application.ArticleMarkdownArchive.MAX_EXPANDED_BYTES;
import static com.arte.article.application.ArticleMarkdownArchive.MAX_UPLOAD_BYTES;
import static com.arte.article.contract.ArticleErrorCode.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * Owns temporary batch imports and keeps files available until the import transaction finishes.
 */
public final class ArticleMarkdownImportStaging {
    private static final System.Logger LOG = System.getLogger(ArticleMarkdownImportStaging.class.getName());
    private static final String PREFIX = "import-";
    private static final String LOCK = ".active";
    private static final Duration RETENTION = Duration.ofMinutes(30);
    private static final int MAX_STAGED_IMPORTS = 4;

    private final Clock clock;
    private final Path root;
    private final Map<String, Upload> uploads = new HashMap<>();

    public ArticleMarkdownImportStaging(Clock clock) {
        this(clock, Path.of(System.getProperty("java.io.tmpdir"), "arte-markdown-imports"));
    }

    ArticleMarkdownImportStaging(Clock clock, Path root) {
        this.clock = clock;
        this.root = root;
    }

    public synchronized Upload begin(String owner, Scope scope) {
        removeExpired();
        if (uploads.size() >= MAX_STAGED_IMPORTS) throw new ArticleFailure(OVERLOADED);
        String id = UUID.randomUUID().toString();
        var upload = new Upload(id, owner, scope, Directory.create(root));
        uploads.put(id, upload);
        return upload;
    }

    public ArticleFileExchangeService.BatchImportPreview prepare(Upload upload, InputStream input, long length,
                                                                 ArticleDocumentCodec codec, boolean foldersEnabled) {
        try {
            var archive = new ArticleUploadFile(upload.directory.path.resolve("archive.zip"));
            archive.receive(input, length, MAX_UPLOAD_BYTES);
            if (Files.size(archive.path()) == 0) throw new ArticleFailure(INVALID_DOCUMENT);
            String digest = archive.digest();
            var parsed = ArticleMarkdownArchive.parse(archive.path(), upload.directory.path, codec, foldersEnabled,
                    MAX_EXPANDED_BYTES);
            Files.delete(archive.path());
            upload.parsed = parsed;
            upload.digest = digest;
            return ArticleFileExchangeService.archivePreview(upload.id, digest, parsed);
        } catch (IOException failure) {
            LOG.log(System.Logger.Level.WARNING, "Unable to stage Markdown import", failure);
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
    }

    public synchronized void ready(Upload upload) {
        upload.expiresAt = clock.instant().plus(RETENTION);
        upload.busy = false;
    }

    public synchronized Upload checkout(String id, String digest, String owner, Scope scope) {
        Upload upload = uploads.get(id);
        if (upload == null || !upload.owner.equals(owner) || !upload.scope.equals(scope) || upload.cancelled
                || upload.expiresAt == null || !upload.expiresAt.isAfter(clock.instant())) {
            throw new ArticleFailure(MARKDOWN_IMPORT_EXPIRED);
        }
        if (!upload.digest.equals(digest)) throw new ArticleFailure(VERSION_CONFLICT);
        if (upload.busy) throw new ArticleFailure(OVERLOADED);
        upload.busy = true;
        return upload;
    }

    public synchronized void finish(Upload upload, boolean committed) {
        if (committed || upload.cancelled || !upload.expiresAt.isAfter(clock.instant())) {
            remove(upload);
        } else {
            upload.busy = false;
        }
    }

    public synchronized void cancel(String id, String owner, Scope scope) {
        Upload upload = uploads.get(id);
        if (upload != null && upload.owner.equals(owner) && upload.scope.equals(scope)) {
            upload.cancelled = true;
            if (!upload.busy) remove(upload);
        }
    }

    public synchronized void remove(Upload upload) {
        if (uploads.remove(upload.id, upload)) upload.directory.close();
    }

    public synchronized void purge() {
        removeExpired();
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return;
        Instant cutoff = clock.instant().minus(RETENTION);
        try (var directories = Files.list(root)) {
            directories.filter(path -> path.getFileName().toString().startsWith(PREFIX)
                    && Files.isDirectory(path, NOFOLLOW_LINKS)).forEach(path -> removeOrphan(path, cutoff));
        } catch (IOException failure) {
            LOG.log(System.Logger.Level.WARNING, "Unable to check temporary Markdown imports", failure);
        }
    }

    private void removeExpired() {
        Instant now = clock.instant();
        List.copyOf(uploads.values()).stream()
                .filter(upload -> !upload.busy && !upload.expiresAt.isAfter(now)).forEach(this::remove);
    }

    private static void removeOrphan(Path path, Instant cutoff) {
        try {
            if (!Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toInstant().isBefore(cutoff)) return;
            Path marker = path.resolve(LOCK);
            if (Files.isRegularFile(marker, NOFOLLOW_LINKS)) {
                try (var channel = FileChannel.open(marker, WRITE, NOFOLLOW_LINKS); var lock = channel.tryLock()) {
                    if (lock == null) return;
                    Directory.deleteEntries(path);
                } catch (OverlappingFileLockException active) {
                    return;
                }
            } else {
                Directory.deleteEntries(path);
            }
            Files.deleteIfExists(marker);
            Files.deleteIfExists(path);
        } catch (NoSuchFileException removed) {
            // The owning process already cleaned up this import.
        } catch (IOException failure) {
            LOG.log(System.Logger.Level.WARNING, "Unable to clean an abandoned Markdown import", failure);
        }
    }

    public static final class Upload {
        private final String id;
        private final String owner;
        private final Scope scope;
        private final Directory directory;
        private ArticleMarkdownArchive.Parsed parsed;
        private String digest;
        private Instant expiresAt;
        private boolean busy = true;
        private boolean cancelled;

        private Upload(String id, String owner, Scope scope, Directory directory) {
            this.id = id;
            this.owner = owner;
            this.scope = scope;
            this.directory = directory;
        }

        public ArticleMarkdownArchive.Parsed archive() {
            return parsed;
        }
    }

    static final class Directory implements AutoCloseable {
        final Path path;
        private final FileChannel channel;

        private Directory(Path path, FileChannel channel) {
            this.path = path;
            this.channel = channel;
        }

        static Directory create(Path root) {
            try {
                if (root != null) {
                    Files.createDirectories(root);
                    if (!Files.isDirectory(root, NOFOLLOW_LINKS))
                        throw new IOException("Invalid Markdown staging directory");
                }
                Path path = root == null ? Files.createTempDirectory("arte-markdown-import-")
                        : Files.createTempDirectory(root, PREFIX);
                var channel = FileChannel.open(path.resolve(LOCK), CREATE_NEW, WRITE);
                try {
                    channel.lock();
                    return new Directory(path, channel);
                } catch (IOException | RuntimeException failure) {
                    channel.close();
                    throw failure;
                }
            } catch (IOException failure) {
                LOG.log(System.Logger.Level.WARNING, "Unable to open a staging directory for Markdown", failure);
                throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
            }
        }

        @Override
        public void close() {
            try (channel) {
                deleteEntries(path);
            } catch (IOException failure) {
                LOG.log(System.Logger.Level.WARNING, "Unable to remove staged Markdown files", failure);
                return;
            }
            try {
                Files.deleteIfExists(path.resolve(LOCK));
                Files.deleteIfExists(path);
            } catch (IOException failure) {
                LOG.log(System.Logger.Level.WARNING, "Unable to remove the Markdown staging directory", failure);
            }
        }

        private static void deleteEntries(Path path) throws IOException {
            try (var files = Files.newDirectoryStream(path, file -> !file.getFileName().toString().equals(LOCK))) {
                for (Path file : files) Files.deleteIfExists(file);
            }
        }
    }
}
