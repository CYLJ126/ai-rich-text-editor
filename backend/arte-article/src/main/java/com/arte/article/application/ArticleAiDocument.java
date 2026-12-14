package com.arte.article.application;

import com.arte.article.contract.ArticleAi.Insertion;
import com.arte.article.contract.ArticleAi.Range;
import com.arte.article.contract.ArticleAi.TranslationPlacement;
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

import java.util.ArrayList;
import java.util.List;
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

    static String outlineText(com.arte.ai.api.entry.PreparedActionService.WritingOutline outline) {
        var text = new StringBuilder();
        for (var section : outline.sections()) {
            if (!text.isEmpty()) text.append('\n').append('\n');
            text.append("## ").append(section.title());
            for (String point : section.points()) text.append('\n').append("- ").append(point);
        }
        return text.toString();
    }

    static DocumentInput insertOutline(String canonical, com.arte.article.contract.ArticleAi.Selection selection, String fragment) {
        ObjectNode document = (ObjectNode) JSON.readTree(canonical);
        ArrayNode blocks = (ArrayNode) document.path("content");
        int position = switch (selection.material()) {
            case RANGE -> {
                int index = 0;
                String nodeId = selection.range().nodeId();
                while (index < blocks.size() && !containsNode(blocks.get(index), nodeId)) index++;
                if (index == blocks.size()) throw new ArticleFailure(STALE_ANCHOR);
                yield index + 1;
            }
            case CHAPTER -> ArticleSections.end(blocks, selection.headingId());
            case FULL -> blocks.size();
            default -> throw new ArticleFailure(STALE_ANCHOR);
        };
        if (position < 0) throw new ArticleFailure(STALE_ANCHOR);
        var outline = JSON.createArrayNode();
        addBlocks(outline, fragment, ArticleAiDocument::nodeId);
        for (var block : outline) blocks.insert(position++, block);
        return input(document);
    }

    private static boolean containsNode(JsonNode node, String id) {
        if (id.equals(node.path("attrs").path("nodeId").asString(null))) return true;
        for (var child : node.path("content")) {
            if (containsNode(child, id)) return true;
        }
        return false;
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

    record Adjacent(Range before, Range after) {
    }

    static Adjacent adjacentRanges(String canonical, String nodeId) {
        var ranges = new ArrayList<Range>();
        collectTextRanges(JSON.readTree(canonical), ranges, nodeId);
        for (int i = 0; i < ranges.size(); i++) {
            var current = ranges.get(i);
            if (current == null || current.nodeId().equals(nodeId)) {
                return new Adjacent(i > 0 ? ranges.get(i - 1) : null,
                        i + 1 < ranges.size() ? ranges.get(i + 1) : null);
            }
        }
        return new Adjacent(null, null);
    }

    private static void collectTextRanges(JsonNode node, List<Range> ranges, String anchor) {
        var children = node.path("content");
        String id = node.path("attrs").path("nodeId").asString(null);
        if (id != null && Set.of("paragraph", "heading").contains(node.path("type").asString())) {
            var text = new StringBuilder();
            for (var child : children) {
                switch (child.path("type").asString()) {
                    case "text" -> text.append(child.path("text").asString());
                    case "hardBreak" -> text.append('\n');
                    default -> {
                        return;
                    }
                }
            }
            if (!text.toString().isBlank()) ranges.add(new Range(id, 0, text.length()));
            else if (id.equals(anchor)) ranges.add(null);
        } else {
            for (var child : children) collectTextRanges(child, ranges, anchor);
        }
    }

    static String insertionMaterial(String canonical, Insertion anchor, boolean inline) {
        String text = ArticleAnchors.nodeText(canonical, anchor.nodeId());
        int at = anchor.offset();
        if (text == null || !supportsRange(canonical, anchor.nodeId()) || at > text.length()
                || at > 0 && at < text.length() && Character.isLowSurrogate(text.charAt(at))
                || inline && (at != text.length() || text.isBlank())) throw new ArticleFailure(STALE_ANCHOR);
        JsonNode doc = JSON.readTree(canonical);
        ObjectNode node = textBlock(doc, anchor.nodeId());
        if (node == null || !"paragraph".equals(node.path("type").asString())) throw new ArticleFailure(STALE_ANCHOR);
        if (!inline) {
            boolean topLevel = doc.path("content").values().stream()
                    .anyMatch(block -> anchor.nodeId().equals(block.path("attrs").path("nodeId").asString()));
            if (!topLevel || at != 0 && at != text.length()) throw new ArticleFailure(STALE_ANCHOR);
            return "请在文章指定位置生成正文。";
        }
        int start = Math.max(0, at - 1200);
        if (Character.isLowSurrogate(text.charAt(start))) start++;
        return text.substring(start, at);
    }

    static boolean validInlineCompletion(String text) {
        return text != null && !text.isBlank() && text.codePointCount(0, text.length()) <= 160 && !text.contains("\n") && !text.contains("\r");
    }

    static DocumentInput insertAtCursor(String canonical, Insertion anchor, boolean inline, String fragment) {
        insertionMaterial(canonical, anchor, inline);
        ObjectNode document = (ObjectNode) JSON.readTree(canonical);
        if (inline) {
            if (!validInlineCompletion(fragment))
                throw new ArticleFailure(com.arte.article.contract.ArticleErrorCode.INVALID_DOCUMENT);
            ObjectNode paragraph = textBlock(document, anchor.nodeId());
            appendInline((ArrayNode) paragraph.path("content"), fragment);
            return input(document);
        }
        ArrayNode blocks = (ArrayNode) document.path("content");
        for (int i = 0; i < blocks.size(); i++) {
            JsonNode node = blocks.get(i);
            if (!anchor.nodeId().equals(node.path("attrs").path("nodeId").asString())) continue;
            String text = ArticleAnchors.nodeText(canonical, anchor.nodeId());
            var generated = JSON.createArrayNode();
            addBlocks(generated, fragment, ArticleAiDocument::nodeId);
            if (text.isBlank()) {
                blocks.remove(i);
            } else if (anchor.offset() == text.length()) {
                i++;
            } else if (anchor.offset() != 0) {
                throw new ArticleFailure(STALE_ANCHOR);
            }
            for (var block : generated) blocks.insert(i++, block);
            return input(document);
        }
        throw new ArticleFailure(STALE_ANCHOR);
    }

    static DocumentInput replace(String canonical, Range range, boolean insert, String fragment) {
        return replace(canonical, range, insert, fragment, true);
    }

    private static DocumentInput replace(String canonical, Range range, boolean insert, String fragment, boolean continuation) {
        ObjectNode document = (ObjectNode) JSON.readTree(canonical);
        ObjectNode node = textBlock(document, range.nodeId());
        String selected = ArticleAnchors.rangeText(canonical, range.nodeId(), range.from(), range.to());
        if (node == null || selected == null) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        if (insert && continuation) {
            fragment = continuationInsertion(selected, fragment);
        }
        int from = insert ? range.to() : range.from();
        return spliceInline(document, node, from, range.to(), fragment);
    }

    private static String chatInsertionText(String canonical, Insertion anchor) {
        String text = ArticleAnchors.nodeText(canonical, anchor.nodeId());
        int at = anchor.offset();
        if (text == null || !supportsRange(canonical, anchor.nodeId()) || at > text.length()
                || at < text.length() && Character.isLowSurrogate(text.charAt(at))) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        return text;
    }

    static String chatInsertionContext(String canonical, Insertion anchor) {
        String text = chatInsertionText(canonical, anchor);
        int at = anchor.offset();
        int start = text.offsetByCodePoints(at, -Math.min(40, text.codePointCount(0, at)));
        int end = text.offsetByCodePoints(at, Math.min(40, text.codePointCount(at, text.length())));
        return (start > 0 ? "…" : "") + text.substring(start, at) + "〔插入位置〕"
                + text.substring(at, end) + (end < text.length() ? "…" : "");
    }

    static DocumentInput insertChatText(String canonical, Insertion anchor, String fragment) {
        chatInsertionText(canonical, anchor);
        ObjectNode document = (ObjectNode) JSON.readTree(canonical);
        ObjectNode node = textBlock(document, anchor.nodeId());
        return spliceInline(document, node, anchor.offset(), anchor.offset(), fragment);
    }

    private static DocumentInput spliceInline(ObjectNode document, ObjectNode node, int from, int to, String fragment) {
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

    static String continuationInsertion(String selected, String fragment) {
        String text = normalize(fragment);
        return selected.endsWith("\n") || text.startsWith("\n") ? text : "\n" + text;
    }

    /**
     * 保留原文结构，将翻译替换、追加到选区末尾或插入为相邻引用。
     */
    static DocumentInput translate(String canonical, Range range, TranslationPlacement placement, String fragment) {
        if (placement == TranslationPlacement.REPLACE) {
            return replace(canonical, range, false, fragment);
        }
        if (placement == TranslationPlacement.APPEND_INLINE) {
            return replace(canonical, range, true, "（" + fragment + "）", false);
        }
        ObjectNode document = (ObjectNode) JSON.readTree(canonical);
        if (ArticleAnchors.rangeText(canonical, range.nodeId(), range.from(), range.to()) == null
                || !supportsRange(canonical, range.nodeId())) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        ObjectNode quote = JSON.createObjectNode();
        quote.put("type", "blockquote");
        quote.putObject("attrs").put("nodeId", nodeId());
        appendInline(block(quote.putArray("content"), "paragraph", ArticleAiDocument::nodeId).putArray("content"), fragment);
        if (!insertQuote(document, range.nodeId(), quote)) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        return input(document);
    }

    private static boolean insertQuote(JsonNode parent, String nodeId, ObjectNode quote) {
        if (!(parent.path("content") instanceof ArrayNode children)) {
            return false;
        }
        for (int index = 0; index < children.size(); index++) {
            JsonNode child = children.get(index);
            if (nodeId.equals(child.path("attrs").path("nodeId").asString(null))) {
                children.insert(index + 1, quote);
                return true;
            }
            if (insertQuote(child, nodeId, quote)) {
                return true;
            }
        }
        return false;
    }

    static DocumentInput removeContinuation(String canonical, String nodeId, String inserted, String preceding) {
        ObjectNode node = textBlock(JSON.readTree(canonical), nodeId);
        String text = ArticleAnchors.nodeText(canonical, nodeId);
        if (node == null || text == null || inserted.isBlank()) throw new ArticleFailure(STALE_ANCHOR);
        int from = text.indexOf(inserted);
        if (from < 0 || text.indexOf(inserted, from + 1) >= 0 || from < preceding.length()
                || !text.regionMatches(from - preceding.length(), preceding, 0, preceding.length())) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        int to = from + inserted.length();
        int offset = 0;
        for (var child : node.path("content")) {
            var type = child.path("type").asString();
            int size = switch (type) {
                case "text" -> child.path("text").asString().length();
                case "hardBreak" -> 1;
                default -> throw new ArticleFailure(STALE_ANCHOR);
            };
            if (offset < to && offset + size > from && !child.path("marks").isEmpty())
                throw new ArticleFailure(STALE_ANCHOR);
            offset += size;
        }
        return replace(canonical, new Range(nodeId, from, to), false, "");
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
        return new DocumentInput(ArticleCanvasDocument.hasFixedCanvas(value)
                ? com.arte.article.contract.ArticleContracts.CANVAS_SCHEMA_VERSION : SCHEMA_VERSION, JSON.writeValueAsString(value));
    }
}
