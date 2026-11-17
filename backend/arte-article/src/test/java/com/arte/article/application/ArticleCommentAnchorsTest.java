package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Anchor;
import com.arte.article.contract.ArticleCollaboration.AnchorSegment;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ArticleCommentAnchorsTest {

    @Test
    void checksEachSegmentAgainstTheSameRevisionAndReadsLegacyAnchorJson() {
        JsonMapper json = JsonMapper.builder().build();
        String canonical = """
                {"type":"doc","content":[
                  {"type":"paragraph","attrs":{"nodeId":"a"},"content":[{"type":"text","text":"前🌱"}]},
                  {"type":"paragraph","attrs":{"nodeId":"b"},"content":[{"type":"text","text":"中段"}]},
                  {"type":"paragraph","attrs":{"nodeId":"c"},"content":[{"type":"text","text":"末段"}]}
                ]}
                """;
        String legacyJson = """
                {"revisionNo":1,"nodeId":"a","start":1,"end":3,"selectedTextDigest":"%s"}
                """.formatted(hash("🌱"));
        Anchor legacy = json.readValue(legacyJson, Anchor.class);
        assertTrue(ArticleAnchors.matches(legacy, canonical));
        assertEquals(List.of(), legacy.additionalSegments());
        var middle = new AnchorSegment("b", 0, 2, hash("中段"));
        var last = new AnchorSegment("c", 0, 1, hash("末"));
        var multiple = new Anchor(1, "a", 1, 3, hash("🌱"), List.of(middle, last));
        assertEquals(multiple, json.readValue(json.writeValueAsString(multiple), Anchor.class));
        assertTrue(ArticleAnchors.matches(multiple, canonical));
        String changed = canonical.replace("中段", "新句");
        assertFalse(ArticleAnchors.matches(multiple, changed));
        assertEquals(List.of(0, 2), ArticleAnchors.validSegments(multiple, ArticleAnchors.document(changed)));
        assertFalse(ArticleAnchors.matches(new Anchor(1, "a", 1, 2, hash("🌱"), List.of(middle)), canonical));
        assertThrows(IllegalArgumentException.class, () -> new Anchor(1, "b", 0, 2, hash("中段"), List.of(middle)));
    }

    private static String hash(String text) {
        return ArticleAnchors.digest(text.getBytes(StandardCharsets.UTF_8));
    }
}
