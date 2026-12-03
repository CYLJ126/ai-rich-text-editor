package com.arte.app.platform.ai.image;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.io.ScratchFile;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 有界提取聊天 PDF 和 DOCX 的正文。解析不发出网络请求，也不打开文档内嵌对象。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 17:40 ✾
 */
final class AiDocumentText {
    static final String PDF = "application/pdf";
    static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    static final String TRANSFORM = "document-text-v1";
    static final int TEXT_BYTES = 192 * 1024;
    private static final int TEXT_CHARS = 48_000;
    private static final int PDF_PAGES = 80;
    private static final int MAX_ENTRIES = 256;
    private static final int ZIP_BYTES = 32 * 1024 * 1024;
    private static final int XML_BYTES = 4 * 1024 * 1024;
    private static final String BODY = "word/document.xml";
    private static final String PARAGRAPHS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String CONTENT_TYPES = "http://schemas.openxmlformats.org/package/2006/content-types";
    private static final String MAIN = "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml";

    private AiDocumentText() {
    }

    static boolean supported(String mediaType) {
        return PDF.equals(mediaType) || DOCX.equals(mediaType);
    }

    static long extract(Path file, String mediaType, Path target) {
        TextBuffer text = new TextBuffer();
        try {
            switch (mediaType) {
                case PDF -> pdf(file, text);
                case DOCX -> docx(file, text);
                default -> throw AiUploadFailure.documentInvalid();
            }
        } catch (AiUploadFailure failure) {
            throw failure;
        } catch (Exception failure) {
            throw AiUploadFailure.documentInvalid();
        }
        String normalized = text.content().replaceAll("[\\p{Cc}&&[^\\r\\n\\t]]", "").strip();
        if (normalized.isEmpty()) {
            throw AiUploadFailure.documentNoText();
        }
        byte[] bytes = normalized.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > TEXT_BYTES) {
            throw AiUploadFailure.documentLimit();
        }
        try {
            Files.write(target, bytes);
            return bytes.length;
        } catch (IOException failure) {
            throw AiUploadFailure.storage();
        }
    }

    private static void pdf(Path file, TextBuffer text) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            if (!"%PDF-".equals(new String(input.readNBytes(5), StandardCharsets.US_ASCII))) {
                throw AiUploadFailure.documentInvalid();
            }
        }
        try (PDDocument document = Loader.loadPDF(file.toFile(),
                () -> new ScratchFile(MemoryUsageSetting.setupTempFileOnly(ZIP_BYTES)))) {
            if (document.isEncrypted()) {
                throw AiUploadFailure.documentInvalid();
            }
            if (document.getNumberOfPages() > PDF_PAGES) {
                throw AiUploadFailure.documentLimit();
            }
            new PDFTextStripper().writeText(document, text);
        }
    }

    private static void docx(Path file, TextBuffer text) throws Exception {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            if (zip.size() > MAX_ENTRIES) {
                throw AiUploadFailure.documentLimit();
            }
            Set<String> names = new HashSet<>();
            long bytes = 0;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (!names.add(name) || name.contains("..") || name.contains("\\") || name.startsWith("/")
                        || name.endsWith("vbaproject.bin") || name.startsWith("word/activex/")) {
                    throw AiUploadFailure.documentInvalid();
                }
                if (entry.getSize() < 0 || entry.getSize() > ZIP_BYTES - bytes) {
                    throw AiUploadFailure.documentLimit();
                }
                bytes += entry.getSize();
            }
            if (!mainDocument(zip)) {
                throw AiUploadFailure.documentInvalid();
            }
            XMLStreamReader doc = xml(zip, BODY);
            try {
                boolean body = false;
                boolean node = false;
                while (doc.hasNext()) {
                    int event = doc.next();
                    if (event == XMLStreamConstants.START_ELEMENT && PARAGRAPHS.equals(doc.getNamespaceURI())) {
                        if ("body".equals(doc.getLocalName())) {
                            body = true;
                        }
                        if (body && "t".equals(doc.getLocalName())) {
                            node = true;
                        }
                    } else if (event == XMLStreamConstants.END_ELEMENT && PARAGRAPHS.equals(doc.getNamespaceURI())) {
                        switch (doc.getLocalName()) {
                            case "t" -> node = false;
                            case "p" -> text.write('\n');
                            case "body" -> body = false;
                            default -> { }
                        }
                    } else if (node && (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA)) {
                        text.write(doc.getTextCharacters(), doc.getTextStart(), doc.getTextLength());
                    } else if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
                        throw AiUploadFailure.documentInvalid();
                    }
                }
            } finally {
                doc.close();
            }
        }
    }

    private static boolean mainDocument(ZipFile zip) throws Exception {
        XMLStreamReader types = xml(zip, "[Content_Types].xml");
        try {
            while (types.hasNext()) {
                int event = types.next();
                if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
                    throw AiUploadFailure.documentInvalid();
                }
                if (event == XMLStreamConstants.START_ELEMENT && "Override".equals(types.getLocalName())
                        && CONTENT_TYPES.equals(types.getNamespaceURI())
                        && ("/" + BODY).equals(types.getAttributeValue(null, "PartName"))) {
                    return MAIN.equals(types.getAttributeValue(null, "ContentType"));
                }
            }
            return false;
        } finally {
            types.close();
        }
    }

    private static XMLStreamReader xml(ZipFile zip, String name) throws Exception {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null || entry.isDirectory()) {
            throw AiUploadFailure.documentInvalid();
        }
        byte[] bytes;
        try (InputStream input = zip.getInputStream(entry)) {
            bytes = input.readNBytes(XML_BYTES + 1);
        }
        if (bytes.length > XML_BYTES) {
            throw AiUploadFailure.documentLimit();
        }
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
    }

    /**
     * 按字符限制提取器输出，避免完整文档文本进入内存后才拒绝。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 17:40 ✾
     */
    private static final class TextBuffer extends Writer {
        private final StringBuilder value = new StringBuilder();

        @Override
        public void write(char[] characters, int offset, int length) {
            if (length > TEXT_CHARS - value.length()) {
                throw AiUploadFailure.documentLimit();
            }
            value.append(characters, offset, length);
        }

        @Override
        public void write(int character) {
            if (value.length() >= TEXT_CHARS) {
                throw AiUploadFailure.documentLimit();
            }
            value.append((char) character);
        }

        String content() {
            return value.toString();
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
