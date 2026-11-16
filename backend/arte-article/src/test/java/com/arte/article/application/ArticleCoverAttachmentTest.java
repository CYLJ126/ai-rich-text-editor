package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAttachmentStore;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleCollaborationService.ref;
import static com.arte.article.contract.ArticleErrorCode.ATTACHMENT_IMAGE_INVALID;
import static com.arte.article.contract.ArticleErrorCode.ATTACHMENT_IMAGE_TOO_LARGE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ArticleCoverAttachmentTest {

    @Test
    void compressedImagesReportPixelLimitSeparatelyFromFormatMismatch() throws Exception {
        var image = new BufferedImage(4001, 4000, BufferedImage.TYPE_BYTE_BINARY);
        var encoded = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", encoded));
        assertTrue(encoded.size() < ArticleAttachmentService.MAX_BYTES);

        byte[] png = encoded.toByteArray();
        assertEquals(ATTACHMENT_IMAGE_TOO_LARGE,
                assertThrows(ArticleFailure.class, () -> ArticleAttachmentService.inspect("image/png", png)).code());
        assertEquals(ATTACHMENT_IMAGE_INVALID,
                assertThrows(ArticleFailure.class, () -> ArticleAttachmentService.inspect("image/jpeg", png)).code());
    }

    @Test
    void coverReadsRequireArticleAccessAndAnExactRevisionLink() throws Exception {
        try (var source = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "", true)) {
            for (String stage : new String[]{"ac0", "ac3"}) {
                String ddl = Files.readString(Path.of("scripts/arte-article-" + stage + "-ddl-mysql.sql"))
                        .replace(" character set ascii collate ascii_bin", "")
                        .replaceAll("(?im)^\\h*engine\\h*=.*\\R", "").replace("json_valid(canonical_json)", "canonical_json is json");
                ScriptUtils.executeSqlScript(source.getConnection(), new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8)));
            }
            var transactions = mock(PublicTransactionRunner.class);
            when(transactions.readOnly(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
            var context = new ArticlePersistenceContext(source, transactions);
            var store = new ArticleAttachmentStore(context);
            var articles = new ArticleJdbcStore(context);
            var commands = mock(ArticleOrganizationCommands.class);
            var author = mock(TrustedActor.class);
            var reader = mock(TrustedActor.class);
            var attachments = new ArticleAttachmentService(store, articles, commands, null, null, transactions);
            var scope = new Scope("tenant", "workspace");
            var original = new Target(scope, "article-original");
            var copy = new Target(scope, "article-copy");
            var now = Instant.parse("2026-11-16T00:00:00Z");
            articles.create(original, "原文", "author", null, now);
            articles.create(copy, "副本", "author", null, now);

            byte[] png = Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aDQ0AAAAASUVORK5CYII=");
            String digest = ArticleAnchors.digest(png);
            store.create(new Attachment(scope, "cover-1", "封面.png", "image/png", png.length, digest, "UPLOADING", 0,
                    now.plusSeconds(900)), "author", now);
            assertTrue(store.ready(scope, "cover-1", png, now.plusSeconds(3600), false));
            when(commands.allows(reader, scope, ref(original), ARTICLE_READ)).thenReturn(true);

            assertThrows(ArticleFailure.class, () -> attachments.referenced(reader, original, "cover-1", 1, null));
            attachments.bindCover(author, original, 1, "cover-1", original, 0);
            assertArrayEquals(png, attachments.referenced(reader, original, "cover-1", 1, null).bytes());
            assertThrows(ArticleFailure.class, () -> attachments.referenced(reader, original, "cover-1", 2, null));
            assertThrows(ArticleFailure.class, () -> attachments.referenced(reader, copy, "cover-1", 1, null));
            assertThrows(ArticleFailure.class, () -> attachments.independent(reader, scope, "cover-1"));

            attachments.bindCover(author, copy, 1, "cover-1", original, 1);
            when(commands.allows(reader, scope, ref(copy), ARTICLE_READ)).thenReturn(true);
            assertArrayEquals(png, attachments.referenced(reader, copy, "cover-1", 1, null).bytes());
            assertTrue(store.referenced("cover-1"));
            when(commands.allows(reader, scope, ref(original), ARTICLE_READ)).thenReturn(false);
            assertThrows(ArticleFailure.class, () -> attachments.referenced(reader, original, "cover-1", 1, null));
        }
    }
}
