package com.arte.article.application;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.utils.ContentDigests;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/**
 * Tiptap JSON 解析器与分块核心类
 * <p>
 * 把已校验的 Tiptap 正文转换为有界、可定位的检索块。
 * 分块规则独立于模型绑定；调用方按实际 AI 请求的预算选择和装配块。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/13 16:50 ✾
 */
public final class TiptapJsonParser {
    public static final String VERSION = "article-chunk-v1";
    public static final String TOKEN_ESTIMATOR = "article-codepoint-estimate-v1";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * Token 上限
     * <p>
     * 三项上限均包含渲染时加入的章节提示及重叠文字。Token 采用本类的估算规则。
     */
    public record Limits(int maxTokens, int maxCodePoints, int maxUtf8Bytes, int overlapTokens) {
        public Limits {
            // maxTokens < 1 条件已包含在 overlapTokens < 0 || overlapTokens >= maxTokens
            if (maxCodePoints < 1 || maxUtf8Bytes < 4 || overlapTokens < 0 || overlapTokens >= maxTokens) {
                throw new IllegalArgumentException("invalid article chunk limits");
            }
        }

        public static Limits defaults() {
            return new Limits(512, 2048, 4096, 48);
        }
    }

    public enum Kind {TEXT, LIST, TABLE, CODE, DIAGRAM, FORMULA, MEDIA}

    public record Heading(String nodeId, int level, String title) {
    }

    /**
     * UTF-16 半开区间。sourceStart/sourceEnd 指节点纯文本或指定属性中的偏移，
     * 两者为空表示只能回到节点。textStart/textEnd 指当前正文或重叠字符串中的偏移。
     */
    public record SourceRange(String nodeId, String attribute, Integer sourceStart, Integer sourceEnd,
                              int textStart, int textEnd) {
        private SourceRange move(int amount) {
            return new SourceRange(nodeId, attribute, sourceStart, sourceEnd, textStart + amount, textEnd + amount);
        }

        private SourceRange slice(int start, int end) {
            int first = Math.max(textStart, start);
            int last = Math.min(textEnd, end);
            return new SourceRange(nodeId, attribute,
                    sourceStart == null ? null : sourceStart + first - textStart,
                    sourceStart == null ? null : sourceStart + last - textStart,
                    first - start, last - start);
        }
    }

    /**
     * text 仅包含本块的主体，overlap 是上一个块末尾的重复片段，context 是章节或结构提示。
     * 计量和摘要覆盖 renderedText；组装相邻块时可以省去已覆盖的 overlap。
     */
    public record Chunk(String id, int ordinal, Kind kind, List<Heading> headings,
                        String text, String overlap, String context, List<SourceRange> sources,
                        List<SourceRange> overlapSources, int estimatedTokens, int codePoints,
                        int utf8Bytes, String digest) {
        public Chunk {
            headings = List.copyOf(headings);
            sources = List.copyOf(sources);
            overlapSources = List.copyOf(overlapSources);
        }

        public String renderedText() {
            return join(context, join(overlap, text));
        }
    }

    private final Limits limits;

    public TiptapJsonParser() {
        this(Limits.defaults());
    }

    public TiptapJsonParser(Limits limits) {
        this.limits = Objects.requireNonNull(limits);
    }

    /**
     * 传入 ArticleDocumentCodec 已验证的正文；同一目标和正文生成同一组块。
     */
    public List<Chunk> parse(Target target, ArticleDocumentCodec.Document document) {
        Objects.requireNonNull(target);
        JsonNode root = JSON.readTree(document.json());
        if (!"doc".equals(type(root))) throw new IllegalArgumentException("invalid article document");
        return new Parsing(target).parse(root);
    }

    private final class Parsing {

        private final Target target;
        private final List<Chunk> chunks = new ArrayList<>();
        private final Map<String, Integer> anchorSequences = new HashMap<>();
        private final List<Heading> headings = new ArrayList<>();
        private List<Heading> path = List.of();
        private String sectionContext = "";

        private Parsing(Target target) {
            this.target = target;
        }

        private List<Chunk> parse(JsonNode root) {
            Pack paragraphs = new Pack(Kind.TEXT, sectionContext);
            for (JsonNode node : root.path("content")) {
                if ("heading".equals(type(node))) {
                    paragraphs.flush();
                    int level = node.path("attrs").path("level").asInt(1);
                    while (!headings.isEmpty() && headings.getLast().level() >= level) headings.removeLast();
                    Text title = inline(node);
                    String ancestorContext = "";
                    for (Heading heading : headings) {
                        ancestorContext = context(joinPath(ancestorContext, context(heading.title())));
                    }
                    headings.add(new Heading(id(node), level, title.value()));
                    path = List.copyOf(headings);
                    sectionContext = context(joinPath(ancestorContext, context(title.value())));
                    paragraphs = new Pack(Kind.TEXT, sectionContext, ancestorContext, sectionContext);
                    paragraphs.add(title);
                } else {
                    block(node, paragraphs);
                }
            }
            paragraphs.flush();
            return List.copyOf(chunks);
        }

        private void block(JsonNode node, Pack paragraphs) {
            String kind = type(node);
            switch (kind) {
                case "paragraph", "heading", "detailsSummary" -> paragraphs.add(inline(node));
                case "blockquote", "details", "detailsContent", "nestedReactContentNode" -> {
                    paragraphs.flush();
                    String label = switch (kind) {
                        case "blockquote" -> "引用";
                        case "details" -> "折叠内容";
                        case "nestedReactContentNode" -> joinPath("嵌套内容", attr(node, "title"));
                        default -> "";
                    };
                    Pack nested = new Pack(Kind.TEXT, context(joinPath(paragraphs.baseContext, label)));
                    for (JsonNode child : node.path("content")) block(child, nested);
                    nested.flush();
                }
                case "bulletList", "orderedList", "taskList" -> {
                    paragraphs.flush();
                    Pack list = new Pack(Kind.LIST, paragraphs.baseContext);
                    long number = node.path("attrs").path("start").asLong(1);
                    for (JsonNode item : node.path("content")) {
                        String marker = listMarker(node, item, number++);
                        Text unit = listItem(item, marker, 0);
                        if (!list.addWhole(unit)) {
                            Pack largeItem = new Pack(Kind.LIST, list.baseContext, list.baseContext,
                                    context(joinPath(list.baseContext, marker.strip())));
                            largeItem.split(unit);
                        }
                    }
                    list.flush();
                }
                case "table" -> {
                    paragraphs.flush();
                    table(node, paragraphs.baseContext);
                }
                case "codeBlock" -> special(paragraphs, Kind.CODE, inline(node), attr(node, "language"));
                case "mermaid" -> special(paragraphs, Kind.DIAGRAM, inline(node),
                        Objects.requireNonNullElse(node.path("attrs").path("data-content-type").asString(null), "mermaid"));
                case "blockMath" -> special(paragraphs, Kind.FORMULA, attribute(node, "latex"), "");
                case "image", "audio", "video", "youtube", "canvasBlock", "fileAttachment" ->
                        special(paragraphs, Kind.MEDIA, media(node), kind);
                case "horizontalRule" -> paragraphs.flush();
                default -> throw new IllegalArgumentException("unsupported article block: " + kind);
            }
        }

        private void special(Pack paragraphs, Kind kind, Text text, String label) {
            paragraphs.flush();
            Pack pack = new Pack(kind, context(joinPath(paragraphs.baseContext, label)));
            pack.add(text);
            pack.flush();
        }

        private void table(JsonNode table, String baseContext) {
            JsonNode rows = table.path("content");
            JsonNode firstRow = rows.path(0);
            List<Text> headers = new ArrayList<>();
            boolean hasHeaders = false;
            for (JsonNode cell : firstRow.path("content")) {
                boolean header = "tableHeader".equals(type(cell));
                hasHeaders |= header;
                headers.add(header ? content(cell) : Text.EMPTY);
            }
            TextBuilder header = new TextBuilder();
            if (hasHeaders) {
                for (Text text : headers) header.add(tableSlot(text), " | ");
            }
            String headerText = header.build().value();
            String withHeader = join(baseContext, headerText);
            String continuation = hasContextBudget() && fits(contextBudget(), withHeader) ? withHeader : baseContext;
            Pack pack = new Pack(Kind.TABLE, baseContext, baseContext, continuation);
            boolean regularColumns = true;
            for (JsonNode row : rows) {
                for (JsonNode cell : row.path("content")) {
                    JsonNode attrs = cell.path("attrs");
                    regularColumns &= attrs.path("colspan").asInt(1) == 1 && attrs.path("rowspan").asInt(1) == 1;
                }
            }
            int rowNumber = 0;
            for (JsonNode row : rows) {
                rowNumber++;
                List<Text> cells = new ArrayList<>();
                TextBuilder rowText = new TextBuilder();
                for (JsonNode cell : row.path("content")) {
                    Text text = content(cell);
                    cells.add(text);
                    rowText.add(tableSlot(text), " | ");
                }
                Text unit = rowText.build();
                if (unit.sources().isEmpty() || pack.addWhole(unit)) continue;
                for (int i = 0; i < cells.size(); i++) {
                    String column = regularColumns && rowNumber > 1 && i < headers.size()
                            ? context(headers.get(i).value()) : "";
                    String position = "第 " + rowNumber + " 行第 " + (i + 1) + " 个单元格";
                    column = joinPath(column, position);
                    Pack cell = new Pack(Kind.TABLE, context(joinPath(baseContext, column)));
                    cell.add(cells.get(i));
                    cell.flush();
                }
                pack.continued = true;
            }
            pack.flush();
        }

        private void emit(Kind kind, String context, Text overlap, Text body) {
            if (body.sources().isEmpty()) return;
            SourceRange anchor = body.sources().getFirst();
            String anchorKey = ContentDigests.key(kind.name(), anchor.nodeId(), Objects.toString(anchor.attribute(), ""));
            int sequence = anchorSequences.merge(anchorKey, 1, Integer::sum);
            String chunkId = ContentDigests.key(VERSION, target.scope().tenantId(), target.scope().workspaceId(),
                    target.articleId(), anchorKey, Integer.toString(sequence));
            String rendered = join(context, join(overlap.value(), body.value()));
            Measure size = measure(rendered);
            if (!size.fits(limits)) throw new IllegalStateException("article chunk exceeds limits");
            chunks.add(new Chunk(chunkId, chunks.size(), kind, path, body.value(), overlap.value(), context,
                    body.sources(), overlap.sources(), size.tokens, size.codePoints, size.bytes, ContentDigests.sha256(rendered)));
        }

        private final class Pack {
            private final Kind kind;
            private final String baseContext;
            private final String firstContext;
            private final String continuationContext;
            private final TextBuilder buffer = new TextBuilder();
            private String bufferedContext;
            private boolean continued;

            private Pack(Kind kind, String baseContext) {
                this(kind, baseContext, baseContext, baseContext);
            }

            private Pack(Kind kind, String baseContext, String firstContext, String continuationContext) {
                this.kind = kind;
                this.baseContext = baseContext;
                this.firstContext = firstContext;
                this.continuationContext = continuationContext;
            }

            private String currentContext() {
                return continued ? continuationContext : firstContext;
            }

            private void add(Text unit) {
                if (!addWhole(unit)) split(unit);
            }

            private boolean addWhole(Text unit) {
                if (unit.value().isBlank() || unit.sources().isEmpty()) return true;
                if (bufferedContext != null && !buffer.fits(limits, bufferedContext, unit.value())) flush();
                if (bufferedContext == null) {
                    if (!fits(limits, unit.value())) return false;
                    String context = currentContext();
                    // 容量优先留给完整节点。章节路径仍保留在块元数据中。
                    bufferedContext = fits(limits, join(context, unit.value())) ? context : "";
                }
                buffer.add(unit, "\n");
                return true;
            }

            private void flush() {
                Text body = buffer.build();
                if (body.value().isEmpty()) return;
                emit(kind, bufferedContext, Text.EMPTY, body);
                buffer.clear();
                bufferedContext = null;
                continued = true;
            }

            private void split(Text unit) {
                Text overlap = Text.EMPTY;
                int start = 0;
                while (start < unit.value().length()) {
                    String context = currentContext();
                    String prefix = join(context, overlap.value());
                    int end = fittingEnd(unit.value(), start, prefix, limits, kind);
                    if (end == start) {
                        overlap = Text.EMPTY;
                        end = fittingEnd(unit.value(), start, context, limits, kind);
                    }
                    if (end <= start) throw new IllegalStateException("article chunk did not advance");
                    Text part = unit.slice(start, end);
                    emit(kind, context, overlap, part);
                    overlap = end < unit.value().length() ? overlap(part) : Text.EMPTY;
                    start = end;
                    continued = true;
                }
            }
        }
    }

    private static Text inline(JsonNode node) {
        TextBuilder text = new TextBuilder();
        int offset = 0;
        for (JsonNode child : node.path("content")) {
            if ("inlineMath".equals(type(child))) {
                String latex = attr(child, "latex");
                text.add(Text.source(latex, id(node), null, null), "");
                continue;
            }
            String value = "hardBreak".equals(type(child)) ? "\n" : child.path("text").asString("");
            text.add(Text.source(value, id(node), null, offset), "");
            offset += value.length();
        }
        return text.build();
    }

    private static Text content(JsonNode parent) {
        TextBuilder text = new TextBuilder();
        for (JsonNode child : parent.path("content")) {
            Text part = switch (type(child)) {
                case "paragraph", "heading", "detailsSummary", "codeBlock", "mermaid" -> inline(child);
                case "blockMath" -> attribute(child, "latex");
                case "image", "audio", "video", "youtube", "canvasBlock", "fileAttachment" -> media(child);
                case "bulletList", "orderedList", "taskList" -> listContent(child, 0);
                default -> content(child);
            };
            text.add(part, "\n");
        }
        return text.build();
    }

    private static Text listContent(JsonNode list, int depth) {
        TextBuilder result = new TextBuilder();
        long number = list.path("attrs").path("start").asLong(1);
        for (JsonNode item : list.path("content")) {
            result.add(listItem(item, listMarker(list, item, number++), depth), "\n");
        }
        return result.build();
    }

    private static Text listItem(JsonNode item, String marker, int depth) {
        TextBuilder text = new TextBuilder();
        text.add(Text.source("  ".repeat(depth) + marker, id(item), null, null), "");
        boolean first = true;
        for (JsonNode child : item.path("content")) {
            Text part = switch (type(child)) {
                case "bulletList", "orderedList", "taskList" -> listContent(child, depth + 1);
                case "paragraph", "heading", "codeBlock", "mermaid" -> inline(child);
                case "blockMath" -> attribute(child, "latex");
                case "image", "audio", "video", "youtube", "canvasBlock", "fileAttachment" -> media(child);
                default -> content(child);
            };
            if (part.value().isEmpty()) continue;
            text.add(part, first ? "" : "\n");
            first = false;
        }
        return first ? Text.EMPTY : text.build();
    }

    private static String listMarker(JsonNode list, JsonNode item, long number) {
        return switch (type(list)) {
            case "orderedList" -> number + ". ";
            case "taskList" -> item.path("attrs").path("checked").asBoolean() ? "- [x] " : "- [ ] ";
            default -> "- ";
        };
    }

    private static Text media(JsonNode node) {
        if (type(node).equals("fileAttachment")) {
            return attr(node, "name").isBlank() ? Text.source("[附件]", id(node), null, null) : attribute(node, "name");
        }
        TextBuilder text = new TextBuilder();
        String title = attr(node, "title");
        String alt = attr(node, "alt");
        if (!title.isBlank()) text.add(attribute(node, "title"), "");
        if (!alt.isBlank() && !alt.equals(title)) text.add(attribute(node, "alt"), "\n");
        Text description = text.build();
        if (!description.value().isEmpty()) return description;
        String label = switch (type(node)) {
            case "image" -> "[图片]";
            case "audio" -> "[音频]";
            case "canvasBlock" -> "[画布]";
            default -> "[视频]";
        };
        return Text.source(label, id(node), null, null);
    }

    private static Text tableSlot(Text cell) {
        return cell.value().isEmpty() ? Text.literal("—") : cell;
    }

    private static Text attribute(JsonNode node, String field) {
        return Text.source(attr(node, field), id(node), field, 0);
    }

    private static String attr(JsonNode node, String field) {
        return node.path("attrs").path(field).asString("");
    }

    private static String id(JsonNode node) {
        return node.path("attrs").path("nodeId").asString(null);
    }

    private static String type(JsonNode node) {
        return node.path("type").asString("");
    }

    private Limits contextBudget() {
        return new Limits(Math.max(1, limits.maxTokens() / 4), Math.max(1, limits.maxCodePoints() / 4),
                Math.max(4, limits.maxUtf8Bytes() / 4), 0);
    }

    private String context(String text) {
        if (!hasContextBudget()) return "";
        Limits budget = contextBudget();
        return text.substring(0, fittingEnd(text, 0, "", budget, Kind.TEXT)).strip();
    }

    private boolean hasContextBudget() {
        return limits.maxTokens() >= 4 && limits.maxCodePoints() >= 4 && limits.maxUtf8Bytes() >= 9;
    }

    private Text overlap(Text part) {
        if (limits.overlapTokens() == 0) return Text.EMPTY;
        String text = part.value();
        Measure length = new Measure();
        int start = text.length();
        int natural = -1;
        while (start > 0) {
            int cp = text.codePointBefore(start);
            length.add(cp);
            if (length.tokens > limits.overlapTokens() || length.codePoints > limits.maxCodePoints() / 4
                    || length.bytes > limits.maxUtf8Bytes() / 4) break;
            start -= Character.charCount(cp);
            if (length.tokens >= limits.overlapTokens() / 2 && boundary(cp, Kind.TEXT) && start < text.length()) {
                natural = start + Character.charCount(cp);
            }
        }
        int cut = natural >= 0 && natural < text.length() ? natural : start;
        return part.slice(cut, text.length());
    }

    private static int fittingEnd(String text, int start, String prefix, Limits budget, Kind kind) {
        Measure length = measure(prefix.isEmpty() ? "" : prefix + "\n");
        int end = start;
        int lineEnd = start;
        int sentenceEnd = start;
        while (end < text.length()) {
            int cp = text.codePointAt(end);
            length.add(cp);
            if (!length.fits(budget)) break;
            end += Character.charCount(cp);
            if (cp == '\n') lineEnd = end;
            else if (boundary(cp, kind)) sentenceEnd = end;
        }
        // 避免在很靠前的断句处反复生成小片段。
        if (end == text.length()) return end;
        int earliest = start + (end - start + 1) / 2;
        if (lineEnd >= earliest) return lineEnd;
        return sentenceEnd >= earliest ? sentenceEnd : end;
    }

    private static boolean boundary(int cp, Kind kind) {
        if (cp == '\n') return true;
        return kind != Kind.CODE && kind != Kind.DIAGRAM && "。！？；.!?;".indexOf(cp) >= 0;
    }

    private static boolean fits(Limits budget, String text) {
        return measure(text).fits(budget);
    }

    private static Measure measure(String value) {
        Measure length = new Measure();
        length.add(value);
        return length;
    }

    private static final class Measure {
        int tokens;
        int codePoints;
        int bytes;
        int asciiRun;

        void add(String text) {
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                add(cp);
                i += Character.charCount(cp);
            }
        }

        void add(int cp) {
            codePoints++;
            bytes += cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            if (cp < 128 && Character.isLetterOrDigit(cp)) {
                if (asciiRun++ % 4 == 0) tokens++;
            } else {
                asciiRun = 0;
                if (!Character.isWhitespace(cp)) tokens++;
            }
        }

        boolean fits(Limits limits) {
            return tokens <= limits.maxTokens() && codePoints <= limits.maxCodePoints() && bytes <= limits.maxUtf8Bytes();
        }
    }

    private static String join(String first, String second) {
        return join(first, second, "\n");
    }

    private static String joinPath(String first, String second) {
        return join(first, second, " / ");
    }

    private static String join(String first, String second, String separator) {
        if (first.isEmpty()) return second;
        if (second.isEmpty()) return first;
        return first + separator + second;
    }

    private record Text(String value, List<SourceRange> sources) {
        static final Text EMPTY = new Text("", List.of());

        static Text literal(String value) {
            return new Text(value, List.of());
        }

        static Text source(String value, String node, String attribute, Integer from) {
            if (value.isEmpty()) return EMPTY;
            if (node == null) return literal(value);
            return new Text(value, List.of(new SourceRange(node, attribute, from,
                    from == null ? null : from + value.length(), 0, value.length())));
        }

        Text slice(int start, int end) {
            int low = 0;
            int high = sources.size();
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (sources.get(mid).textEnd() <= start) low = mid + 1;
                else high = mid;
            }
            List<SourceRange> sliced = new ArrayList<>();
            for (int i = low; i < sources.size() && sources.get(i).textStart() < end; i++) {
                sliced.add(sources.get(i).slice(start, end));
            }
            return new Text(value.substring(start, end), sliced);
        }
    }

    private static final class TextBuilder {
        private final StringBuilder value = new StringBuilder();
        private final List<SourceRange> sources = new ArrayList<>();

        void add(Text text, String separator) {
            if (text.value().isEmpty()) return;
            if (!value.isEmpty()) value.append(separator);
            int offset = value.length();
            value.append(text.value());
            for (SourceRange source : text.sources()) sources.add(source.move(offset));
        }

        boolean fits(Limits limits, String context, String next) {
            return TiptapJsonParser.fits(limits, join(context, join(value.toString(), next)));
        }

        Text build() {
            return new Text(value.toString(), List.copyOf(sources));
        }

        void clear() {
            value.setLength(0);
            sources.clear();
        }
    }
}
