package com.arte.article.application;

import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.utils.platform.PlatformChecks;
import org.commonmark.node.*;
import org.commonmark.parser.Parser;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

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

    private static final Parser MARKDOWN = Parser.builder().build();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_ENTRIES = 256;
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

    public record Asset(String id, String name, String mediaType, long size, String digest, Path file) {
        public InputStream open() {
            try {
                return Files.newInputStream(file);
            } catch (IOException failure) {
                throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
            }
        }
    }

    public record Parsed(List<Document> documents, List<Asset> assets, List<String> warnings) {
    }

    // The directory belongs to this upload. ZIP entry names are only used for resolving references.
    static Parsed parse(Path archive, Path directory, ArticleDocumentCodec codec, boolean foldersEnabled,
                        long expandedLimit) throws IOException {
        try {
            Map<String, Path> entries = entries(archive, directory, expandedLimit);
            List<String> markdown = entries.keySet().stream().filter(ArticleMarkdownArchive::isMarkdown).sorted().toList();
            if (markdown.isEmpty()) throw new ArticleFailure(INVALID_DOCUMENT);
            if (markdown.size() > MAX_ARTICLES) throw new ArticleFailure(LIMIT_EXCEEDED);
            Map<String, Asset> assets = new LinkedHashMap<>();
            Set<String> folders = new HashSet<>();
            Set<String> warnings = new LinkedHashSet<>();
            List<Document> documents = new ArrayList<>();
            for (String path : markdown) {
                List<String> parts = List.of(path.split("/"));
                List<String> parent = parts.subList(0, parts.size() - 1);
                if (!parent.isEmpty() && !foldersEnabled) throw new ArticleFailure(CAPABILITY_NOT_READY);
                parent.forEach(PlatformChecks::name);
                for (int count = 1; count <= parent.size(); count++) {
                    folders.add(String.join("/", parent.subList(0, count)));
                }
                if (parent.size() > 16 || folders.size() > MAX_FOLDERS) throw new ArticleFailure(LIMIT_EXCEEDED);
                String name = parts.getLast();
                String title = name.substring(0, name.lastIndexOf('.')).strip();
                if (title.length() > 500) throw new ArticleFailure(INVALID_DOCUMENT);
                Path file = entries.get(path);
                String source = ArticleFileExchangeService.decode(Files.readAllBytes(file));
                if (source.startsWith("\uFEFF")) source = source.substring(1);
                Converter converter = new Converter(path, entries, assets, warnings);
                ArrayNode content = converter.blocks(MARKDOWN.parse(source), 0);
                if (content.isEmpty()) content.add(block("paragraph"));
                ObjectNode doc = node("doc");
                doc.set("content", content);
                String canonical = codec.validate(new DocumentInput(SCHEMA_VERSION, doc.toString())).json();
                ArticleFileExchangeService.zipAttachmentIds(canonical);
                Files.writeString(file, canonical);
                documents.add(new Document(path, parent, title.isEmpty() ? "导入文章" : title, file));
            }
            for (var entry : entries.entrySet()) {
                if (!isMarkdown(entry.getKey()) && !assets.containsKey(entry.getKey())) {
                    Files.delete(entry.getValue());
                }
            }
            return new Parsed(List.copyOf(documents), List.copyOf(assets.values()), List.copyOf(warnings));
        } catch (ZipException | EOFException | IllegalArgumentException failure) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
    }

    private static Map<String, Path> entries(Path archive, Path directory, long remaining) throws IOException {
        Map<String, Path> files = new HashMap<>();
        Set<String> names = new HashSet<>();
        byte[] buffer = new byte[64 * 1024];
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                String name = entry.getName();
                if (entry.isDirectory() && name.endsWith("/")) name = name.substring(0, name.length() - 1);
                if (names.size() >= MAX_ENTRIES || !names.add(name) || !validPath(name)) {
                    throw new ArticleFailure(INVALID_DOCUMENT);
                }
                long entryLimit = entry.isDirectory() ? 0
                        : isMarkdown(name) ? MAX_MARKDOWN_BYTES : ArticleAttachmentService.INLINE_BYTES;
                boolean keep = !entry.isDirectory() && !name.startsWith("__MACOSX/")
                        && !name.endsWith("/.DS_Store") && !name.equals(".DS_Store");
                Path file = directory.resolve("entry-" + names.size());
                try (OutputStream output = keep ? Files.newOutputStream(file) : OutputStream.nullOutputStream()) {
                    remaining -= extract(zip, output, buffer, entryLimit, remaining);
                }
                if (keep) files.put(name, file);
            }
        }
        return files;
    }

    private static long extract(ZipInputStream zip, OutputStream output, byte[] buffer, long entryLimit, long remaining) throws IOException {
        long limit = Math.min(entryLimit, remaining);
        long size = 0;
        int read;
        while ((read = zip.read(buffer, 0, (int) Math.min(buffer.length, limit - size + 1))) != -1) {
            size += read;
            if (size > limit) {
                throw new ArticleFailure(remaining <= entryLimit
                        ? MARKDOWN_ARCHIVE_EXPANDED_LIMIT : LIMIT_EXCEEDED);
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
                             Set<String> warnings) {

        ArrayNode blocks(Node parent, int depth) {
            if (depth > 40) throw new ArticleFailure(LIMIT_EXCEEDED);
            ArrayNode result = JSON.createArrayNode();
            for (Node child = parent.getFirstChild(); child != null; child = child.getNext()) {
                switch (child) {
                    case Paragraph paragraph -> textBlocks(result, paragraph, 0, depth);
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
                        warnings.add("HTML 标记以文本导入。");
                        result.add(block("paragraph").set("content", JSON.createArrayNode().add(text(html.getLiteral(), List.of()))));
                    }
                    default -> {
                    }
                }
            }
            return result;
        }

        private ObjectNode container(String type, Node source, int depth) {
            ArrayNode children = blocks(source, depth + 1);
            if (type.equals("listItem") && (children.isEmpty() || !children.get(0).path("type").asString().equals("paragraph"))) {
                children.insert(0, block("paragraph"));
            } else if (type.equals("blockquote") && children.isEmpty()) {
                children.add(block("paragraph"));
            }
            return block(type).set("content", children);
        }

        private void textBlocks(ArrayNode result, Node source, int headingLevel, int depth) {
            ArrayNode mixed = JSON.createArrayNode();
            inline(source, mixed, List.of(), depth + 1);
            ArrayNode text = JSON.createArrayNode();
            int level = headingLevel;
            for (var entry : mixed) {
                String type = entry.path("type").asString();
                if (type.equals("text") || type.equals("hardBreak")) {
                    text.add(entry);
                } else {
                    if (!text.isEmpty()) result.add(textBlock(text, level));
                    result.add(entry);
                    text = JSON.createArrayNode();
                    level = 0;
                }
            }
            if (!text.isEmpty() || mixed.isEmpty() && headingLevel > 0) result.add(textBlock(text, level));
        }

        private ObjectNode textBlock(ArrayNode text, int level) {
            ObjectNode result = block(level > 0 ? "heading" : "paragraph");
            if (level > 0) ((ObjectNode) result.get("attrs")).put("level", level);
            return result.set("content", text);
        }

        private void inline(Node parent, ArrayNode output, List<ObjectNode> marks, int depth) {
            if (depth > 40) throw new ArticleFailure(LIMIT_EXCEEDED);
            for (Node child = parent.getFirstChild(); child != null; child = child.getNext()) {
                inlineNode(child, output, marks, depth + 1);
            }
        }

        private void inlineNode(Node child, ArrayNode output, List<ObjectNode> marks, int depth) {
            switch (child) {
                case Text text -> output.add(text(text.getLiteral(), marks));
                case Code code -> {
                    if (!code.getLiteral().isEmpty()) output.add(text(code.getLiteral(), List.of(node("code"))));
                }
                case SoftLineBreak ignored -> output.add(text(" ", marks));
                case HardLineBreak ignored -> output.add(node("hardBreak"));
                case StrongEmphasis strong -> inline(strong, output, append(marks, node("bold")), depth);
                case Emphasis emphasis -> inline(emphasis, output, append(marks, node("italic")), depth);
                case Link link -> {
                    ObjectNode file = attachment(link.getDestination(), label(link, depth), false);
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
                        output.add(text("[" + label(link, depth) + "](" + link.getDestination() + ")", marks));
                    }
                }
                case Image image -> {
                    String label = label(image, depth);
                    ObjectNode file = attachment(image.getDestination(), label, true);
                    output.add(file == null ? text("![" + label + "](" + image.getDestination() + ")", marks) : file);
                }
                case HtmlInline html -> {
                    warnings.add("HTML 标记以文本导入。");
                    output.add(text(html.getLiteral(), marks));
                }
                default -> inline(child, output, marks, depth);
            }
        }

        private String label(Node node, int depth) {
            if (depth > 40) throw new ArticleFailure(LIMIT_EXCEEDED);
            StringBuilder text = new StringBuilder();
            for (Node child = node.getFirstChild(); child != null; child = child.getNext()) {
                if (child instanceof Text literal) text.append(literal.getLiteral());
                else if (child instanceof Code code) text.append(code.getLiteral());
                else text.append(label(child, depth + 1));
            }
            return text.toString();
        }

        private ObjectNode attachment(String href, String label, boolean image) {
            URI uri = uri(href);
            if (uri == null) return null;
            if (uri.isAbsolute() || uri.getRawAuthority() != null) {
                if (image && "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null) {
                    ObjectNode node = block("image");
                    ((ObjectNode) node.get("attrs")).put("src", uri.toASCIIString()).put("alt", label);
                    return node;
                }
                return null;
            }
            String relative = uri.getPath();
            if (relative == null || relative.isBlank() || relative.startsWith("/") || relative.indexOf('\\') >= 0)
                return null;
            Path directory = Path.of(document).getParent();
            String path = (directory == null ? Path.of(relative) : directory.resolve(relative)).normalize().toString();
            if (!validPath(path)) return null;
            if (isMarkdown(path)) {
                warnings.add("指向其他 Markdown 文件的相对链接以文本保留。");
                return null;
            }
            Path file = entries.get(path);
            if (file == null) {
                warnings.add("部分相对链接在压缩包中没有对应文件。");
                return null;
            }
            Asset asset = assets.computeIfAbsent(path, key -> asset(key, file));
            String type = mediaNode(asset.mediaType());
            ObjectNode output = block(type);
            ObjectNode attrs = (ObjectNode) output.get("attrs");
            attrs.put("attachmentId", asset.id());
            if (type.equals("image")) attrs.put("alt", label.isEmpty() ? asset.name() : label);
            if (type.equals("fileAttachment")) attrs.put("name", asset.name());
            return output;
        }
    }

    private static Asset asset(String path, Path file) {
        String name = Path.of(path).getFileName().toString();
        String mediaType = ArticleAttachmentService.mediaTypeForName(name);
        try {
            byte[] payload = Files.readAllBytes(file);
            String digest = ArticleAnchors.digest(payload);
            ArticleAttachmentService.validateManifest(name, mediaType, payload.length, digest);
            ArticleAttachmentService.inspect(mediaType, payload);
            return new Asset(UUID.randomUUID().toString(), name, mediaType, payload.length, digest, file);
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
        if (!value.isEmpty()) node.putArray("content").add(text(value, List.of()));
        return node;
    }

    private static List<ObjectNode> append(List<ObjectNode> marks, ObjectNode mark) {
        List<ObjectNode> result = new ArrayList<>(marks);
        if (result.stream().noneMatch(item -> item.get("type").equals(mark.get("type")))) result.add(mark);
        return result;
    }

    private static ObjectNode text(String text, List<ObjectNode> marks) {
        ObjectNode node = node("text").put("text", text);
        if (!marks.isEmpty()) marks.forEach(node.putArray("marks")::add);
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
