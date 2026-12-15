package com.arte.article.application;

import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import com.arte.ai.pojo.context.ResourceSelection;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ArticleChatMarkdownTest {
    private static final String DOCUMENT = """
            {"type":"doc","content":[
              {"type":"heading","attrs":{"nodeId":"refund","level":2},"content":[{"type":"text","text":"退款"}]},
              {"type":"paragraph","attrs":{"nodeId":"condition"},"content":[{"type":"text","text":"先🙂确认","marks":[{"type":"bold"}]}]},
              {"type":"orderedList","attrs":{"start":4},"content":[{"type":"listItem","content":[
                {"type":"paragraph","content":[{"type":"text","text":"检查"}]},
                {"type":"taskList","content":[{"type":"taskItem","attrs":{"checked":true},"content":[
                  {"type":"paragraph","content":[{"type":"text","text":"完成"}]}]}]}]}]},
              {"type":"table","content":[
                {"type":"tableRow","content":[{"type":"tableHeader","content":[{"type":"paragraph","content":[{"type":"text","text":"金额"}]}]}]},
                {"type":"tableRow","content":[{"type":"tableCell","content":[{"type":"paragraph","content":[{"type":"inlineMath","attrs":{"latex":"a+b"}}]}]}]}]},
              {"type":"heading","attrs":{"nodeId":"compare","level":2},"content":[{"type":"text","text":"其他"}]},
              {"type":"table","content":[{"type":"tableRow","content":[
                {"type":"tableCell","attrs":{"rowspan":2,"colspan":3},"content":[{"type":"paragraph","content":[{"type":"text","text":"记录"}]}]}]}]}
            ]}
            """;

    @Test
    void rendersSelectedChapterWithStructureAndKeepsReadabilityForMergedCells() {
        String chapter = material("chapter:refund");
        assertTrue(chapter.startsWith("## 退款"));
        assertTrue(chapter.contains("4. 检查\n\n   - [x] 完成"));
        assertTrue(chapter.contains("| 金额 |\n| --- |\n| $a+b$ |"));
        assertFalse(chapter.contains("## 其他"));
        assertTrue(material("whole").contains("行 1，列 1（跨 2 行、3 列）：记录"));
    }

    @Test
    void validatesUtf16AnchorsAndUsesTheFixedDocumentForNeighboringText() {
        assertEquals("**🙂**", material("range:condition:1:3"));
        assertThrows(AccessDeniedException.class, () -> material("range:condition:1:2"));
        assertEquals("## 退款\n\n**先**", material("before:condition:1:2"));
        assertEquals("**确认**\n\n检查", material("after:condition:3:2"));
        assertTrue(material("after:condition:3:6").contains("## 其他"));
        assertThrows(AccessDeniedException.class, () -> material("after:condition:3:21"));
    }

    @Test
    void keepsCompleteListsAndTablesInsideCrossNodeSelection() {
        String selected = material("span:condition:1:compare:1");
        assertTrue(selected.startsWith("**🙂确认**"));
        assertTrue(selected.contains("4. 检查"));
        assertTrue(selected.contains("| 金额 |"));
        assertTrue(selected.endsWith("## 其"));
        assertThrows(AccessDeniedException.class, () -> material("span:condition:2:compare:1"));
        assertThrows(AccessDeniedException.class, () -> material("span:compare:0:condition:3"));
    }

    @Test
    void omitsRetrievalEvidenceAlreadyCoveredByARequiredChapter() {
        String digest = ContentDigests.sha256(DOCUMENT);
        var chapter = new ResourceSelection("article", "doc", "1", null, null, "@md1:chapter:refund", null);
        var covered = new ResourceVersionRef("article", "doc", "1", null, "@md1:evidence:refund:condition", digest);
        var independent = new ResourceVersionRef("article", "doc", "1", null, "@md1:evidence:compare:compare", digest);
        assertEquals(List.of(independent), ArticleAiContextAdapter.supplementalEvidence(DOCUMENT, List.of(chapter),
                List.of(covered, independent, independent), 10));
    }

    @Test
    void preservesOldCanonicalReferencesAndChecksSummaryAgainstFixedContent() {
        String digest = ContentDigests.sha256(DOCUMENT);
        assertEquals(DOCUMENT, ArticleAiContextAdapter.fixedText(new ResourceVersionRef("article", "doc", "1", null, null, digest), DOCUMENT));
        var summary = new ResourceVersionRef("article", "doc", "1", null, "@md1:summary", digest);
        assertEquals("退款说明", ArticleAiContextAdapter.fixedText(summary, DOCUMENT, "退款说明"));
        assertThrows(AccessDeniedException.class, () -> ArticleAiContextAdapter.fixedText(summary, DOCUMENT + " ", "退款说明"));
    }

    private static String material(String selector) {
        return ArticleAiContextAdapter.fixedText(new ResourceVersionRef("article", "doc", "1", null,
                "@md1:" + selector, ContentDigests.sha256(DOCUMENT)), DOCUMENT);
    }
}
