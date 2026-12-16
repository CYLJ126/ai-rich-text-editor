package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import static com.arte.article.contract.ArticleErrorCode.*;

/**
 * 文章上传附件
 * <p>
 * Stages an attachment until its size, digest and format have been checked.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/17 13:13 ✾
 */
public record ArticleUploadFile(Path path) implements AutoCloseable {

    public static ArticleUploadFile create() {
        try {
            return new ArticleUploadFile(Files.createTempFile("arte-article-upload-", ".tmp"));
        } catch (IOException failure) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
    }

    /**
     * Streams to disk up to the limit. A negative expected length denotes a streaming request without Content-Length.
     */
    public void receive(InputStream input, long expected, long limit) throws IOException {
        try (var out = Files.newOutputStream(path)) {
            byte[] buffer = new byte[64 * 1024];
            long received = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                received += read;
                if (received > limit) throw new ArticleFailure(LIMIT_EXCEEDED);
                if (expected >= 0 && received > expected) throw new ArticleFailure(ATTACHMENT_UPLOAD_MISMATCH);
                out.write(buffer, 0, read);
            }
            if (expected >= 0 && received != expected) throw new ArticleFailure(ATTACHMENT_UPLOAD_MISMATCH);
        }
    }

    String digest() throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(path), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Override
    public void close() {
        try {
            Files.deleteIfExists(path);
        } catch (IOException failure) {
            System.getLogger(ArticleUploadFile.class.getName()).log(System.Logger.Level.WARNING, "Unable to clean staged article upload", failure);
        }
    }
}
