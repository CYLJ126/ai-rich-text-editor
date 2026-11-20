package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Anchor;
import com.arte.article.contract.ArticleCollaboration.AnchorSegment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * 从固定正文定位节点和选区，供批注和编辑使用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleAnchors {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ArticleAnchors() {
    }

    public static boolean matches(Anchor anchor, String canonical) {
        return validSegments(anchor, JSON.readTree(canonical)).size() == anchor.additionalSegments().size() + 1;
    }

    public static List<Integer> validSegments(Anchor anchor, JsonNode document) {
        Map<String, Integer> indices = new HashMap<>();
        List<AnchorSegment> segments = anchor.segments();
        for (int i = 0; i < segments.size(); i++) indices.put(segments.get(i).nodeId(), i);
        var valid = new ArrayList<Integer>();
        findSegments(document, indices, segments, valid);
        return valid.stream().sorted().toList();
    }

    public static JsonNode document(String canonical) {
        return JSON.readTree(canonical);
    }

    public static boolean hasNode(String canonical, String nodeId) {
        return find(JSON.readTree(canonical), nodeId) != null;
    }

    private static void findSegments(JsonNode node, Map<String, Integer> indices, List<AnchorSegment> segments,
                                     List<Integer> valid) {
        Integer index = indices.get(node.path("attrs").path("nodeId").asString(null));
        if (index != null) {
            AnchorSegment segment = segments.get(index);
            var value = new StringBuilder();
            text(node, value);
            String selected = slice(value, segment.start(), segment.end());
            if (selected != null && digest(selected.getBytes(StandardCharsets.UTF_8)).equals(segment.selectedTextDigest())) {
                valid.add(index);
            }
        }
        for (JsonNode child : node.path("content")) findSegments(child, indices, segments, valid);
    }

    static String rangeText(String canonical, String nodeId, int start, int end) {
        return slice(nodeText(canonical, nodeId), start, end);
    }

    private static String slice(CharSequence text, int start, int end) {
        if (text == null || start < 0 || end <= start || end > text.length() || !boundary(text, start) || !boundary(text, end)) {
            return null;
        }
        return text.subSequence(start, end).toString();
    }

    static String nodeText(String canonical, String nodeId) {
        JsonNode node = find(JSON.readTree(canonical), nodeId);
        if (node == null) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        text(node, text);
        return text.toString();
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static JsonNode find(JsonNode node, String id) {
        if (id.equals(node.path("attrs").path("nodeId").asString(null))) {
            return node;
        }
        for (JsonNode child : node.path("content")) {
            JsonNode found = find(child, id);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static void text(JsonNode node, StringBuilder value) {
        String type = node.path("type").asString("");
        if (type.equals("text")) {
            value.append(node.path("text").asString());
        } else if (type.equals("hardBreak")) {
            value.append('\n');
        } else {
            for (JsonNode child : node.path("content")) {
                text(child, value);
            }
        }
    }

    private static boolean boundary(CharSequence text, int offset) {
        return offset == 0 || offset == text.length()
                || !(Character.isHighSurrogate(text.charAt(offset - 1)) && Character.isLowSurrogate(text.charAt(offset)));
    }
}
