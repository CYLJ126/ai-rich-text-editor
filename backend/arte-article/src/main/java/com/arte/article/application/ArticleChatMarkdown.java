package com.arte.article.application;

import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 文章聊天的版本化 Markdown 表示。原有导出及历史引用继续使用各自的编码。 */
final class ArticleChatMarkdown {
    static final String PREFIX = "@md1:";
    static final String SUMMARY = PREFIX + "summary";
    static final String OVERVIEW = PREFIX + "overview";

    private ArticleChatMarkdown() {
    }

    static String render(String canonical, String reference, String summary) {
        String[] range = reference.substring(PREFIX.length()).split(":", -1);
        if (range.length == 1) {
            return switch (range[0]) {
                case "whole" -> block(ArticleAnchors.document(canonical));
                case "summary" -> summary == null ? "" : ArticlePortableDocument.escape(summary);
                case "overview" -> overview(ArticleAnchors.document(canonical), summary);
                default -> throw unavailable();
            };
        }
        if (range.length == 2 && range[0].equals("chapter")) {
            String section = ArticleSections.canonical(canonical, range[1]);
            if (section == null) throw unavailable();
            return block(ArticleAnchors.document(section));
        }
        if (range.length == 3 && (range[0].equals("evidence") || range[0].equals("trial-evidence"))) {
            return renderEvidence(canonical, List.of(reference)).getFirst();
        }
        if (range.length == 3 && range[0].equals("review-blocks")) {
            var blocks = children(ArticleAnchors.document(canonical));
            int from = Integer.parseInt(range[1]);
            int to = Integer.parseInt(range[2]);
            if (from < 0 || from >= to || to > blocks.size()) throw unavailable();
            return renderBlocks(blocks.subList(from, to));
        }
        if (range.length == 4 && range[0].equals("review-text")) {
            var blocks = children(ArticleAnchors.document(canonical));
            int index = Integer.parseInt(range[1]);
            if (index < 0 || index >= blocks.size()) throw unavailable();
            return reviewText(blocks.get(index), Integer.parseInt(range[2]), Integer.parseInt(range[3]));
        }
        if (range.length == 5 && range[0].equals("span")) {
            return ArticleChatSpan.render(ArticleAnchors.document(canonical), range[1], Integer.parseInt(range[2]),
                    range[3], Integer.parseInt(range[4]), ArticleChatMarkdown::block, ArticleChatMarkdown::slice);
        }
        if (range.length != 4) throw unavailable();
        JsonNode document = ArticleAnchors.document(canonical);
        var blocks = new ArrayList<JsonNode>();
        collectTextBlocks(document, blocks);
        int index = 0;
        while (index < blocks.size() && !range[1].equals(blocks.get(index).path("attrs").path("nodeId").asString())) {
            index++;
        }
        if (index == blocks.size()) throw unavailable();
        JsonNode anchor = blocks.get(index);
        String text = ArticleAnchors.nodeText(canonical, range[1]);
        int first = Integer.parseInt(range[2]);
        int second = Integer.parseInt(range[3]);
        requireBoundary(text, first);
        if (range[0].equals("range")) {
            requireBoundary(text, second);
            if (first >= second) throw unavailable();
            return slice(anchor, first, second);
        }
        if ((!range[0].equals("before") && !range[0].equals("after")) || second < 1 || second > 20) throw unavailable();
        boolean before = range[0].equals("before");
        String adjacent = before ? slice(anchor, 0, first) : slice(anchor, first, text.length());
        List<String> result = new ArrayList<>();
        if (!adjacent.isBlank()) result.add(adjacent);
        int direction = before ? -1 : 1;
        for (int next = index + direction; next >= 0 && next < blocks.size() && result.size() < second; next += direction) {
            String part = block(blocks.get(next));
            if (!part.isBlank()) result.add(part);
        }
        return String.join("\n\n", before ? result.reversed() : result);
    }

    private static String overview(JsonNode document, String summary) {
        List<String> headings = new ArrayList<>();
        List<String> samples = new ArrayList<>();
        for (JsonNode node : document.path("content")) {
            String kind = type(node);
            if (kind.equals("heading") && headings.size() < 80) headings.add(block(node));
            if (kind.equals("paragraph") && samples.size() < 3) {
                String rendered = block(node);
                if (!rendered.isBlank() && rendered.length() <= 1_200) samples.add(rendered);
            }
        }
        List<String> parts = new ArrayList<>();
        if (!headings.isEmpty()) parts.add("目录\n" + String.join("\n", headings));
        if (summary != null && !summary.isBlank()) parts.add("已保存摘要\n" + ArticlePortableDocument.escape(summary));
        if (!samples.isEmpty()) parts.add("正文摘录\n" + String.join("\n\n", samples));
        return String.join("\n\n", parts);
    }

    static List<String> renderEvidence(String canonical, List<String> references) {
        Map<String, Integer> positions = new HashMap<>();
        List<JsonNode> nodes = new ArrayList<>();
        Map<Integer, String> rendered = new HashMap<>();
        for (JsonNode node : ArticleAnchors.document(canonical).path("content")) {
            String id = node.path("attrs").path("nodeId").asString();
            if (!id.isEmpty()) positions.put(id, nodes.size());
            nodes.add(node);
        }
        return references.stream().map(reference -> {
            String[] range = reference.substring(PREFIX.length()).split(":", -1);
            if (range.length != 3) throw unavailable();
            Integer start = positions.get(range[1]);
            Integer end = positions.get(range[2]);
            if (start == null || end == null || start > end) throw unavailable();
            List<String> blocks = new ArrayList<>();
            for (int i = start; i <= end; i++) blocks.add(rendered.computeIfAbsent(i, index -> block(nodes.get(index))));
            String text = String.join("\n\n", blocks);
            if (text.isBlank()) throw unavailable();
            return text;
        }).toList();
    }

    private static void requireBoundary(String text, int offset) {
        if (offset < 0 || offset > text.length()
                || offset > 0 && offset < text.length() && Character.isSurrogatePair(text.charAt(offset - 1), text.charAt(offset))) {
            throw unavailable();
        }
    }

    private static void collectTextBlocks(JsonNode node, List<JsonNode> result) {
        if (type(node).equals("paragraph") || type(node).equals("heading")) {
            result.add(node);
        } else {
            for (JsonNode child : node.path("content")) collectTextBlocks(child, result);
        }
    }

    private static String slice(JsonNode node, int from, int to) {
        if (from == to) return "";
        StringBuilder result = new StringBuilder(headingPrefix(node));
        int offset = 0;
        for (JsonNode child : node.path("content")) {
            switch (type(child)) {
                case "text" -> {
                    String value = child.path("text").asString();
                    int end = offset + value.length();
                    if (from < end && to > offset) {
                        result.append(marked(child, value.substring(Math.max(from, offset) - offset, Math.min(to, end) - offset)));
                    }
                    offset = end;
                }
                case "hardBreak" -> {
                    if (from <= offset && offset < to) result.append("  \n");
                    offset++;
                }
                case "inlineMath" -> {
                    if (from <= offset && offset < to) result.append(block(child));
                }
                default -> throw unavailable();
            }
        }
        return result.toString().stripTrailing();
    }

    static String renderBlocks(List<JsonNode> blocks) {
        return String.join("\n\n", blocks.stream().map(ArticleChatMarkdown::block).toList());
    }

    static String reviewTextSource(JsonNode node) {
        if (type(node).equals("codeBlock") || type(node).equals("mermaid")) return joinedRaw(node);
        if (!type(node).equals("paragraph") && !type(node).equals("heading")) return "";
        if (children(node).stream().anyMatch(child -> !type(child).equals("text") && !type(child).equals("hardBreak"))) return "";
        StringBuilder text = new StringBuilder();
        for (JsonNode child : node.path("content")) {
            text.append(type(child).equals("hardBreak") ? "\n" : child.path("text").asString());
        }
        return text.toString();
    }

    static String reviewText(JsonNode node, int from, int to) {
        String text = reviewTextSource(node);
        requireBoundary(text, from);
        requireBoundary(text, to);
        if (from >= to) throw unavailable();
        if (type(node).equals("codeBlock") || type(node).equals("mermaid")) {
            return fence(text.substring(from, to), type(node).equals("mermaid") ? "mermaid" : node.path("attrs").path("language").asString(""));
        }
        return slice(node, from, to);
    }

    private static String block(JsonNode node) {
        JsonNode attrs = node.path("attrs");
        return switch (type(node)) {
            case "doc", "listItem", "taskItem", "tableHeader", "tableCell", "detailsContent" -> joined(node, "\n\n");
            case "text" -> marked(node, node.path("text").asString());
            case "paragraph", "detailsSummary" -> joined(node, "");
            case "heading" -> headingPrefix(node) + joined(node, "");
            case "hardBreak" -> "  \n";
            case "horizontalRule" -> "---";
            case "bulletList", "orderedList", "taskList" -> list(node);
            case "table" -> table(node);
            case "blockquote" -> "> " + joined(node, "\n\n").replace("\n", "\n> ");
            case "details" -> joined(node, "\n\n");
            case "codeBlock", "mermaid" -> fence(joinedRaw(node), type(node).equals("mermaid") ? "mermaid" : attrs.path("language").asString(""));
            case "blockMath" -> "$$\n" + attrs.path("latex").asString() + "\n$$";
            case "inlineMath" -> "$" + attrs.path("latex").asString() + "$";
            case "image", "audio", "video", "youtube" -> "[媒体：" + escape(attrs.path("alt").asString(attrs.path("title").asString(type(node)))) + "]";
            case "fileAttachment" -> "[附件：" + escape(attrs.path("name").asString("附件")) + "]";
            case "canvasBlock", "nestedReactContentNode" -> "[嵌入内容：" + escape(attrs.path("title").asString("画布")) + "]";
            default -> throw unavailable();
        };
    }

    private static String headingPrefix(JsonNode node) {
        return type(node).equals("heading") ? "#".repeat(node.path("attrs").path("level").asInt(1)) + " " : "";
    }

    private static String list(JsonNode node) {
        int number = node.path("attrs").path("start").asInt(1);
        List<String> items = new ArrayList<>();
        for (JsonNode item : node.path("content")) {
            String prefix = switch (type(node)) {
                case "orderedList" -> number++ + ". ";
                case "taskList" -> item.path("attrs").path("checked").asBoolean() ? "- [x] " : "- [ ] ";
                default -> "- ";
            };
            String indent = " ".repeat(type(node).equals("taskList") ? 2 : prefix.length());
            items.add(prefix + block(item).replaceAll("\n(?=[^\n])", "\n" + indent));
        }
        return String.join("\n", items);
    }

    private static String table(JsonNode node) {
        List<JsonNode> rows = children(node);
        int width = rows.isEmpty() ? 0 : rows.getFirst().path("content").size();
        boolean rectangular = width > 0 && rows.stream().allMatch(row -> row.path("content").size() == width
                && children(row).stream().allMatch(cell -> span(cell, "rowspan") == 1 && span(cell, "colspan") == 1));
        if (rectangular) {
            var lines = new ArrayList<String>();
            boolean header = children(rows.getFirst()).stream().allMatch(cell -> type(cell).equals("tableHeader"));
            if (!header) lines.add("|" + " |".repeat(width));
            for (JsonNode row : rows) {
                if (lines.size() == 1) lines.add("|" + " --- |".repeat(width));
                lines.add("| " + String.join(" | ", children(row).stream().map(ArticleChatMarkdown::block)
                        .map(value -> value.replace("\n", "<br>")).toList()) + " |");
            }
            if (lines.size() == 1) lines.add("|" + " --- |".repeat(width));
            return String.join("\n", lines);
        }
        Set<Long> occupied = new HashSet<>();
        List<String> lines = new ArrayList<>();
        for (int row = 0; row < rows.size(); row++) {
            int column = 0;
            for (JsonNode cell : rows.get(row).path("content")) {
                while (occupied.contains(coordinate(row, column))) column++;
                int height = span(cell, "rowspan");
                int across = span(cell, "colspan");
                for (int offset = 1; offset < height; offset++) {
                    for (int index = column; index < column + across; index++) occupied.add(coordinate(row + offset, index));
                }
                lines.add("- 行 " + (row + 1) + "，列 " + (column + 1) + "（跨 " + height + " 行、" + across + " 列"
                        + (type(cell).equals("tableHeader") ? "、表头" : "") + "）：" + block(cell).replace("\n", "\n  "));
                column += across;
            }
        }
        return String.join("\n", lines);
    }

    private static long coordinate(int row, int column) {
        return ((long) row << 32) | column;
    }

    private static int span(JsonNode node, String name) {
        return node.path("attrs").path(name).asInt(1);
    }

    private static String joined(JsonNode node, String delimiter) {
        return String.join(delimiter, children(node).stream().map(ArticleChatMarkdown::block).toList());
    }

    private static String joinedRaw(JsonNode node) {
        return String.join("", children(node).stream().map(child -> child.path("text").asString("")).toList());
    }

    private static List<JsonNode> children(JsonNode node) {
        List<JsonNode> children = new ArrayList<>();
        node.path("content").forEach(children::add);
        return children;
    }

    private static String type(JsonNode node) {
        return node.path("type").asString();
    }

    private static String escape(String text) {
        return ArticlePortableDocument.escape(text).replace("`", "\\`").replace("|", "\\|").replace("#", "\\#");
    }

    private static String marked(JsonNode node, String raw) {
        String text = escape(raw);
        for (JsonNode mark : node.path("marks")) {
            text = switch (type(mark)) {
                case "bold" -> "**" + text + "**";
                case "italic" -> "*" + text + "*";
                case "strike" -> "~~" + text + "~~";
                case "code" -> delimit(raw, 1) + " " + raw + " " + delimit(raw, 1);
                case "link" -> "[" + text + "](<" + mark.path("attrs").path("href").asString().replace(">", "%3E") + ">)";
                case "subscript" -> "<sub>" + text + "</sub>";
                case "superscript" -> "<sup>" + text + "</sup>";
                case "underline" -> "<u>" + text + "</u>";
                case "highlight" -> "<mark>" + text + "</mark>";
                default -> text;
            };
        }
        return text;
    }

    private static String fence(String text, String language) {
        String fence = delimit(text, 3);
        String syntax = language.matches("[A-Za-z0-9_+-]{1,40}") ? language : "";
        return fence + syntax + "\n" + text + "\n" + fence;
    }

    private static String delimit(String text, int minimum) {
        String delimiter = "`".repeat(minimum);
        while (text.contains(delimiter)) delimiter += "`";
        return delimiter;
    }

    private static AccessDeniedException unavailable() {
        return new AccessDeniedException("Article material range unavailable");
    }
}
