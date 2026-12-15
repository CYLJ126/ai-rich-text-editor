package com.arte.article.application;

import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.application.TiptapJsonParser.Chunk;
import com.arte.article.application.TiptapJsonParser.Kind;
import com.arte.article.application.TiptapJsonParser.Limits;
import com.arte.article.application.TiptapJsonParser.SourceRange;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.core.pojo.platform.Scope;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
import static org.junit.jupiter.api.Assertions.*;

class TiptapJsonParserTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Target TARGET = new Target(new Scope("tenant", "workspace"), "article");
    private final ArticleDocumentCodec codec = new ArticleDocumentCodec(ArticleContentLimits.defaults());
    private final TiptapJsonParser parser = new TiptapJsonParser();

    @Test
    void keepsParagraphsIntactAndCombinesAdjacentSmallParagraphs() {
        Document example = document(paragraph("first", "甲".repeat(100)),
                paragraph("second", "乙".repeat(500)), paragraph("third", "丙".repeat(80)));
        List<Chunk> chunks = parser.parse(TARGET, example);

        assertEquals(List.of(100, 500, 80), chunks.stream().map(Chunk::estimatedTokens).toList());
        assertEquals(List.of("first", "second", "third"), chunks.stream()
                .map(chunk -> chunk.sources().getFirst().nodeId()).toList());
        assertTrue(chunks.stream().allMatch(chunk -> chunk.overlap().isEmpty()));

        List<Chunk> small = parser.parse(TARGET, document(paragraph("first", "第一段"), paragraph("second", "第二段")));
        assertEquals(1, small.size());
        assertEquals("第一段\n第二段", small.getFirst().text());
        assertEquals(4, small.getFirst().sources().getLast().textStart());
    }

    @Test
    void keepsHeadingPathsAndUnchangedSectionIdsAcrossEdits() {
        ObjectNode section = node("heading", "section", text("第一节"));
        ((ObjectNode) section.path("attrs")).put("level", 2);
        ObjectNode body = paragraph("body", "乙".repeat(510));
        ObjectNode peer = node("heading", "peer", text("下一章"));
        ObjectNode end = paragraph("end", "末尾");

        Document original = document(node("heading", "chapter", text("第一章")), paragraph("intro", "简介"),
                section, body, peer, end);
        List<Chunk> chunks = parser.parse(TARGET, original);
        assertEquals(chunks, parser.parse(TARGET, original));
        assertEquals(List.of("第一章", "第一节"), chunks.get(2).headings().stream()
                .map(TiptapJsonParser.Heading::title).toList());
        assertEquals("乙".repeat(510), chunks.get(2).text());
        assertTrue(chunks.get(2).overlap().isEmpty());
        assertEquals("下一章\n末尾", chunks.getLast().renderedText());
        assertEquals(List.of("peer"), chunks.getLast().headings().stream().map(TiptapJsonParser.Heading::nodeId).toList());

        Document edited = document(node("heading", "chapter", text("第一章")), paragraph("intro", "修订后的简介".repeat(110)),
                section, body, peer, end);
        Chunk unchanged = parser.parse(TARGET, edited).getLast();
        assertEquals(chunks.getLast().id(), unchanged.id());
        assertEquals(chunks.getLast().digest(), unchanged.digest());
        assertNotEquals(chunks.getLast().id(),
                parser.parse(new Target(TARGET.scope(), "another"), original).getLast().id());
    }

    @Test
    void splitsLargeUnicodeTextWithBoundedOverlapAndResolvableUtf16Offsets() {
        String source = "甲🙂乙。".repeat(49);
        ObjectNode marked = text(source.substring(0, 10));
        marked.putArray("marks").add(node("bold", null));
        Document document = document(node("paragraph", "long", marked, text(source.substring(10))));
        Limits limits = new Limits(24, 25, 85, 5);
        List<Chunk> chunks = new TiptapJsonParser(limits).parse(TARGET, document);

        assertTrue(chunks.size() > 4);
        assertEquals(source, chunks.stream().map(Chunk::text).collect(Collectors.joining()));
        assertTrue(chunks.getFirst().text().endsWith("。"));
        assertTrue(chunks.getFirst().overlap().isEmpty());
        for (int i = 0; i < chunks.size(); i++) {
            Chunk chunk = chunks.get(i);
            assertWithin(chunk, limits);
            assertEquals(i, chunk.ordinal());
            assertRanges(source, chunk.text(), chunk.sources());
            if (i > 0) {
                assertFalse(chunk.overlap().isEmpty());
                assertTrue(chunks.get(i - 1).text().endsWith(chunk.overlap()));
                assertRanges(source, chunk.overlap(), chunk.overlapSources());
            }
        }
        SourceRange range = chunks.getLast().sources().getLast();
        assertEquals(source.substring(range.sourceStart(), range.sourceEnd()),
                ArticleAnchors.rangeText(document.json(), range.nodeId(), range.sourceStart(), range.sourceEnd()));
    }

    @Test
    void enforcesAllLimitsForUnbrokenTextAndSupportsALongArticle() {
        String ascii = "a".repeat(111);
        Limits limits = new Limits(100, 17, 19, 0);
        List<Chunk> asciiChunks = new TiptapJsonParser(limits).parse(TARGET, document(paragraph("ascii", ascii)));
        assertEquals(17, asciiChunks.getFirst().text().length());
        assertEquals(ascii, asciiChunks.stream().map(Chunk::text).collect(Collectors.joining()));
        asciiChunks.forEach(chunk -> assertWithin(chunk, limits));

        String longArticle = "字".repeat(200_000);
        List<Chunk> largeChunks = parser.parse(TARGET, document(paragraph("long", longArticle)));
        assertEquals(longArticle, largeChunks.stream().map(Chunk::text).collect(Collectors.joining()));
        assertEquals(largeChunks.size(), largeChunks.stream().map(Chunk::id).distinct().count());
        largeChunks.forEach(chunk -> assertWithin(chunk, Limits.defaults()));

        Limits tiny = new Limits(4, 4, 8, 1);
        List<Chunk> tinyChunks = new TiptapJsonParser(tiny).parse(TARGET,
                document(node("heading", "heading", text("🙂")), paragraph("emoji", "🙂".repeat(7))));
        assertEquals("🙂".repeat(8), tinyChunks.stream().map(Chunk::text).collect(Collectors.joining()));
        tinyChunks.forEach(chunk -> assertWithin(chunk, tiny));
    }

    @Test
    void retainsTableRowsAndHeadersAndSplitsOversizeCells() {
        String description = "说".repeat(90);
        Document document = document(node("table", "table",
                node("tableRow", "header", cell("tableHeader", "name", "名称"), cell("tableHeader", "desc", "说明")),
                node("tableRow", "r0", cell("tableCell", "firstName", "第一项"), cell("tableCell", "firstValue", "第一项说明")),
                node("tableRow", "r1", cell("tableCell", "a", "甲".repeat(36)), cell("tableCell", "b", "正常")),
                node("tableRow", "r2", cell("tableCell", "c", ""), cell("tableCell", "d", description)),
                node("tableRow", "r3", cell("tableCell", "e", ""), cell("tableCell", "f", "有值"))));
        Limits limits = new Limits(44, 65, 160, 4);
        List<Chunk> chunks = new TiptapJsonParser(limits).parse(TARGET, document);

        assertEquals("名称 | 说明\n第一项 | 第一项说明", chunks.getFirst().text());
        assertEquals("甲".repeat(36) + " | 正常", chunks.get(1).text());
        assertEquals("名称 | 说明", chunks.get(1).context());
        List<Chunk> split = chunks.subList(2, chunks.size() - 1);
        assertEquals(description, split.stream().map(Chunk::text).collect(Collectors.joining()));
        assertTrue(split.stream().allMatch(chunk -> chunk.sources().getFirst().nodeId().equals("pd")));
        assertTrue(split.stream().allMatch(chunk -> chunk.context().startsWith("说明")));
        assertEquals("— | 有值", chunks.getLast().text());
        assertTrue(chunks.stream().allMatch(chunk -> chunk.kind() == Kind.TABLE));
        chunks.forEach(chunk -> assertWithin(chunk, limits));
    }

    @Test
    void keepsCodeLinesNestedListsQuotesFormulasAndMediaReferences() {
        ObjectNode ordered = node("orderedList", "list",
                node("listItem", "item", paragraph("main", "主项"),
                        node("taskList", "nested", node("taskItem", "task", paragraph("check", "核对")))));
        ((ObjectNode) ordered.path("attrs")).put("start", 3);
        ((ObjectNode) ordered.at("/content/0/content/1/content/0/attrs")).put("checked", true);
        ObjectNode code = node("codeBlock", "code", text("first line of code\n".repeat(12)));
        ((ObjectNode) code.path("attrs")).put("language", "java");
        ObjectNode formula = node("blockMath", "formula");
        ((ObjectNode) formula.path("attrs")).put("latex", "a^2+b^2");
        ObjectNode image = node("image", "image");
        ((ObjectNode) image.path("attrs")).put("alt", "架构图").put("src", "https://example.com/private.png");
        ObjectNode audio = node("audio", "audio");
        ((ObjectNode) audio.path("attrs")).put("src", "https://example.com/private.mp3");
        ObjectNode inline = node("inlineMath", null);
        inline.putObject("attrs").put("latex", "x^2");
        Document document = document(ordered, node("blockquote", "quote",
                        node("paragraph", "quoted", text("式"), inline, node("hardBreak", null), text("结束"))),
                code, node("mermaid", "diagram", text("graph TD\nA-->B")), formula, image, audio);
        Limits limits = new Limits(40, 80, 200, 4);
        List<Chunk> chunks = new TiptapJsonParser(limits).parse(TARGET, document);

        assertEquals("3. 主项\n  - [x] 核对", chunks.getFirst().text());
        Chunk quote = chunks.get(1);
        assertEquals("引用", quote.context());
        assertEquals("式x^2\n结束", quote.text());
        assertNull(quote.sources().get(1).sourceStart());
        assertEquals(1, quote.sources().get(2).sourceStart());
        List<Chunk> codeChunks = chunks.stream().filter(chunk -> chunk.kind() == Kind.CODE).toList();
        assertTrue(codeChunks.size() > 1);
        assertEquals("first line of code\n".repeat(12), codeChunks.stream().map(Chunk::text).collect(Collectors.joining()));
        assertTrue(codeChunks.stream().allMatch(chunk -> chunk.text().endsWith("\n") && chunk.context().equals("java")));
        assertTrue(chunks.stream().anyMatch(chunk -> chunk.kind() == Kind.DIAGRAM));
        assertEquals("latex", chunks.get(chunks.size() - 3).sources().getFirst().attribute());
        assertEquals("架构图", chunks.get(chunks.size() - 2).text());
        assertEquals("audio", chunks.getLast().sources().getFirst().nodeId());
        assertNull(chunks.getLast().sources().getFirst().sourceStart());
        assertTrue(chunks.stream().noneMatch(chunk -> chunk.renderedText().contains("https://")));
        chunks.forEach(chunk -> assertWithin(chunk, limits));
    }

    @Test
    void indexesFileNamesWithoutBlockingTheArticleOrIncludingAttachmentKeys() {
        ObjectNode file = node("fileAttachment", "file");
        ((ObjectNode) file.path("attrs")).put("attachmentId", "internal-file-key").put("name", "附件.pdf");
        var document = new ArticleDocumentCodec(ArticleContentLimits.defaults(), true).validate(
                new DocumentInput(SCHEMA_VERSION, node("doc", null, paragraph("intro", "前文"), file, paragraph("tail", "后文")).toString()));
        var chunks = parser.parse(TARGET, document);

        assertEquals(List.of("前文", "附件.pdf", "后文"), chunks.stream().map(Chunk::text).toList());
        assertEquals("name", chunks.get(1).sources().getFirst().attribute());
        assertTrue(chunks.stream().noneMatch(chunk -> chunk.renderedText().contains("internal-file-key")));
    }

    private Document document(JsonNode... nodes) {
        return codec.validate(new DocumentInput(SCHEMA_VERSION, node("doc", null, nodes).toString()));
    }

    private static ObjectNode paragraph(String id, String value) {
        return value.isEmpty() ? node("paragraph", id) : node("paragraph", id, text(value));
    }

    private static ObjectNode cell(String type, String id, String value) {
        return node(type, id, paragraph("p" + id, value));
    }

    private static ObjectNode text(String value) {
        return node("text", null).put("text", value);
    }

    private static ObjectNode node(String type, String id, JsonNode... children) {
        ObjectNode node = JSON.createObjectNode().put("type", type);
        if (id != null) node.putObject("attrs").put("nodeId", id);
        if (children.length > 0) node.putArray("content").addAll(List.of(children));
        return node;
    }

    private static void assertWithin(Chunk chunk, Limits limits) {
        assertTrue(chunk.estimatedTokens() <= limits.maxTokens());
        String rendered = chunk.renderedText();
        assertEquals(rendered.codePointCount(0, rendered.length()), chunk.codePoints());
        assertEquals(rendered.getBytes(StandardCharsets.UTF_8).length, chunk.utf8Bytes());
        assertTrue(chunk.codePoints() <= limits.maxCodePoints());
        assertTrue(chunk.utf8Bytes() <= limits.maxUtf8Bytes());
        assertTrue(StandardCharsets.UTF_8.newEncoder().canEncode(rendered));
    }

    private static void assertRanges(String source, String chunk, List<SourceRange> ranges) {
        assertFalse(ranges.isEmpty());
        for (SourceRange range : ranges) {
            assertEquals("long", range.nodeId());
            assertEquals(source.substring(range.sourceStart(), range.sourceEnd()),
                    chunk.substring(range.textStart(), range.textEnd()));
        }
    }
}
