package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.utils.media.pic.StaticSvg;

import javax.xml.stream.XMLStreamException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static com.arte.article.contract.ArticleErrorCode.*;

/**
 * Validates SVG attachments and produces the PNG used in public delivery snapshots.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/10 14:17 ✾
 */
final class ArticleSvg {
    private ArticleSvg() {
    }

    static byte[] prepareUpload(byte[] bytes) {
        try {
            return StaticSvg.removeNavigationForDisplay(bytes);
        } catch (StaticSvg.LimitExceeded limit) {
            throw new ArticleFailure(ATTACHMENT_SVG_LIMIT);
        } catch (XMLStreamException invalid) {
            throw new ArticleFailure(ATTACHMENT_SVG_INVALID);
        }
    }

    static void validate(InputStream bytes, long size) {
        if (size > StaticSvg.MAX_BYTES) throw new ArticleFailure(ATTACHMENT_SVG_LIMIT);
        try {
            StaticSvg.validateForDisplay(bytes);
        } catch (StaticSvg.LimitExceeded limit) {
            throw new ArticleFailure(ATTACHMENT_SVG_LIMIT);
        } catch (XMLStreamException invalid) {
            throw new ArticleFailure(ATTACHMENT_SVG_INVALID);
        }
    }

    static Binary raster(Binary original) {
        byte[] bytes = original.bytes();
        validate(new ByteArrayInputStream(bytes), bytes.length);
        int limit = ArticleAttachmentService.MAX_PACKAGED_IMAGE_BYTES;
        try (var source = ArticleUploadFile.create(); var png = ArticleUploadFile.create()) {
            Files.write(source.path(), bytes);
            List<String> command = new ArrayList<>();
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
                command.addAll(List.of("prlimit", "--as=671088640", "--cpu=8", "--fsize=" + limit, "--"));
            }
            // Use stdin so the renderer has no source path to resolve relative file references against.
            command.addAll(List.of("rsvg-convert", "--format=png", "--output=" + png.path()));
            Process process = new ProcessBuilder(command)
                    .redirectInput(source.path().toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (!process.waitFor(12, TimeUnit.SECONDS)) throw new ArticleFailure(LIMIT_EXCEEDED);
                int exit = process.exitValue();
                if (exit == 152 || exit == 153) throw new ArticleFailure(LIMIT_EXCEEDED);
                if (exit == 126 || exit == 127) throw new ArticleFailure(CAPABILITY_NOT_READY);
                if (exit != 0) throw new ArticleFailure(ATTACHMENT_SVG_INVALID);
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            }
            try (InputStream derivative = Files.newInputStream(png.path())) {
                byte[] payload = derivative.readNBytes(limit + 1);
                ArticleDeliveryService.requireDerivativeBudget(payload.length);
                ArticleAttachmentService.inspect("image/png", payload);
                return new Binary("article-image.png", "image/png", payload);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        } catch (IOException failure) {
            throw new ArticleFailure(CAPABILITY_NOT_READY);
        }
    }
}
