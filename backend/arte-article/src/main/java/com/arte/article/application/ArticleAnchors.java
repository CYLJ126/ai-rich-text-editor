package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Anchor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 从固定正文定位节点和选区，供批注和编辑使用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
final class ArticleAnchors {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ArticleAnchors() {
    }

    static boolean matches(Anchor anchor, String canonical) {
        String selected = rangeText(canonical, anchor.nodeId(), anchor.start(), anchor.end());
        return selected != null && digest(selected.getBytes(StandardCharsets.UTF_8)).equals(anchor.selectedTextDigest());
    }

    static String rangeText(String canonical, String nodeId, int start, int end) {
        String text = nodeText(canonical, nodeId);
        if (text == null || start < 0 || end <= start || end > text.length() || !boundary(text, start) || !boundary(text, end)) {
            return null;
        }
        return text.substring(start, end);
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
