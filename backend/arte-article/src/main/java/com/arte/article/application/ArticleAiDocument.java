package com.arte.article.application;

import com.arte.article.contract.ArticleAi.Range;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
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

    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final Pattern JSON_FENCE = Pattern.compile("\\A```json\\h*\\R(.*)\\R```\\z",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern FINAL_BODY = Pattern.compile(
            "(?m)^\\h*(?:#{1,6}\\h+)?(?:\\*\\*)?(?:新增内容如下|续写内容如下|续写正文|改写内容如下|改写后的正文)"
                    + "(?:\\*\\*)?\\h*[:：](?:\\*\\*)?\\h*$");
    private static final Pattern QUOTE_PREFIX = Pattern.compile("(?m)^\\h*>\\h?");
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})[ \t]+(\\S.*)$");
    private static final Pattern BULLET = Pattern.compile("^[-*+][ \t]+(\\S.*)$");

    private ArticleAiDocument() {
    }

    /**
     * 提取模型额外包装的正文，兼容模型复述整条资料记录的情况。
     */
    static String modelText(String output) {
        String candidate = output.strip();
        Matcher fence = JSON_FENCE.matcher(candidate);
        if (fence.matches()) {
            candidate = fence.group(1).strip();
        }
        if (!candidate.startsWith("{") || !candidate.endsWith("}")) {
            return output;
        }
        try {
            JsonNode wrapper = JSON.readTree(candidate);
            JsonNode text = wrapper.path("text");
            if (text.isString() && (wrapper.size() == 1 || wrapper.size() == 3
                    && wrapper.path("citationId").isString()
                    && Set.of("TARGET", "USER_SELECTED").contains(wrapper.path("role").asString()))) {
                return text.asString();
            }
        } catch (JacksonException ignored) {
            // 保留不符合这两种包装的原始文本。
        }
        return output;
    }

    /**
     * 只在模型明确标出成稿时剔除前面的写作说明。
     */
    static String finalWritingText(String output) {
        String normalized = normalize(output);
        Matcher label = FINAL_BODY.matcher(normalized);
        if (!label.find()) {
            return output;
        }
        String body = normalized.substring(label.end()).strip();
        if (body.lines().filter(line -> !line.isBlank()).allMatch(line -> QUOTE_PREFIX.matcher(line).lookingAt())) {
            return QUOTE_PREFIX.matcher(body).replaceAll("").strip();
        }
        return body;
    }

    static DocumentInput append(String canonical, String fragment) {
        return appendWithNodeIds(canonical, fragment, ArticleAiDocument::nodeId);
    }

    static DocumentInput appendWithNodeIds(String canonical, String fragment, Supplier<String> ids) {
        ObjectNode document = (ObjectNode) JSON.readTree(canonical);
        ArrayNode blocks = (ArrayNode) document.path("content");
        addBlocks(blocks, fragment, ids);
        return input(document);
    }

    static DocumentInput fresh(String fragment) {
        ObjectNode document = JSON.createObjectNode().put("type", "doc");
        addBlocks(document.putArray("content"), fragment, ArticleAiDocument::nodeId);
        return input(document);
    }

    static DocumentInput plain(String fragment) {
        ObjectNode document = JSON.createObjectNode().put("type", "doc");
        appendInline(block(document.putArray("content"), "paragraph", ArticleAiDocument::nodeId).putArray("content"), fragment);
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
        String selected = ArticleAnchors.rangeText(canonical, range.nodeId(), range.from(), range.to());
        if (node == null || selected == null) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        if (insert && !selected.endsWith("\n") && !normalize(fragment).startsWith("\n")) {
            fragment = "\n" + fragment;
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

    private static void addBlocks(ArrayNode blocks, String fragment, Supplier<String> ids) {
        StringBuilder plain = new StringBuilder();
        ArrayNode list = null;
        for (String line : normalize(fragment).split("\n", -1)) {
            Matcher heading = HEADING.matcher(line);
            Matcher bullet = BULLET.matcher(line);
            if (heading.matches()) {
                flushParagraph(blocks, plain, ids);
                list = null;
                ObjectNode block = block(blocks, "heading", ids);
                ((ObjectNode) block.path("attrs")).put("level", heading.group(1).length());
                appendInline(block.putArray("content"), heading.group(2));
            } else if (bullet.matches()) {
                flushParagraph(blocks, plain, ids);
                if (list == null) {
                    list = block(blocks, "bulletList", ids).putArray("content");
                }
                ArrayNode item = block(list, "listItem", ids).putArray("content");
                appendInline(block(item, "paragraph", ids).putArray("content"), bullet.group(1));
            } else {
                list = null;
                if (line.isBlank()) {
                    flushParagraph(blocks, plain, ids);
                } else {
                    if (!plain.isEmpty()) {
                        plain.append('\n');
                    }
                    plain.append(line);
                }
            }
        }
        flushParagraph(blocks, plain, ids);
    }

    private static ObjectNode block(ArrayNode parent, String type, Supplier<String> ids) {
        ObjectNode block = parent.addObject().put("type", type);
        block.putObject("attrs").put("nodeId", ids.get());
        return block;
    }

    private static void flushParagraph(ArrayNode blocks, StringBuilder plain, Supplier<String> ids) {
        if (!plain.isEmpty()) {
            appendInline(block(blocks, "paragraph", ids).putArray("content"), plain.toString());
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

    private static String nodeId() {
        return UUID.randomUUID().toString();
    }

    private static DocumentInput input(ObjectNode value) {
        return new DocumentInput(SCHEMA_VERSION, JSON.writeValueAsString(value));
    }
}
