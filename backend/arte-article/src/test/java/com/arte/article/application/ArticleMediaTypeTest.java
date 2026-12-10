package com.arte.article.application;

import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.utils.media.pic.StaticSvg;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ArticleMediaTypeTest {

    @Test
    void selectsLegacyMediaAndChecksItsContainer() {
        Map<String, String> samples = Map.of(
                "recording.MP3", "49443304000000000000",
                "quicktime.mov", "000000146674797071742020",
                "video.m4v", "00000014667479706d703432",
                "video.webm", "1a45dfa38a4282847765626d");
        samples.forEach((name, header) -> {
            String type = ArticleAttachmentService.mediaTypeForName(name);
            assertNotEquals(ArticleAttachmentService.DOWNLOAD_MEDIA_TYPE, type);
            assertDoesNotThrow(() -> ArticleAttachmentService.inspect(type, HexFormat.of().parseHex(header)));
            assertThrows(ArticleFailure.class,
                    () -> ArticleAttachmentService.inspect(type, "text content".getBytes(StandardCharsets.UTF_8)));
        });
        assertEquals(ArticleAttachmentService.DOWNLOAD_MEDIA_TYPE, ArticleAttachmentService.mediaTypeForName("report.pdf"));
    }

    @Test
    void acceptsStaticSvgAsAnImageAttachment() {
        byte[] bytes = """
                <svg xmlns="http://www.w3.org/2000/svg" width="100%" height="100%" viewBox="0 0 80 40">
                  <defs><clipPath id="frame"><rect width="80" height="40"/></clipPath></defs>
                  <g clip-path="url(#frame)"><circle cx="20" cy="20" r="15" fill="#456"/></g>
                </svg>
                """.getBytes(StandardCharsets.UTF_8);
        String media = ArticleAttachmentService.mediaTypeForName("diagram.SVG");
        assertEquals(StaticSvg.MEDIA_TYPE, media);
        assertTrue(ArticleAttachmentService.compatible("image", media));
        assertEquals("diagram.SVG", ArticleAttachmentService.validateManifest("diagram.SVG", media, bytes.length,
                ArticleAnchors.digest(bytes)));
        assertDoesNotThrow(() -> ArticleAttachmentService.inspect(media, bytes));
        assertEquals(ArticleErrorCode.ATTACHMENT_SVG_LIMIT, assertThrows(ArticleFailure.class,
                () -> ArticleAttachmentService.inspect(media, new byte[StaticSvg.MAX_BYTES + 1])).code());
    }

    @Test
    void rejectsSvgWithActiveContentOrUnsupportedXml() {
        String root = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 80 40\">%s</svg>";
        for (String invalid : new String[]{root.formatted("<script/>"), root.formatted("<rect onload=\"noop\"/>"),
                root.formatted("<rect fill=\"url(https://example.test/gradient)\"/>"), root.formatted("<foreignObject/>"),
                "<?xml-stylesheet type=\"text/css\" href=\"external.css\"?>" + root.formatted(""),
                "<!DOCTYPE svg>" + root.formatted(""), "<svg"}) {
            assertEquals(ArticleErrorCode.ATTACHMENT_SVG_INVALID, assertThrows(ArticleFailure.class,
                    () -> ArticleAttachmentService.inspect(StaticSvg.MEDIA_TYPE, invalid.getBytes(StandardCharsets.UTF_8))).code());
        }
    }
}
