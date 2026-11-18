package com.arte.article.application;

import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleCanvasAi.Selection;
import com.arte.article.contract.ArticleFailure;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.CANVAS_AI_SCOPE_EXCEEDED;
import static org.junit.jupiter.api.Assertions.*;

class ArticleCanvasAiSourceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TREE = """
            {"nodeData":{"id":"r","topic":"中心","root":true,"style":{"color":"red"},"children":[
              {"id":"a","topic":"A","image":{"url":"private-asset"},"children":[]},
              {"id":"b","topic":"B","expanded":false,"children":[]}]},"direction":2}
            """;

    @Test
    void createsEditableNativeGraphsWithCyclesAndEscapedLabels() {
        JsonNode graph = JSON.readTree("""
                {"status":"READY","summary":"测试","data":{"schemaVersion":1,"pages":[{"id":"p","title":"流程","layout":"TOP_DOWN",
                "nodes":[{"id":"a","label":"A <步骤>","shape":"PROCESS"},{"id":"b","label":"B","shape":"DECISION"}],
                "edges":[{"id":"e1","source":"a","target":"b","label":""},{"id":"e2","source":"b","target":"a","label":"循环"}]}]}}
                """);
        String source = ArticleCanvasAiSource.generate("drawio", graph);
        assertTrue(source.contains("&lt;步骤&gt;"));
        assertTrue(source.contains("html=0"));
        assertEquals(List.of("流程"), ArticleCanvasSource.validate(new ArticleCanvas.Source("drawio", "测试", source, ArticleCanvasAiSource.digest(source), 1)));
        assertEquals(source, ArticleCanvasAiSource.generate("drawio", graph));
        assertThrows(ArticleFailure.class, () -> ArticleCanvasAiSource.generate("drawio", JSON.readTree(graph.toString().replace("\"target\":\"b\"", "\"target\":\"missing\""))));
    }

    @Test
    void projectsOnlyChosenTextAndPatchesWithoutChangingUnselectedTreeState() {
        Selection selection = new Selection("BRANCH", null, List.of(), "a");
        JsonNode projection = ArticleCanvasAiSource.projection("mindmap", TREE, selection);
        assertFalse(projection.toString().contains("private-asset"));
        assertFalse(projection.toString().contains("expanded"));
        String digest = ArticleCanvasAiSource.digest(TREE);
        String selectionDigest = ArticleCanvasAiSource.digest(projection.toString());
        JsonNode patch = patch(digest, selectionDigest, "[{\"op\":\"RENAME_NODE\",\"nodeId\":\"a\",\"text\":\"修改后\"}]");
        String changed = ArticleCanvasAiSource.patch("mindmap", TREE, selection, digest, selectionDigest, patch);
        JsonNode before = JSON.readTree(TREE), after = JSON.readTree(changed);
        assertEquals(before.path("nodeData").path("children").get(1), after.path("nodeData").path("children").get(1));
        assertEquals(before.path("nodeData").path("style"), after.path("nodeData").path("style"));
        assertEquals("修改后", after.path("nodeData").path("children").get(0).path("topic").asString());
        assertEquals(CANVAS_AI_SCOPE_EXCEEDED, assertThrows(ArticleFailure.class, () -> ArticleCanvasAiSource.patch("mindmap", TREE, selection, digest, selectionDigest,
                patch(digest, selectionDigest, "[{\"op\":\"RENAME_NODE\",\"nodeId\":\"b\",\"text\":\"越界\"}]"))).code());
    }

    @Test
    void rejectsUnknownActionsDuplicateIdsDigestChangesAndUnboundedTrees() {
        Selection selection = new Selection("WHOLE", null, List.of(), null);
        String basis = ArticleCanvasAiSource.digest(TREE), digest = ArticleCanvasAiSource.digest(ArticleCanvasAiSource.projection("mindmap", TREE, selection).toString());
        for (String operations : List.of("[{\"op\":\"DELETE_NODE\",\"nodeId\":\"a\"}]",
                "[{\"op\":\"ADD_CHILD\",\"parentNodeId\":\"r\",\"subtree\":{\"id\":\"a\",\"topic\":\"重复\",\"children\":[]}}]")) {
            assertThrows(ArticleFailure.class, () -> ArticleCanvasAiSource.patch("mindmap", TREE, selection, basis, digest, patch(basis, digest, operations)));
        }
        assertThrows(ArticleFailure.class, () -> ArticleCanvasAiSource.patch("mindmap", TREE, selection, basis, digest, patch("0".repeat(64), digest, "[]")));
        String root = "{\"id\":\"n32\",\"topic\":\"深度\",\"children\":[]}";
        for (int i = 31; i >= 0; i--) {
            root = "{\"id\":\"n" + i + "\",\"topic\":\"深度\",\"children\":[" + root + "]}";
        }
        JsonNode tooDeep = JSON.readTree("{\"status\":\"READY\",\"summary\":\"过深\",\"data\":{\"schemaVersion\":1,\"root\":" + root + "}}");
        assertThrows(ArticleFailure.class, () -> ArticleCanvasAiSource.generate("mindmap", tooDeep));
        assertTrue(ArticleCanvasAiSource.question(JSON.readTree("{\"status\":\"NEEDS_INPUT\",\"question\":\"哪个场景？\",\"options\":[\"采购\"]}")));
        assertThrows(ArticleFailure.class, () -> ArticleCanvasAiSource.question(JSON.readTree("{\"status\":\"NEEDS_INPUT\",\"question\":\"哪个场景？\",\"options\":[],\"script\":\"x\"}")));
    }

    @Test
    void selectedDrawioPatchPreservesGeometryAndOtherPages() {
        String source = """
                <mxfile><diagram id="p" name="第一页"><mxGraphModel><root><mxCell id="0"/><mxCell id="1" parent="0"/>
                <mxCell id="a" value="原文" vertex="1" parent="1" style="fillColor=#ffeeaa"><mxGeometry x="10" y="20" width="80" height="40" as="geometry"/></mxCell>
                <mxCell id="b" value="其他" vertex="1" parent="1"><mxGeometry x="300" y="20" width="80" height="40" as="geometry"/></mxCell>
                </root></mxGraphModel></diagram><diagram id="other" name="第二页"><mxGraphModel><root><mxCell id="0"/><mxCell id="1" parent="0"/></root></mxGraphModel></diagram></mxfile>
                """;
        Selection selected = new Selection("NODES", "p", List.of("a"), null);
        String digest = ArticleCanvasAiSource.digest(source), projection = ArticleCanvasAiSource.digest(ArticleCanvasAiSource.projection("drawio", source, selected).toString());
        String changed = ArticleCanvasAiSource.patch("drawio", source, selected, digest, projection,
                patch(digest, projection, "[{\"op\":\"RENAME_NODE\",\"nodeId\":\"a\",\"text\":\"新文\"},{\"op\":\"ADD_NODE\",\"tempId\":\"next\",\"anchorNodeId\":\"a\",\"label\":\"新点\",\"shape\":\"PROCESS\"}]"));
        assertTrue(changed.contains("fillColor=#ffeeaa"));
        assertTrue(changed.contains("value=\"新文\""));
        assertTrue(changed.contains("x=\"10\""));
        assertTrue(changed.contains("id=\"other\""));
        assertEquals(CANVAS_AI_SCOPE_EXCEEDED, assertThrows(ArticleFailure.class, () -> ArticleCanvasAiSource.patch("drawio", source, selected, digest, projection,
                patch(digest, projection, "[{\"op\":\"ADD_EDGE\",\"tempId\":\"edge\",\"source\":\"a\",\"target\":\"b\",\"label\":\"\"}]"))).code());
    }

    private static JsonNode patch(String basis, String selection, String operations) {
        return JSON.readTree("{\"status\":\"READY\",\"summary\":\"修改\",\"data\":{\"schemaVersion\":1,\"basisDigest\":\"" + basis
                + "\",\"selectionDigest\":\"" + selection + "\",\"operations\":" + operations + "}}");
    }
}
