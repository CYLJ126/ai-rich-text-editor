package com.arte.article.application;

import com.arte.article.contract.ArticleAi.*;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.pojo.ArticleContentLimits;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 AI 文本转换和固定选区修改。
 */
class ArticleAiDocumentTest {

    private final ArticleDocumentCodec codec = new ArticleDocumentCodec(ArticleContentLimits.defaults());
    private final JsonMapper json = JsonMapper.builder().build();
    private static final String DOCUMENT = """
            {"type":"doc","content":[
              {"type":"heading","attrs":{"nodeId":"first","level":1},"content":[{"type":"text","text":"第一章"}]},
              {"type":"paragraph","attrs":{"nodeId":"paragraph"},"content":[
                {"type":"text","marks":[{"type":"bold"}],"text":"前🙂目"},
                {"type":"text","text":"标后"}
              ]},
              {"type":"heading","attrs":{"nodeId":"nested","level":2},"content":[{"type":"text","text":"一节"}]},
              {"type":"paragraph","attrs":{"nodeId":"body"},"content":[{"type":"text","text":"章节正文"}]},
              {"type":"heading","attrs":{"nodeId":"other","level":1},"content":[{"type":"text","text":"第二章"}]}
            ]}
            """;

    @Test
    void quickTranslationPreservesOriginalMarksAndInsertsOnlyAtTheFixedRange() {
        Range range = new Range("paragraph", 3, 5);
        ArticleDocumentCodec.Document appended = codec.validate(
                ArticleAiDocument.translate(DOCUMENT, range, TranslationPlacement.APPEND_INLINE, "target"));
        assertEquals("前🙂目标（target）后", ArticleAnchors.nodeText(appended.json(), "paragraph"));
        JsonNode content = json.readTree(appended.json()).path("content").get(1).path("content");
        assertEquals("bold", content.get(0).path("marks").get(0).path("type").asString());
        ArticleDocumentCodec.Document replaced = codec.validate(
                ArticleAiDocument.translate(DOCUMENT, range, TranslationPlacement.REPLACE, "target"));
        assertEquals("前🙂target后", ArticleAnchors.nodeText(replaced.json(), "paragraph"));
        assertThrows(ArticleFailure.class, () -> ArticleAiDocument.translate(DOCUMENT,
                new Range("paragraph", 2, 5), TranslationPlacement.APPEND_INLINE, "target"));
    }

    @Test
    void quickTranslationCanSaveAnArticleWithPreviouslyPersistedCanvasDefaults() {
        String source = """
                {"type":"doc","content":[
                  {"type":"paragraph","attrs":{"nodeId":"p"},"content":[{"type":"text","text":"原文"}]},
                  {"type":"canvasBlock","attrs":{"nodeId":"embedded","canvasType":"mindmap","title":"脑图",
                    "data":"e30=","aiConversationId":"","aiModelId":0,"aiModelName":""}},
                  {"type":"canvasBlock","attrs":{"nodeId":"fixed","canvasType":"drawio",
                    "canvasId":"drawing","canvasVersionId":"drawing-v1",
                    "aiConversationId":"","aiModelId":0,"aiModelName":""}}
                ]}
                """;
        DocumentInput translated = ArticleAiDocument.translate(source, new Range("p", 0, 2),
                TranslationPlacement.APPEND_INLINE, "original");
        ArticleDocumentCodec.Document saved = codec.validate(translated);
        assertEquals("原文（original）", ArticleAnchors.nodeText(saved.json(), "p"));
        assertEquals(ArticleContracts.CANVAS_SCHEMA_VERSION, saved.schemaVersion());
        JsonNode blocks = json.readTree(saved.json()).path("content");
        JsonNode embedded = blocks.get(1).path("attrs");
        assertEquals("e30=", embedded.path("data").asString());
        assertEquals("脑图", embedded.path("title").asString());
        JsonNode fixed = blocks.get(2).path("attrs");
        assertEquals("drawing", fixed.path("canvasId").asString());
        assertEquals("drawing-v1", fixed.path("canvasVersionId").asString());
        for (String retired : List.of("aiConversationId", "aiModelId", "aiModelName")) {
            assertFalse(embedded.has(retired));
            assertFalse(fixed.has(retired));
        }
        assertEquals(saved, codec.validate(new DocumentInput(saved.schemaVersion(), saved.json())));
        String invalid = source.replace("\"aiModelId\":0", "\"unknownCanvasAttribute\":0");
        assertThrows(ArticleFailure.class, () -> codec.validate(ArticleAiDocument.translate(invalid,
                new Range("p", 0, 2), TranslationPlacement.APPEND_INLINE, "original")));
    }

    @Test
    void quickTranslationQuoteIsASiblingAndKeepsTheOriginalParagraph() {
        Range range = new Range("paragraph", 0, 6);
        ArticleDocumentCodec.Document changed = codec.validate(
                ArticleAiDocument.translate(DOCUMENT, range, TranslationPlacement.INSERT_QUOTE, "translated\nsecond line"));
        JsonNode blocks = json.readTree(changed.json()).path("content");
        JsonNode original = json.readTree(codec.validate(new DocumentInput(ArticleContracts.SCHEMA_VERSION, DOCUMENT)).json()).path("content");
        assertEquals(original.get(1), blocks.get(1));
        assertEquals(original.get(2), blocks.get(3));
        assertEquals("blockquote", blocks.get(2).path("type").asString());
        assertFalse(blocks.get(2).path("attrs").path("nodeId").asString().isBlank());
        assertEquals("translated", blocks.get(2).path("content").get(0).path("content").get(0).path("text").asString());
    }

    @Test
    void editorQuickTasksKeepAnEmptyInsertionPointAndInlineSpacing() {
        String document = """
                {"type":"doc","content":[
                  {"type":"paragraph","attrs":{"nodeId":"p-one"},"content":[{"type":"text","text":"Before"}]},
                  {"type":"paragraph","attrs":{"nodeId":"p-empty"}},
                  {"type":"paragraph","attrs":{"nodeId":"p-two"},"content":[{"type":"text","text":"After"}]}
                ]}
                """;
        var blank = new com.arte.article.contract.ArticleAi.Insertion("p-empty", 0);
        var end = new com.arte.article.contract.ArticleAi.Insertion("p-one", 6);
        assertEquals("Before", ArticleAiDocument.insertionMaterial(document, end, true));
        assertEquals("p-one", ArticleAiDocument.adjacentRanges(document, blank.nodeId()).before().nodeId());
        assertEquals("p-two", ArticleAiDocument.adjacentRanges(document, blank.nodeId()).after().nodeId());
        var written = codec.validate(ArticleAiDocument.insertAtCursor(document, blank, false, "中间新段"));
        assertEquals(List.of("Before", "中间新段", "After"), json.readTree(written.json()).path("content").values().stream()
                .map(block -> block.path("content").path(0).path("text").asString()).toList());
        var completed = codec.validate(ArticleAiDocument.insertAtCursor(document, end, true, " more"));
        assertEquals("Before more", ArticleAnchors.nodeText(completed.json(), "p-one"));
        assertThrows(ArticleFailure.class, () -> ArticleAiDocument.insertAtCursor(document, end, true, "a\nb"));
        assertThrows(ArticleFailure.class, () -> ArticleAiDocument.insertAtCursor(document,
                new com.arte.article.contract.ArticleAi.Insertion("p-one", 3), true, "oops"));
    }

    @Test
    void replacesOnlyTheConfirmedUtf16RangeAndRetainsSurroundingNodesAndMarks() {
        Range range = new Range("paragraph", 3, 5);
        assertEquals("目标", ArticleAnchors.rangeText(DOCUMENT, range.nodeId(), range.from(), range.to()));
        ArticleDocumentCodec.Document changed = codec.validate(ArticleAiDocument.replace(DOCUMENT, range, false, "人工修改\n第二行"));
        JsonNode original = json.readTree(codec.validate(new DocumentInput(ArticleContracts.SCHEMA_VERSION, DOCUMENT)).json()).path("content");
        JsonNode blocks = json.readTree(changed.json()).path("content");
        assertEquals(original.get(0), blocks.get(0));
        assertEquals(original.get(2), blocks.get(2));
        JsonNode content = blocks.get(1).path("content");
        assertEquals("前🙂", content.get(0).path("text").asString());
        assertEquals("bold", content.get(0).path("marks").get(0).path("type").asString());
        assertEquals("人工修改", content.get(1).path("text").asString());
        assertEquals("hardBreak", content.get(2).path("type").asString());
        assertEquals("第二行", content.get(3).path("text").asString());
        assertEquals("后", content.get(4).path("text").asString());
        assertThrows(ArticleFailure.class, () -> ArticleAiDocument.replace(DOCUMENT, new Range("paragraph", 2, 5), false, "损坏"));
    }

    @Test
    void decodesFencedOutputButPreservesOtherJsonAndProse() {
        assertEquals("第一行\n第二行", ArticleAiDocument.modelText("```json\n{\"text\":\"第一行\\n第二行\"}\n```"));
        for (String unchanged : new String[]{"正常的文章正文", "{\"text\":\"正文\",\"count\":1}",
                "{\"text\":\"第一条\",\"text\":\"第二条\"}", "{\"text\":\"正文\"}{\"text\":\"第二条\"}",
                "请使用 {\"text\":\"正文\"}"}) {
            assertEquals(unchanged, ArticleAiDocument.modelText(unchanged));
        }
    }

    @Test
    void continuationOnlyInsertsAtTheConfirmedEnd() {
        ArticleDocumentCodec.Document changed = codec.validate(ArticleAiDocument.replace(DOCUMENT, new Range("paragraph", 3, 5), true, "续写"));
        assertEquals("前🙂目标\n续写后", ArticleAnchors.nodeText(changed.json(), "paragraph"));
        ArticleDocumentCodec.Document withBreak = codec.validate(ArticleAiDocument.replace(DOCUMENT, new Range("paragraph", 3, 5), true, "\r\n续写"));
        assertEquals(changed.json(), withBreak.json());
    }

    @Test
    void chatAnswerInsertsAtTheExactOffsetAndPreservesTextAndMarks() {
        var anchor = new Insertion("paragraph", 3);
        assertEquals("前🙂〔插入位置〕目标后", ArticleAiDocument.chatInsertionContext(DOCUMENT, anchor));
        var changed = codec.validate(ArticleAiDocument.insertChatText(DOCUMENT, anchor, "第一行\n第二行"));
        assertEquals("前🙂第一行\n第二行目标后", ArticleAnchors.nodeText(changed.json(), "paragraph"));
        JsonNode content = json.readTree(changed.json()).path("content").get(1).path("content");
        assertEquals("bold", content.get(0).path("marks").get(0).path("type").asString());
        assertEquals("bold", content.get(4).path("marks").get(0).path("type").asString());
        assertEquals("标后", content.get(5).path("text").asString());
        assertThrows(ArticleFailure.class, () -> ArticleAiDocument.insertChatText(DOCUMENT, new Insertion("paragraph", 2), "无效"));
        assertThrows(ArticleFailure.class, () -> ArticleAiDocument.chatInsertionContext(DOCUMENT, new Insertion("paragraph", 20)));
    }

    @Test
    void chatAnswerCanInsertAtTheBeginningEndOrEmptyParagraph() {
        assertEquals("新前🙂目标后", ArticleAnchors.nodeText(codec.validate(ArticleAiDocument.insertChatText(DOCUMENT,
                new Insertion("paragraph", 0), "新")).json(), "paragraph"));
        assertEquals("前🙂目标后新", ArticleAnchors.nodeText(codec.validate(ArticleAiDocument.insertChatText(DOCUMENT,
                new Insertion("paragraph", 6), "新")).json(), "paragraph"));
        String empty = """
                {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"empty"}}]}
                """;
        assertEquals("新", ArticleAnchors.nodeText(codec.validate(ArticleAiDocument.insertChatText(empty,
                new Insertion("empty", 0), "新")).json(), "empty"));
    }

    @Test
    void outlinePlacesValidatedBlocksAfterTheFixedChapter() {
        var target = new Selection(Material.CHAPTER, new Base(1, 1, null, null), null, false, false, "first");
        String outline = "## 主题\n- 要点";
        var changed = codec.validate(ArticleAiDocument.insertOutline(DOCUMENT, target, outline));
        var blocks = json.readTree(changed.json()).path("content");
        assertEquals("主题", blocks.get(4).path("content").get(0).path("text").asString());
        assertEquals("bulletList", blocks.get(5).path("type").asString());
        assertEquals("other", blocks.get(6).path("attrs").path("nodeId").asString());
    }

    @Test
    void selectsAdjacentBlocksInDocumentOrderAndRejectsAnEditedUndoAnchor() {
        var adjacent = ArticleAiDocument.adjacentRanges(DOCUMENT, "paragraph");
        assertEquals(new Range("first", 0, 3), adjacent.before());
        assertEquals(new Range("nested", 0, 2), adjacent.after());

        var changed = ArticleAiDocument.replace(DOCUMENT, new Range("paragraph", 3, 5), true, "续写").canonicalJson();
        assertThrows(ArticleFailure.class,
                () -> ArticleAiDocument.removeContinuation(changed.replace("标", "改"), "paragraph", "\n续写", "目标"));
        assertThrows(ArticleFailure.class,
                () -> ArticleAiDocument.removeContinuation(changed.replace("续写", "手改"), "paragraph", "\n续写", "目标"));
        var reversed = ArticleAiDocument.removeContinuation(changed, "paragraph", "\n续写", "目标");
        assertEquals("前🙂目标后", ArticleAnchors.nodeText(reversed.canonicalJson(), "paragraph"));
    }

    @Test
    void extractsAnExplicitFinalBodyWithoutFlatteningItsParagraphs() {
        assertEquals("第一段\n\n第二段", ArticleAiDocument.finalWritingText("写作思路\n\n### **改写后的正文**：\n\n> 第一段\n>\n> 第二段"));
        assertEquals("> 引自原文\n然后继续论述。", ArticleAiDocument.finalWritingText("> 引自原文\n然后继续论述。"));
        assertEquals("", ArticleAiDocument.finalWritingText("写作思路\n\n新增内容如下：\n"));
    }

    @Test
    void parsesApprovedMarkdownBlocksWithoutCreatingArbitraryHtmlOrUrlNodes() {
        ArticleDocumentCodec.Document result = codec.validate(ArticleAiDocument.fresh("## 提纲\n- 第一项\n- 第二项\n\n<img src=x>"));
        JsonNode blocks = json.readTree(result.json()).path("content");
        assertEquals("heading", blocks.get(0).path("type").asString());
        assertEquals(2, blocks.get(0).path("attrs").path("level").asInt());
        assertEquals("bulletList", blocks.get(1).path("type").asString());
        assertEquals(2, blocks.get(1).path("content").size());
        assertEquals("<img src=x>", blocks.get(2).path("content").get(0).path("text").asString());
    }

    @Test
    void chapterContainsNestedHeadingsAndStopsAtTheNextPeer() {
        String section = ArticleSections.canonical(DOCUMENT, "first");
        assertTrue(section.contains("章节正文"));
        assertTrue(section.contains("一节"));
        assertFalse(section.contains("第二章"));
        assertNull(ArticleSections.canonical(DOCUMENT, "paragraph"));
    }
}
