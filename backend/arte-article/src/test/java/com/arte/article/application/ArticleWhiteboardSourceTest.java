package com.arte.article.application;

import com.arte.article.contract.ArticleCanvas.Source;
import com.arte.article.contract.ArticleFailure;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class ArticleWhiteboardSourceTest {
    private static final String STROKE = """
            {"id":"pen-1","type":"freedraw","x":1,"y":2,"width":30,"height":20,"angle":0,
              "isDeleted":false,"points":[[0,0],[30,20]],"pressures":[0.1,0.8],"simulatePressure":false}
            """;

    private static String source(String element) {
        return ArticleWhiteboardSource.empty().replace("\"elements\":[]", "\"elements\":[" + element + "]");
    }

    @Test
    void preservesStrokeAndPressureAndCanonicalDigest() {
        String nativeSource = source(STROKE);
        assertTrue(ArticleWhiteboardSource.canonical(nativeSource).contains("\"pressures\":[0.1,0.8]"));
        assertEquals(ArticleWhiteboardSource.canonical(nativeSource), ArticleWhiteboardSource.canonical(ArticleWhiteboardSource.canonical(nativeSource)));
        assertEquals(1, ArticleCanvasSource.validate(new Source("whiteboard", "白板", nativeSource,
                ArticleAnchors.digest(nativeSource.getBytes(StandardCharsets.UTF_8)), 1)).size());
    }

    @Test
    void rejectsActiveElementsForeignAssetsBadPressureAndBrokenBindings() {
        assertThrows(ArticleFailure.class, () -> ArticleWhiteboardSource.validate(source(STROKE.replace("freedraw", "embeddable"))));
        assertThrows(ArticleFailure.class, () -> ArticleWhiteboardSource.validate(source(STROKE.replace("0.8", "1.8"))));
        assertThrows(ArticleFailure.class, () -> ArticleWhiteboardSource.validate(source(STROKE.replace("\"angle\":0", "\"angle\":0,\"frameId\":\"missing\""))));
        assertThrows(ArticleFailure.class, () -> ArticleWhiteboardSource.validate(source(STROKE.replace("\"angle\":0", "\"angle\":0,\"link\":\"javascript:alert(1)\""))));
        assertThrows(ArticleFailure.class, () -> ArticleWhiteboardSource.validate(ArticleWhiteboardSource.empty().replace("\"appState\":{", "\"appState\":{\"scrollX\":3,")));
    }
}
