package com.arte.article.application;

import com.arte.article.contract.ArticleAi.Range;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
import static com.arte.article.contract.ArticleErrorCode.STALE_ANCHOR;

/**
 * 将用户确认的文本转换成白名单节点或在固定文本块中精确修改。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
final class ArticleAiDocument {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})[ \t]+(\\S.*)$");
    private static final Pattern BULLET = Pattern.compile("^[-*+][ \t]+(\\S.*)$");

    private ArticleAiDocument() {
    }

    static DocumentInput append(String canonical, String fragment) {
        ObjectNode document = (ObjectNode) JSON.readTree(canonical);
        ArrayNode blocks = (ArrayNode) document.path("content");
        addBlocks(blocks, fragment);
        return input(document);
    }

    static DocumentInput fresh(String fragment) {
        ObjectNode document = JSON.createObjectNode().put("type", "doc");
        addBlocks(document.putArray("content"), fragment);
        return input(document);
    }

    static DocumentInput plain(String fragment) {
        ObjectNode document = JSON.createObjectNode().put("type", "doc");
        appendInline(block(document.putArray("content"), "paragraph").putArray("content"), fragment);
        return input(document);
    }

    static boolean supportsRange(String canonical, String nodeId) {
        ObjectNode node = textBlock(JSON.readTree(canonical), nodeId);
        if (node == null) {
            return false;
        }
        for (JsonNode child : node.path("content")) {
            if (!Set.of("text", "hardBreak").contains(child.path("type").asString())) {
                return false;
            }
        }
        return true;
    }

    static DocumentInput replace(String canonical, Range range, boolean insert, String fragment) {
        ObjectNode document = (ObjectNode) JSON.readTree(canonical);
        ObjectNode node = textBlock(document, range.nodeId());
        if (node == null || ArticleAnchors.rangeText(canonical, range.nodeId(), range.from(), range.to()) == null) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        int from = insert ? range.to() : range.from();
        int to = range.to();
        ArrayNode output = JSON.createArrayNode();
        int offset = 0;
        boolean inserted = false;
        for (JsonNode child : node.path("content")) {
            String kind = child.path("type").asString();
            if (!"text".equals(kind) && !"hardBreak".equals(kind)) {
                throw new ArticleFailure(STALE_ANCHOR);
            }
            String text = "hardBreak".equals(kind) ? "\n" : child.path("text").asString();
            int end = offset + text.length();
            if (end <= from) {
                output.add(child);
            } else {
                if (offset < from) {
                    addPart(output, (ObjectNode) child, text.substring(0, from - offset));
                }
                if (!inserted) {
                    appendInline(output, fragment);
                    inserted = true;
                }
                if (end > to) {
                    if (offset >= to) {
                        output.add(child);
                    } else {
                        addPart(output, (ObjectNode) child, text.substring(to - offset));
                    }
                }
            }
            offset = end;
        }
        if (!inserted) {
            appendInline(output, fragment);
        }
        node.set("content", output);
        return input(document);
    }

    private static ObjectNode textBlock(JsonNode parent, String nodeId) {
        if (nodeId.equals(parent.path("attrs").path("nodeId").asString(null))
                && Set.of("paragraph", "heading").contains(parent.path("type").asString())) {
            return (ObjectNode) parent;
        }
        for (JsonNode child : parent.path("content")) {
            ObjectNode node = textBlock(child, nodeId);
            if (node != null) {
                return node;
            }
        }
        return null;
    }

    private static void addPart(ArrayNode output, ObjectNode original, String value) {
        output.add(original.deepCopy().put("text", value));
    }

    private static void addBlocks(ArrayNode blocks, String fragment) {
        StringBuilder plain = new StringBuilder();
        ArrayNode list = null;
        for (String line : normalize(fragment).split("\n", -1)) {
            Matcher heading = HEADING.matcher(line);
            Matcher bullet = BULLET.matcher(line);
            if (heading.matches()) {
                flushParagraph(blocks, plain);
                list = null;
                ObjectNode block = block(blocks, "heading");
                ((ObjectNode) block.path("attrs")).put("level", heading.group(1).length());
                appendInline(block.putArray("content"), heading.group(2));
            } else if (bullet.matches()) {
                flushParagraph(blocks, plain);
                if (list == null) {
                    list = block(blocks, "bulletList").putArray("content");
                }
                ArrayNode item = block(list, "listItem").putArray("content");
                appendInline(block(item, "paragraph").putArray("content"), bullet.group(1));
            } else {
                list = null;
                if (line.isBlank()) {
                    flushParagraph(blocks, plain);
                } else {
                    if (!plain.isEmpty()) {
                        plain.append('\n');
                    }
                    plain.append(line);
                }
            }
        }
        flushParagraph(blocks, plain);
    }

    private static ObjectNode block(ArrayNode parent, String type) {
        ObjectNode block = parent.addObject().put("type", type);
        block.putObject("attrs").put("nodeId", UUID.randomUUID().toString());
        return block;
    }

    private static void flushParagraph(ArrayNode blocks, StringBuilder plain) {
        if (!plain.isEmpty()) {
            appendInline(block(blocks, "paragraph").putArray("content"), plain.toString());
            plain.setLength(0);
        }
    }

    private static void appendInline(ArrayNode content, String fragment) {
        String[] lines = normalize(fragment).split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                content.addObject().put("type", "hardBreak");
            }
            if (!lines[i].isEmpty()) {
                content.addObject().put("type", "text").put("text", lines[i]);
            }
        }
    }

    static String normalize(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static DocumentInput input(ObjectNode value) {
        return new DocumentInput(SCHEMA_VERSION, JSON.writeValueAsString(value));
    }
}
