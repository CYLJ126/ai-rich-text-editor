package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.media.pic.StaticSvg;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
    void acceptsStylesAndLocalResourcesInBothAttachmentUploadPaths() throws Exception {
        byte[] exported = """
                <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink"
                     xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" width="40mm" height="20mm"
                     viewBox="0 0 160 80" class="h-full w-auto max-w-none">
                  <metadata><rdf:RDF/></metadata>
                  <style type="text/css"><![CDATA[
                    .logo { fill: url("#gradient"); }
                    .label { letter-spacing: 2px; fill: rgb(50, 80, 120); }
                  ]]></style>
                  <defs>
                    <linearGradient id="gradient"><stop offset="0" stop-color="#456"/></linearGradient>
                    <path id="mark" d="M2 2H26V26Z"/>
                  </defs>
                  <use class="logo" xlink:href="#mark" style="opacity: .9"/>
                  <text class="label" letter-spacing="2" x="30" y="20" xml:space="preserve">ARTE</text>
                  <image width="1" height="1"
                         href="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aDQ0AAAAASUVORK5CYII="/>
                </svg>
                """.getBytes(StandardCharsets.UTF_8);
        var attachment = new Attachment(new Scope("tenant", "workspace"), "logo", "logo.svg", StaticSvg.MEDIA_TYPE,
                exported.length, ArticleAnchors.digest(exported), "UPLOADING", 0, Instant.EPOCH);
        assertSame(exported, ArticleAttachmentService.prepareInlineUpload(attachment, exported));
        try (var staged = ArticleUploadFile.create()) {
            staged.receive(new ByteArrayInputStream(exported), exported.length, StaticSvg.MAX_BYTES);
            assertDoesNotThrow(() -> ArticleAttachmentService.validateStagedUpload(attachment, staged));
        }
    }

    @Test
    void removesOnlyNavigationAttributesFromSvgAnchors() {
        byte[] original = """
                <s:svg xmlns:s="http://www.w3.org/2000/svg" xmlns:l="http://www.w3.org/1999/xlink" viewBox="0 0 80 40">
                  <s:style>a.mark > path { opacity: .9; }</s:style>
                  <s:defs><s:path id="mark" d="M0 0H16V16Z"/></s:defs>
                  <s:a href="https://example.test/" l:href="https://example.test/" target="_blank" rel="noopener"
                       ping="https://example.test/ping" l:show="new" transform="translate(4 6)" class="mark&#10;icon">
                    <s:path d="M2 2H10V10Z"/>
                    <s:use l:href="#mark"/>
                  </s:a>
                </s:svg>
                """.getBytes(StandardCharsets.UTF_8);
        var ticket = svgTicket(original);
        byte[] cleaned = ArticleAttachmentService.prepareInlineUpload(ticket, original);
        String xml = new String(cleaned, StandardCharsets.UTF_8);
        assertTrue(xml.contains("<s:a"));
        assertTrue(xml.contains("class=\"mark&#10;icon\""));
        assertTrue(xml.contains("transform=\"translate(4 6)\""));
        assertTrue(xml.contains("a.mark &gt; path") || xml.contains("a.mark > path"));
        assertTrue(xml.contains("l:href=\"#mark\""));
        assertFalse(xml.contains("https:"));
        assertFalse(xml.contains("target="));
        assertFalse(xml.contains("rel="));
        assertFalse(xml.contains("ping="));
        assertFalse(xml.contains("l:show="));
        assertSame(cleaned, ArticleAttachmentService.prepareInlineUpload(svgTicket(cleaned), cleaned));
        assertEquals(ArticleErrorCode.ATTACHMENT_UPLOAD_MISMATCH, assertThrows(ArticleFailure.class,
                () -> ArticleAttachmentService.prepareInlineUpload(ticket, cleaned)).code());
    }

    @Test
    void rejectsSvgWithActiveContentOrUnsupportedXml() {
        String root = """
                <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 80 40">%s</svg>
                """;
        for (String invalid : new String[]{root.formatted("<script/>"), root.formatted("<rect onload=\"noop\"/>"),
                root.formatted("<rect fill=\"url(https://example.test/gradient)\"/>"), root.formatted("<foreignObject/>"),
                root.formatted("<style>@import 'external.css';</style>"),
                root.formatted("<style>.x { fill: ur\\6c(https://example.test/gradient); }</style>"),
                root.formatted("<style>.x { background: 0/**/url(https://example.test/image); }</style>"),
                root.formatted("<style>.x { background: image-set('https://example.test/image' 1x); }</style>"),
                root.formatted("<use xlink:href=\"other.svg#mark\"/>"),
                root.formatted("<image href=\"https://example.test/logo.png\"/>"),
                root.formatted("<image href=\"data:image/svg+xml;base64,PHN2Zy8+\"/>"),
                root.formatted("<image href=\"data:image/png;base64,PHN2Zy8+\"/>"),
                root.formatted("<a href=\"https://example.test/\" onload=\"noop\"><path/></a>"),
                root.formatted("<a href=\"https://example.test/\"><script/></a>"),
                root.formatted("<a href=\"https://example.test/\" style=\"fill:url(https://example.test/pattern)\"/>"),
                root.formatted("<a xmlns=\"http://www.w3.org/1999/xhtml\" href=\"https://example.test/\"/>"),
                root.formatted("<g xml:base=\"https://example.test/\"/>"),
                "<?xml-stylesheet type=\"text/css\" href=\"external.css\"?>" + root.formatted(""),
                "<!DOCTYPE svg>" + root.formatted(""), "<svg"}) {
            byte[] bytes = invalid.getBytes(StandardCharsets.UTF_8);
            assertEquals(ArticleErrorCode.ATTACHMENT_SVG_INVALID, assertThrows(ArticleFailure.class,
                    () -> ArticleAttachmentService.prepareInlineUpload(svgTicket(bytes), bytes)).code());
        }
    }

    private static Attachment svgTicket(byte[] bytes) {
        return new Attachment(new Scope("tenant", "workspace"), "logo", "logo.svg", StaticSvg.MEDIA_TYPE,
                bytes.length, ArticleAnchors.digest(bytes), "UPLOADING", 0, Instant.EPOCH);
    }
}
