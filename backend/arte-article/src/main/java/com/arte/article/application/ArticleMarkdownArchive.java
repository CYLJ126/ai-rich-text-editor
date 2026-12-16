package com.arte.article.application;

import com.arte.article.application.ArticleAttachmentService.LocatedReference;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure.DocumentIssue;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.utils.platform.PlatformChecks;
import org.commonmark.node.*;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

import static com.arte.article.application.ArticleMarkdownArchive.IssueKind.*;
import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
import static com.arte.article.contract.ArticleErrorCode.*;

/**
 * 将普通 Markdown 压缩包转成有目录、有附件的文章清单。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 20:38 ✾
 */
public final class ArticleMarkdownArchive {

    public static final int MAX_UPLOAD_BYTES = 256 * 1024 * 1024;
    public static final int MAX_EXPANDED_BYTES = 512 * 1024 * 1024;

    private static final Parser MARKDOWN = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern TABLE_DIVIDER = Pattern.compile("(?:\\|\\s*)?:?-+:?\\s*(?:\\|\\s*:?-+:?\\s*)+(?:\\|)?");
    private static final Pattern HTML_FONT_COLOR = Pattern.compile(
            "(?i)<font\\s+color\\s*=\\s*(['\"])(#(?:[0-9a-f]{3}|[0-9a-f]{6}))\\1\\s*>");
    private static final Pattern HTML_BREAK = Pattern.compile("(?i)<br\\s*/?>");
    private static final Map<String, String> HTML_MARKS = Map.ofEntries(
            Map.entry("b", "bold"), Map.entry("strong", "bold"), Map.entry("i", "italic"), Map.entry("em", "italic"),
            Map.entry("u", "underline"), Map.entry("s", "strike"), Map.entry("del", "strike"),
            Map.entry("sub", "subscript"), Map.entry("sup", "superscript"));
    private static final int MAX_ENTRIES = 1024;
    private static final int MAX_ARTICLES = 50;
    private static final int MAX_FOLDERS = 50;
    private static final int MAX_MARKDOWN_BYTES = 2 * 1024 * 1024;

    public record Document(String path, List<String> folders, String title, Path canonicalFile) {
        public DocumentInput input() {
            try {
                return new DocumentInput(SCHEMA_VERSION, Files.readString(canonicalFile));
            } catch (IOException failure) {
                throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
            }
        }
    }

    public record Asset(String id, String name, String mediaType, long size, String digest, Path file, String sourcePath) {
        public InputStream open() {
            try {
                return Files.newInputStream(file);
            } catch (IOException failure) {
                throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
            }
        }
    }

    public enum IssueKind { REPAIRED, COMPATIBLE, BLOCKING }

    public record Issue(IssueKind kind, String code, Integer line, Integer endLine, String message, String source,
                        String resource) {
    }

    public record FileReview(String path, Integer attachmentReferences, int repairedCount, int compatibilityCount,
                             int blockingCount, List<Issue> issues) {
    }

    public record Parsed(List<Document> documents, List<Asset> assets, List<String> warnings, List<FileReview> reviews) {
        public void requireConfirmation(boolean compatible) {
            if (reviews.stream().anyMatch(review -> review.blockingCount() > 0)) {
                throw new ArticleFailure(MARKDOWN_IMPORT_BLOCKED);
            }
            if (!compatible && reviews.stream().anyMatch(review -> review.compatibilityCount() > 0)) {
                throw new ArticleFailure(MARKDOWN_IMPORT_COMPATIBILITY_REQUIRED);
            }
        }
    }

    // The directory belongs to this upload. ZIP entry names are only used for resolving references.
    public static Parsed parse(Path archive, Path directory, ArticleDocumentCodec codec, boolean foldersEnabled,
                        long expandedLimit) throws IOException {
        Map<String, Path> entries = entries(archive, directory, expandedLimit);
        List<String> markdown = entries.keySet().stream().filter(ArticleMarkdownArchive::isMarkdown).sorted().toList();
        if (markdown.isEmpty()) {
            throw ArticleFailure.withReason(INVALID_DOCUMENT, "ZIP 中没有 .md 或 .markdown 文件。");
        }
        if (markdown.size() > MAX_ARTICLES) {
            throw ArticleFailure.withReason(LIMIT_EXCEEDED, "ZIP 中有 " + markdown.size() + " 篇文章，最多可导入 " + MAX_ARTICLES + " 篇。");
        }

        Set<String> folders = new HashSet<>();
        Map<String, Asset> assets = new LinkedHashMap<>();
        Map<String, ArticleFailure> invalidAssets = new HashMap<>();
        Set<String> warnings = new LinkedHashSet<>();
        List<Document> documents = new ArrayList<>();
        List<FileReview> reviews = new ArrayList<>();
        Set<String> accepted = new HashSet<>();
        for (String path : markdown) {
            Path file = entries.get(path);
            String source;
            try {
                source = ArticleFileExchangeService.decode(Files.readAllBytes(file));
                if (source.startsWith("\uFEFF")) {
                    source = source.substring(1);
                }
            } catch (CharacterCodingException failure) {
                ArticleMarkdownImportDiagnostics diagnostics = new ArticleMarkdownImportDiagnostics(path, "");
                diagnostics.issue(BLOCKING, "MARKDOWN_ENCODING", null, "请将 Markdown 保存为 UTF-8 后重新打包。", null);
                reviews.add(diagnostics.review(null));
                continue;
            }
            ArticleMarkdownImportDiagnostics diagnostics = new ArticleMarkdownImportDiagnostics(path, source);
            Converter converter = new Converter(path, entries, assets, invalidAssets, diagnostics, warnings);
            Integer references = null;
            try {
                List<String> parts = List.of(path.split("/"));
                List<String> parent = parts.subList(0, parts.size() - 1);
                if (!parent.isEmpty() && !foldersEnabled) {
                    throw new ArticleFailure(CAPABILITY_NOT_READY);
                }
                validateFolders(parent, folders);
                String name = parts.getLast();
                String title = name.substring(0, name.lastIndexOf('.')).strip();
                if (title.length() > 500) {
                    throw ArticleFailure.withReason(INVALID_DOCUMENT, "文件名生成的标题超过 500 个字符。");
                }
                Node markdownRoot = MARKDOWN.parse(source);
                ArrayNode content = converter.blocks(markdownRoot, 0);
                if (content.isEmpty()) {
                    content.add(block("paragraph"));
                }
                String canonical = validate(codec, content, diagnostics);
                List<LocatedReference> located = ArticleAttachmentService.locatedReferences(canonical);
                references = located.size();
                located.forEach(ref -> accepted.add(ref.reference().attachmentId()));
                Files.writeString(file, canonical);
                documents.add(new Document(path, parent, title.isEmpty() ? "导入文章" : title, file));
            } catch (ArticleFailure failure) {
                if (failure.code() == AUTHORITY_UNAVAILABLE) {
                    throw failure;
                }
                diagnostics.issue(BLOCKING, failure.code().name(), null, failure.getMessage(), null);
            }
            reviews.add(diagnostics.review(references));
        }
        assets.values().removeIf(asset -> !accepted.contains(asset.id()));
        Set<Path> retained = new HashSet<>();
        documents.forEach(document -> retained.add(document.canonicalFile()));
        assets.values().forEach(asset -> retained.add(asset.file()));
        for (Path file : entries.values()) {
            if (!retained.contains(file)) {
                Files.delete(file);
            }
        }
        return new Parsed(List.copyOf(documents), List.copyOf(assets.values()), List.copyOf(warnings), List.copyOf(reviews));
    }

    private static void validateFolders(List<String> parent, Set<String> folders) {
        try {
            parent.forEach(PlatformChecks::name);
        } catch (IllegalArgumentException failure) {
            throw ArticleFailure.withReason(INVALID_DOCUMENT, "目录名称去掉前后空格后应为 1 至 100 个字符。");
        }
        for (int count = 1; count <= parent.size(); count++) {
            folders.add(String.join("/", parent.subList(0, count)));
        }
        if (parent.size() > 16 || folders.size() > MAX_FOLDERS) {
            throw ArticleFailure.withReason(LIMIT_EXCEEDED, "文章目录最多 " + MAX_FOLDERS + " 个，嵌套最多 16 层。");
        }
    }

    private static String validate(ArticleDocumentCodec codec, ArrayNode content, ArticleMarkdownImportDiagnostics diagnostics) {
        ObjectNode doc = node("doc");
        doc.set("content", content);
        for (int repairs = 0; ; repairs++) {
            try {
                return codec.validate(new DocumentInput(SCHEMA_VERSION, doc.toString())).json();
            } catch (ArticleFailure failure) {
                DocumentIssue issue = failure.documentIssue();
                if (failure.code() != INVALID_DOCUMENT || issue == null || issue.path().isEmpty() || repairs >= 20) {
                    throw failure;
                }
                int index = issue.path().getFirst() - 1;
                Node origin = diagnostics.origin(content.get(index));
                String raw = diagnostics.sourceText(origin);
                if (raw.isBlank()) {
                    throw failure;
                }
                diagnostics.issue(COMPATIBLE, "STRUCTURE_AS_TEXT", origin,
                        issue.reason() + " 此块将保留原文。", null);
                while (index > 0 && diagnostics.origin(content.get(index - 1)) == origin) {
                    index--;
                }
                while (index < content.size() && diagnostics.origin(content.get(index)) == origin) {
                    content.remove(index);
                }
                content.insert(index, code(raw, "markdown"));
            }
        }
    }

    private static Map<String, Path> entries(Path archive, Path directory, long remaining) throws IOException {
        Map<String, Path> files = new HashMap<>();
        Set<String> names = new HashSet<>();
        byte[] buffer = new byte[64 * 1024];
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                String name = entry.getName();
                if (entry.isDirectory() && name.endsWith("/")) {
                    name = name.substring(0, name.length() - 1);
                }
                if (names.size() >= MAX_ENTRIES) {
                    throw ArticleFailure.withReason(LIMIT_EXCEEDED, "已读取到第 " + (MAX_ENTRIES + 1) + " 个 ZIP 条目，上限为 " + MAX_ENTRIES + " 个。目录和隐藏文件也计入条目数。");
                }
                if (!validPath(name)) {
                    throw ArticleFailure.withReason(INVALID_DOCUMENT, "ZIP 含有无效条目路径 " + displayName(name) + "。");
                }
                if (!names.add(name)) {
                    throw ArticleFailure.withReason(INVALID_DOCUMENT, "ZIP 中有重复条目 " + displayName(name) + "。");
                }
                long entryLimit = entry.isDirectory() ? 0
                        : isMarkdown(name) ? MAX_MARKDOWN_BYTES : ArticleAttachmentService.INLINE_BYTES;
                boolean keep = !entry.isDirectory() && !name.startsWith("__MACOSX/")
                        && !name.endsWith("/.DS_Store") && !name.equals(".DS_Store");
                Path file = directory.resolve("entry-" + names.size());
                try (OutputStream output = keep ? Files.newOutputStream(file) : OutputStream.nullOutputStream()) {
                    remaining -= extract(zip, output, buffer, entryLimit, remaining, name);
                }
                if (keep) {
                    files.put(name, file);
                }
            }
        } catch (ZipException | EOFException | IllegalArgumentException failure) {
            throw ArticleFailure.withReason(INVALID_DOCUMENT, "无法解开 ZIP，请检查压缩包是否完整、可读取。");
        }
        return files;
    }

    private static String displayName(String name) {
        String printable = name.replaceAll("\\p{Cntrl}", "�");
        return printable.length() <= 200 ? printable : printable.substring(0, 200) + "…";
    }

    private static long extract(ZipInputStream zip, OutputStream output, byte[] buffer, long entryLimit, long remaining,
                                String name) throws IOException {
        long limit = Math.min(entryLimit, remaining);
        long size = 0;
        int read;
        while ((read = zip.read(buffer, 0, (int) Math.min(buffer.length, limit - size + 1))) != -1) {
            size += read;
            if (size > limit) {
                if (remaining <= entryLimit) {
                    throw new ArticleFailure(MARKDOWN_ARCHIVE_EXPANDED_LIMIT);
                }
                throw ArticleFailure.withReason(LIMIT_EXCEEDED, displayName(name) + " 超出单个条目的 "
                        + (entryLimit / (1024 * 1024)) + " MiB 限制。");
            }
            output.write(buffer, 0, read);
        }
        return size;
    }

    private static boolean validPath(String path) {
        return !path.isBlank() && path.length() <= 1024 && path.indexOf('\\') < 0 && path.indexOf(':') < 0
                && path.chars().noneMatch(Character::isISOControl) && Arrays.stream(path.split("/", -1))
                .noneMatch(part -> part.isBlank() || part.equals(".") || part.equals(".."));
    }

    private static boolean isMarkdown(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".markdown");
    }

    private record Converter(String document, Map<String, Path> entries, Map<String, Asset> assets,
                             Map<String, ArticleFailure> invalidAssets, ArticleMarkdownImportDiagnostics diagnostics,
                             Set<String> warnings) {

        ArrayNode blocks(Node parent, int depth) {
            if (depth > 40) {
                throw new ArticleFailure(LIMIT_EXCEEDED);
            }
            ArrayNode result = JSON.createArrayNode();
            for (Node child = parent.getFirstChild(); child != null; child = child.getNext()) {
                int first = result.size();
                switch (child) {
                    case Paragraph paragraph -> paragraph(result, paragraph, depth);
                    case Heading heading -> textBlocks(result, heading, heading.getLevel(), depth);
                    case BlockQuote quote -> result.add(container("blockquote", quote, depth));
                    case BulletList list -> result.add(container("bulletList", list, depth));
                    case OrderedList list -> {
                        ObjectNode output = container("orderedList", list, depth);
                        ((ObjectNode) output.get("attrs")).put("start", Math.max(1, list.getStartNumber()));
                        result.add(output);
                    }
                    case ListItem item -> result.add(container("listItem", item, depth));
                    case FencedCodeBlock code -> result.add(code(code.getLiteral(), code.getInfo()));
                    case IndentedCodeBlock code -> result.add(code(code.getLiteral(), ""));
                    case ThematicBreak ignored -> result.add(block("horizontalRule"));
                    case HtmlBlock html -> {
                        ObjectNode image = htmlImage(html, html.getLiteral());
                        if (image != null) {
                            result.add(image);
                        } else if (!html.getLiteral().isEmpty()) {
                            result.add(code(html.getLiteral(), "html"));
                        }
                    }
                    case LinkReferenceDefinition ignored -> { }
                    default -> {
                        String raw = diagnostics.sourceText(child);
                        if (!raw.isBlank()) {
                            diagnostics.issue(COMPATIBLE, "UNSUPPORTED_BLOCK", child, "此格式将保留为可编辑原文。", null);
                            result.add(code(raw, "markdown"));
                        }
                    }
                }
                for (int i = first; i < result.size(); i++) {
                    diagnostics.origin(result.get(i), child);
                }
            }
            return result;
        }

        private ObjectNode container(String type, Node source, int depth) {
            ArrayNode children = blocks(source, depth + 1);
            if (type.equals("listItem") && (children.isEmpty() || !children.get(0).path("type").asString().equals("paragraph"))) {
                children.insert(0, block("paragraph"));
                diagnostics.issue(REPAIRED, "LIST_PARAGRAPH", source, "已补齐列表项所需的段落结构。", null);
            } else if (type.equals("blockquote") && children.isEmpty()) {
                children.add(block("paragraph"));
            }
            return block(type).set("content", children);
        }

        private void paragraph(ArrayNode output, Paragraph source, int depth) {
            if (source.getSourceSpans().size() > 1) {
                String raw = diagnostics.sourceText(source);
                String[] first = raw.split("\n", 3);
                if (first.length >= 2 && first[0].contains("|") && TABLE_DIVIDER.matcher(first[1].strip()).matches()) {
                    diagnostics.issue(COMPATIBLE, "TABLE_AS_TEXT", source, "此 Markdown 表格将保留为可编辑原文。", null);
                    output.add(code(raw, "markdown"));
                    return;
                }
            }
            textBlocks(output, source, 0, depth);
        }

        private void textBlocks(ArrayNode result, Node source, int headingLevel, int depth) {
            ArrayNode mixed = JSON.createArrayNode();
            inline(source, mixed, List.of(), depth + 1);
            ArrayNode text = JSON.createArrayNode();
            int level = headingLevel;
            for (JsonNode entry : mixed) {
                String type = entry.path("type").asString();
                if (type.equals("text") || type.equals("hardBreak")) {
                    text.add(entry);
                } else {
                    if (!text.isEmpty()) {
                        result.add(textBlock(text, level));
                    }
                    result.add(entry);
                    text = JSON.createArrayNode();
                    level = 0;
                }
            }
            if (!text.isEmpty() || mixed.isEmpty() && headingLevel > 0) {
                result.add(textBlock(text, level));
            }
        }

        private ObjectNode textBlock(ArrayNode text, int level) {
            ObjectNode result = block(level > 0 ? "heading" : "paragraph");
            if (level > 0) {
                ((ObjectNode) result.get("attrs")).put("level", level);
            }
            return result.set("content", text);
        }

        private void inline(Node parent, ArrayNode output, List<ObjectNode> marks, int depth) {
            if (depth > 40) {
                throw new ArticleFailure(LIMIT_EXCEEDED);
            }
            Map<HtmlInline, ObjectNode> pairs = pairedHtmlStyles(parent);
            Deque<List<ObjectNode>> inherited = new ArrayDeque<>();
            List<ObjectNode> active = marks;
            for (Node child = parent.getFirstChild(); child != null; child = child.getNext()) {
                if (child instanceof HtmlInline html && pairs.containsKey(html)) {
                    ObjectNode style = pairs.get(html);
                    if (style == null) {
                        active = inherited.pop();
                    } else {
                        inherited.push(active);
                        List<ObjectNode> updated = new ArrayList<>(active);
                        updated.removeIf(mark -> mark.path("type").equals(style.path("type")));
                        updated.add(style);
                        active = updated;
                    }
                } else {
                    inlineNode(child, output, active, depth + 1);
                }
            }
        }

        private Map<HtmlInline, ObjectNode> pairedHtmlStyles(Node parent) {
            record Opening(HtmlInline node, String tag, ObjectNode mark) {}
            Deque<Opening> open = new ArrayDeque<>();
            Map<HtmlInline, ObjectNode> pairs = new IdentityHashMap<>();
            for (Node child = parent.getFirstChild(); child != null; child = child.getNext()) {
                if (!(child instanceof HtmlInline html)) {
                    continue;
                }
                String raw = html.getLiteral().strip();
                Matcher color = HTML_FONT_COLOR.matcher(raw);
                if (color.matches()) {
                    ObjectNode style = node("textStyle");
                    style.putObject("attrs").put("color", color.group(2));
                    open.push(new Opening(html, "font", style));
                } else if (raw.startsWith("</") && raw.endsWith(">")) {
                    String tag = raw.substring(2, raw.length() - 1).strip().toLowerCase(Locale.ROOT);
                    if (!open.isEmpty() && open.peek().tag().equals(tag)) {
                        Opening matched = open.pop();
                        pairs.put(matched.node(), matched.mark());
                        pairs.put(html, null);
                    } else if (HTML_MARKS.containsKey(tag) || tag.equals("font")) {
                        open.clear();
                    }
                } else if (raw.startsWith("<") && raw.endsWith(">")) {
                    String tag = raw.substring(1, raw.length() - 1).toLowerCase(Locale.ROOT);
                    String mark = HTML_MARKS.get(tag);
                    if (mark != null) {
                        open.push(new Opening(html, tag, node(mark)));
                    }
                }
            }
            return pairs;
        }

        private void inlineNode(Node child, ArrayNode output, List<ObjectNode> marks, int depth) {
            switch (child) {
                case Text literal -> {
                    if (literal.getLiteral().isEmpty()) {
                        diagnostics.issue(REPAIRED, "EMPTY_TEXT", child, "已移除 Markdown 解析产生的空文字节点。", null);
                    } else {
                        output.add(text(literal.getLiteral(), marks));
                    }
                }
                case Code code -> {
                    if (!code.getLiteral().isEmpty()) {
                        output.add(text(code.getLiteral(), List.of(node("code"))));
                    }
                }
                case SoftLineBreak ignored -> output.add(text(" ", marks));
                case HardLineBreak ignored -> output.add(node("hardBreak"));
                case StrongEmphasis strong -> inline(strong, output, append(marks, node("bold")), depth);
                case Emphasis emphasis -> inline(emphasis, output, append(marks, node("italic")), depth);
                case Link link -> {
                    ObjectNode file = attachment(link, link.getDestination(), label(link, depth), false);
                    if (file != null) {
                        output.add(file);
                        break;
                    }
                    URI uri = uri(link.getDestination());
                    if (uri != null && ((uri.getHost() != null && uri.getUserInfo() == null
                            && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())))
                            || link.getDestination().startsWith("#"))) {
                        ObjectNode mark = node("link");
                        mark.putObject("attrs").put("href", uri.toASCIIString());
                        inline(link, output, append(marks, mark), depth);
                    } else {
                        inlineSource(output, link, "[" + label(link, depth) + "](" + link.getDestination() + ")", marks);
                    }
                }
                case Image image -> {
                    String label = label(image, depth);
                    ObjectNode file = attachment(image, image.getDestination(), label, true);
                    if (file == null) {
                        inlineSource(output, image, "![" + label + "](" + image.getDestination() + ")", marks);
                    } else {
                        imageTitle(file, image.getTitle());
                        output.add(file);
                    }
                }
                case HtmlInline html -> {
                    if (HTML_BREAK.matcher(html.getLiteral().strip()).matches()) {
                        output.add(node("hardBreak"));
                    } else {
                        ObjectNode image = htmlImage(html, html.getLiteral());
                        if (image != null) {
                            output.add(image);
                        } else {
                            inlineSource(output, html, html.getLiteral(), marks);
                        }
                    }
                }
                default -> inline(child, output, marks, depth);
            }
        }

        private String label(Node node, int depth) {
            if (depth > 40) {
                throw new ArticleFailure(LIMIT_EXCEEDED);
            }
            StringBuilder text = new StringBuilder();
            for (Node child = node.getFirstChild(); child != null; child = child.getNext()) {
                if (child instanceof Text literal) {
                    text.append(literal.getLiteral());
                } else if (child instanceof Code code) {
                    text.append(code.getLiteral());
                } else {
                    text.append(label(child, depth + 1));
                }
            }
            return text.toString();
        }

        private void inlineSource(ArrayNode output, Node source, String fallback, List<ObjectNode> marks) {
            String raw = diagnostics.sourceText(source);
            if (raw.isEmpty()) {
                raw = fallback;
            }
            if (!raw.isEmpty()) {
                output.add(text(raw, marks));
            }
        }

        private ObjectNode htmlImage(Node source, String html) {
            Element tag = singleHtmlImage(html);
            if (tag == null) {
                warnings.add("HTML 标记以文本导入。");
                diagnostics.issue(COMPATIBLE, "HTML_AS_TEXT", source, "此 HTML 片段将保留为可编辑原文。", null);
                return null;
            }
            ObjectNode image = attachment(source, tag.attr("src"), tag.attr("alt"), true);
            if (image == null) {
                return null;
            }
            imageTitle(image, tag.attr("title"));
            ObjectNode attrs = (ObjectNode) image.path("attrs");
            boolean defaultLayout = tag.hasAttr("style");
            for (String dimension : List.of("width", "height")) {
                if (!tag.hasAttr(dimension)) {
                    continue;
                }
                String value = tag.attr(dimension).trim();
                if (value.matches("[1-9][0-9]{0,4}")) {
                    attrs.put(dimension, Integer.parseInt(value));
                } else {
                    defaultLayout = true;
                }
            }
            diagnostics.issue(defaultLayout ? COMPATIBLE : REPAIRED, "HTML_IMAGE", source,
                    defaultLayout ? "图片已转换，部分 HTML 样式将使用正文默认显示。" : "已将 HTML 图片转换为正文图片。",
                    tag.attr("src"));
            return image;
        }

        private Element singleHtmlImage(String html) {
            if (!html.stripLeading().matches("(?is)^<img[\\s/>].*")) {
                return null;
            }
            Element body = Jsoup.parseBodyFragment(html).body();
            if (body.childrenSize() != 1 || body.childNodes().stream().anyMatch(child -> !(child instanceof Element)
                    && !(child instanceof org.jsoup.nodes.TextNode text && text.isBlank()))) {
                return null;
            }
            Element tag = body.child(0);
            if (!tag.normalName().equals("img") || !tag.hasAttr("src")) {
                return null;
            }
            URI src = uri(tag.attr("src"));
            if (src == null || src.isAbsolute() || src.getRawAuthority() != null) {
                return null;
            }
            return tag.attributes().asList().stream().allMatch(attr -> Set.of("src", "alt", "title", "width", "height", "style")
                    .contains(attr.getKey())) ? tag : null;
        }

        private void imageTitle(ObjectNode node, String title) {
            if ("image".equals(node.path("type").asString()) && title != null && !title.isEmpty()) {
                ((ObjectNode) node.path("attrs")).put("title", title);
            }
        }

        private ObjectNode attachment(Node source, String href, String label, boolean image) {
            URI uri = uri(href);
            if (uri == null) {
                diagnostics.issue(COMPATIBLE, "INVALID_LINK", source, "引用地址无效，将保留原文。", href);
                return null;
            }
            if (uri.isAbsolute() || uri.getRawAuthority() != null) {
                if (image && "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null) {
                    ObjectNode node = block("image");
                    ((ObjectNode) node.get("attrs")).put("src", uri.toASCIIString()).put("alt", label);
                    return node;
                }
                if (image || uri.getHost() == null || uri.getUserInfo() != null
                        || !Set.of("https", "http").contains(Objects.toString(uri.getScheme(), "").toLowerCase(Locale.ROOT))) {
                    diagnostics.issue(COMPATIBLE, "UNSUPPORTED_LINK", source, "此链接地址将保留为原文。", href);
                }
                return null;
            }
            if (href.startsWith("#") && !image) {
                return null;
            }
            String relative = uri.getPath();
            if (relative == null || relative.isBlank() || relative.startsWith("/") || relative.indexOf('\\') >= 0) {
                diagnostics.issue(COMPATIBLE, "INVALID_RELATIVE_LINK", source, "请使用 ZIP 内的相对路径，此引用将保留原文。", href);
                return null;
            }
            Path directory = Path.of(document).getParent();
            String path = (directory == null ? Path.of(relative) : directory.resolve(relative)).normalize().toString();
            if (!validPath(path)) {
                diagnostics.issue(COMPATIBLE, "OUTSIDE_ZIP_LINK", source, "引用无法在 ZIP 内解析，将保留原文。", href);
                return null;
            }
            if (isMarkdown(path)) {
                warnings.add("指向其他 Markdown 文件的相对链接以文本保留。");
                diagnostics.issue(COMPATIBLE, "CROSS_DOCUMENT_LINK", source, "指向其他 Markdown 文件的链接将保留原文。", href);
                return null;
            }
            Path file = entries.get(path);
            if (file == null) {
                warnings.add("部分相对链接在压缩包中没有对应文件。");
                diagnostics.issue(COMPATIBLE, "MISSING_RESOURCE", source, "ZIP 中找不到引用文件，将保留原文。", href);
                return null;
            }
            if (image && !ArticleAttachmentService.mediaTypeForName(Path.of(path).getFileName().toString()).startsWith("image/")) {
                diagnostics.issue(COMPATIBLE, "UNSUPPORTED_IMAGE", source, "图片格式不支持作为正文图片，将保留原文。", href);
                return null;
            }
            Asset asset;
            try {
                ArticleFailure prior = invalidAssets.get(path);
                if (prior != null) {
                    throw prior;
                }
                asset = assets.computeIfAbsent(path, key -> asset(key, file));
            } catch (ArticleFailure failure) {
                if (failure.code() == AUTHORITY_UNAVAILABLE) {
                    throw failure;
                }
                invalidAssets.put(path, failure);
                diagnostics.issue(COMPATIBLE, failure.code().name(), source, failure.getMessage() + " 此引用将保留原文。", href);
                return null;
            }
            String type = mediaNode(asset.mediaType());
            ObjectNode output = block(type);
            ObjectNode attrs = (ObjectNode) output.get("attrs");
            attrs.put("attachmentId", asset.id());
            if (type.equals("image")) {
                attrs.put("alt", label.isEmpty() ? asset.name() : label);
            }
            if (type.equals("fileAttachment")) {
                attrs.put("name", asset.name());
            }
            return output;
        }
    }

    private static Asset asset(String path, Path file) {
        String name = Path.of(path).getFileName().toString();
        String mediaType = ArticleAttachmentService.mediaTypeForName(name);
        try {
            byte[] payload = Files.readAllBytes(file);
            String digest = ArticleAnchors.digest(payload);
            try {
                ArticleAttachmentService.validateManifest(name, mediaType, payload.length, digest);
            } catch (IllegalArgumentException failure) {
                throw ArticleFailure.withReason(INVALID_DOCUMENT, "附件为空或文件名称无效。");
            }
            ArticleAttachmentService.inspect(mediaType, payload);
            return new Asset(UUID.randomUUID().toString(), name, mediaType, payload.length, digest, file, path);
        } catch (IOException failure) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
    }

    static String mediaNode(String mediaType) {
        return switch (mediaType.substring(0, mediaType.indexOf('/'))) {
            case "image" -> "image";
            case "audio" -> "audio";
            case "video" -> "video";
            default -> "fileAttachment";
        };
    }

    private static URI uri(String text) {
        try {
            return URI.create(text.replace(" ", "%20"));
        } catch (IllegalArgumentException failure) {
            return null;
        }
    }

    private static ObjectNode code(String value, String language) {
        ObjectNode node = block("codeBlock");
        if (language != null && language.matches("[A-Za-z0-9_+-]{1,40}")) {
            ((ObjectNode) node.get("attrs")).put("language", language);
        }
        if (!value.isEmpty()) {
            node.putArray("content").add(text(value, List.of()));
        }
        return node;
    }

    private static List<ObjectNode> append(List<ObjectNode> marks, ObjectNode mark) {
        List<ObjectNode> result = new ArrayList<>(marks);
        if (result.stream().noneMatch(item -> item.get("type").equals(mark.get("type")))) {
            result.add(mark);
        }
        return result;
    }

    private static ObjectNode text(String text, List<ObjectNode> marks) {
        ObjectNode node = node("text").put("text", text);
        if (!marks.isEmpty()) {
            marks.forEach(node.putArray("marks")::add);
        }
        return node;
    }

    private static ObjectNode block(String type) {
        ObjectNode node = node(type);
        node.putObject("attrs").put("nodeId", UUID.randomUUID().toString());
        return node;
    }

    private static ObjectNode node(String type) {
        return JSON.createObjectNode().put("type", type);
    }
}
