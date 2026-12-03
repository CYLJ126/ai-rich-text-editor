package com.arte.app.platform.ai.image;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 检查聊天文档按实际内容提取，以及无文字和危险输入的拒绝行为。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 17:40 ✾
 */
class AiDocumentTextTest {
    private static final String CONTENT_TYPES = """
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
            <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
            </Types>
            """;
    private static final String DOCUMENT = """
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
            <w:body><w:p><w:r><w:t>项目编号 P01</w:t></w:r></w:p></w:body></w:document>
            """;

    @TempDir
    Path directory;

    @Test
    void extractsPdfTextAndRejectsPdfWithNoTextLayer() throws Exception {
        Path source = directory.resolve("fixture.pdf");
        Path text = directory.resolve("fixed.txt");
        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(80, 700);
                content.showText("P01 sample text");
                content.endText();
            }
            pdf.save(source.toFile());
        }
        AiDocumentText.extract(source, AiDocumentText.PDF, text);
        assertEquals("P01 sample text", Files.readString(text));
        try (PDDocument empty = new PDDocument()) {
            empty.addPage(new PDPage());
            empty.save(source.toFile());
        }
        assertEquals("DOCUMENT_NO_TEXT", assertThrows(AiUploadFailure.class,
                () -> AiDocumentText.extract(source, AiDocumentText.PDF, text)).code);
    }

    @Test
    void extractsDocxParagraphsAndRejectsExternalEntitiesAndMacroParts() throws Exception {
        Path source = directory.resolve("fixture.docx");
        Path text = directory.resolve("fixed.txt");
        writeDocx(source, DOCUMENT, false);
        AiDocumentText.extract(source, AiDocumentText.DOCX, text);
        assertEquals("项目编号 P01", Files.readString(text));
        assertEquals("DOCUMENT_INVALID", assertThrows(AiUploadFailure.class,
                () -> AiDocumentText.extract(source, AiDocumentText.PDF, text)).code);
        writeDocx(source, "<!DOCTYPE document [<!ENTITY local SYSTEM 'file:///unavailable'>]>" + DOCUMENT.replace("项目编号 P01", "&local;"), false);
        assertEquals("DOCUMENT_INVALID", assertThrows(AiUploadFailure.class,
                () -> AiDocumentText.extract(source, AiDocumentText.DOCX, text)).code);
        writeDocx(source, DOCUMENT, true);
        assertEquals("DOCUMENT_INVALID", assertThrows(AiUploadFailure.class,
                () -> AiDocumentText.extract(source, AiDocumentText.DOCX, text)).code);
    }

    private static void writeDocx(Path destination, String xml, boolean macro) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(destination))) {
            entry(zip, "[Content_Types].xml", CONTENT_TYPES);
            entry(zip, "word/document.xml", xml);
            if (macro) {
                entry(zip, "word/vbaProject.bin", "synthetic marker");
            }
        }
    }

    private static void entry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
