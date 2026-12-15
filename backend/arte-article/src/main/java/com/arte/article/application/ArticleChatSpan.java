package com.arte.article.application;

import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** 固定跨节点选区的两个文本端点及中间完整块。 */
final class ArticleChatSpan {
    private ArticleChatSpan() {
    }

    @FunctionalInterface
    interface Slice {
        String render(JsonNode node, int from, int to);
    }

    static String render(JsonNode document, String firstId, int firstOffset, String lastId, int lastOffset,
                         Function<JsonNode, String> render, Slice slice) {
        List<String> blocks = new ArrayList<>();
        boolean started = false;
        for (JsonNode node : document.path("content")) {
            String id = node.path("attrs").path("nodeId").asString();
            if (!started) {
                if (!id.equals(firstId)) continue;
                int length = text(node).length();
                requireBoundary(node, firstOffset);
                if (firstId.equals(lastId)) {
                    requireBoundary(node, lastOffset);
                    if (lastOffset <= firstOffset) throw unavailable();
                    return slice.render(node, firstOffset, lastOffset);
                }
                started = true;
                if (length > firstOffset) blocks.add(slice.render(node, firstOffset, length));
            } else if (id.equals(lastId)) {
                requireBoundary(node, lastOffset);
                if (lastOffset > 0) blocks.add(slice.render(node, 0, lastOffset));
                var selected = String.join("\n\n", blocks);
                if (selected.isBlank()) throw unavailable();
                return selected;
            } else {
                String whole = render.apply(node);
                if (!whole.isBlank()) blocks.add(whole);
            }
        }
        throw unavailable();
    }

    private static String text(JsonNode node) {
        String type = node.path("type").asString();
        if (!type.equals("paragraph") && !type.equals("heading")) throw unavailable();
        StringBuilder text = new StringBuilder();
        for (JsonNode child : node.path("content")) {
            switch (child.path("type").asString()) {
                case "text" -> text.append(child.path("text").asString());
                case "hardBreak" -> text.append('\n');
                default -> throw unavailable();
            }
        }
        return text.toString();
    }

    private static void requireBoundary(JsonNode node, int offset) {
        String text = text(node);
        if (offset < 0 || offset > text.length()
                || offset > 0 && offset < text.length() && Character.isSurrogatePair(text.charAt(offset - 1), text.charAt(offset))) {
            throw unavailable();
        }
    }

    private static AccessDeniedException unavailable() {
        return new AccessDeniedException("Article span unavailable");
    }
}
