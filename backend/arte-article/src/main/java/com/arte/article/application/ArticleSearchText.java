package com.arte.article.application;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Locale;

/**
 * 提取检索文本并将命中映射回正文节点。
 */
final class ArticleSearchText {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ArticleSearchText() {
    }

    /**
     * 检索命中在正文中的位置和片段。
     *
     * @param excerpt 命中位置附近的正文片段
     * @param nodeId  正文中稳定的节点标识
     */
    record Location(String excerpt, String nodeId) {
    }

    static Location find(String canonical, String keyword) {
        return find(JSON.readTree(canonical), keyword.toLowerCase(Locale.ROOT));
    }

    private static Location find(JsonNode node, String keyword) {
        String id = node.path("attrs").path("nodeId").asString(null);
        StringBuilder inline = new StringBuilder();
        for (JsonNode child : node.path("content")) {
            String kind = child.path("type").asString("");
            if (kind.equals("text")) {
                inline.append(child.path("text").asString(""));
            } else if (kind.equals("hardBreak")) {
                inline.append('\n');
            } else {
                Location nested = find(child, keyword);
                if (nested != null) {
                    return nested;
                }
            }
        }
        int offset = offset(inline.toString(), keyword);
        return offset >= 0 ? new Location(excerpt(inline.toString(), offset), id) : null;
    }

    static int offset(String text, String keyword) {
        return text == null ? -1 : text.toLowerCase(Locale.ROOT).indexOf(keyword.toLowerCase(Locale.ROOT));
    }

    static String excerpt(String text, int offset) {
        if (text == null || text.isBlank()) {
            return null;
        }
        int start = Math.max(0, Math.min(text.length() - 1, offset) - 35);
        if (start > 0 && Character.isLowSurrogate(text.charAt(start))) {
            start--;
        }
        int end = Math.min(text.length(), start + 150);
        if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) {
            end++;
        }
        return (start == 0 ? "" : "…") + text.substring(start, end).strip() + (end == text.length() ? "" : "…");
    }
}
