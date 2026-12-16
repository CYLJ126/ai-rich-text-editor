package com.arte.article.application;

import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.pojo.ArticleContentLimits;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.arte.article.contract.ArticleErrorCode.CAPABILITY_NOT_READY;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;

/**
 * 校验并规范化文章正文结构。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 20:44 ✾
 */
public final class ArticleDocumentCodec {

    /**
     * 通过结构校验的规范化文章正文。
     *
     * @param json      提交的正文 JSON 结构
     * @param digest    内容或原操作的校验摘要
     * @param plainText 从正文提取的纯文本
     */
    public record Document(String json, String digest, String plainText, String schemaVersion) {
        public Document(String json, String digest, String plainText) {
            this(json, digest, plainText, ArticleContracts.SCHEMA_VERSION);
        }
    }

    /**
     * 写入修订时固定的标题和元数据。
     *
     * @param title 文章标题或目标副本标题
     * @param metadata 文章标题之外的元数据
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 23:20 ✾
     */
    public record MetadataSnapshot(String title, Metadata metadata) {
    }

    /** 统计正式修订正文中去除空白后的 Unicode 码点数。 */
    public static int characterCount(String plainText) {
        return plainText == null ? 0 : (int) plainText.codePoints()
                .filter(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c)).count();
    }

    public static String writeRevisionMetadata(String title, Metadata metadata) {
        return REVISION_METADATA_JSON.writeValueAsString(new MetadataSnapshot(title, metadata));
    }

    public static MetadataSnapshot readRevisionMetadata(String value) {
        JsonNode node = REVISION_METADATA_JSON.readTree(value);
        if (node.isString()) {
            node = REVISION_METADATA_JSON.readTree(node.asString()); // H2 JSON text binding
        }
        return REVISION_METADATA_JSON.treeToValue(node, MetadataSnapshot.class);
    }

    private static final JsonMapper REVISION_METADATA_JSON = JsonMapper.builder().build();
    public static final String DIGEST_VERSION = "article-json-sha256-v1";
    public static final String CONVERTER_VERSION = "article-text-v1";
    private static final Pattern CONTENT_TERM = Pattern.compile("(\\([^)]*\\)|[a-zA-Z]+)([+*]?)");
    private static final Pattern STABLE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Set<String> NODE_KEYS = Set.of("type", "attrs", "content", "text", "marks");
    private static final Set<String> MARK_KEYS = Set.of("type", "attrs");
    private static final Map<String, JsonNode> RETIRED_CANVAS_DEFAULTS = Map.of(
            "aiConversationId", JsonNodeFactory.instance.stringNode(""),
            "aiModelId", JsonNodeFactory.instance.numberNode(0),
            "aiModelName", JsonNodeFactory.instance.stringNode(""));
    private final ArticleContentLimits limits;
    private final JsonMapper json = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(256).maxNumberLength(128).build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private final JsonNode schema;
    private final boolean attachmentEnabled;

    public ArticleDocumentCodec(ArticleContentLimits limits) {
        this(limits, false);
    }

    public ArticleDocumentCodec(ArticleContentLimits limits, boolean attachmentEnabled) {
        this.limits = limits;
        this.attachmentEnabled = attachmentEnabled;
        try (InputStream stream = getClass().getResourceAsStream("/com/arte/article/contract/article-schema-v1.json")) {
            if (stream == null) {
                throw new IllegalStateException("Missing article schema");
            }
            schema = json.readTree(stream);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load article schema", e);
        }
    }

    public Document validate(DocumentInput input) {
        byte[] supplied = input.canonicalJson().getBytes(StandardCharsets.UTF_8);
        if (supplied.length > limits.maxUtf8Bytes()) {
            throw ArticleFailure.withReason(LIMIT_EXCEEDED, "正文为 " + supplied.length + " 字节，上限为 "
                    + limits.maxUtf8Bytes() + " 字节。");
        }
        JsonNode root;
        try {
            root = json.readTree(input.canonicalJson());
        } catch (tools.jackson.core.JacksonException e) {
            throw ArticleFailure.invalidDocument(List.of(), "正文数据格式不正确，请重新复制有问题的内容后再保存。");
        }
        if (root == null || !"doc".equals(root.path("type").asString())) {
            throw ArticleFailure.invalidDocument(List.of(), "正文缺少有效的文档结构。");
        }
        Validation validation = new Validation(ArticleContracts.CANVAS_SCHEMA_VERSION.equals(input.schemaVersion()));
        validation.node(root, 1, false);
        StringBuilder output = new StringBuilder();
        canonical(root, output);
        String canonicalJson = output.toString();
        byte[] bytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > limits.maxUtf8Bytes()) {
            throw ArticleFailure.withReason(LIMIT_EXCEEDED, "转换后的正文为 " + bytes.length + " 字节，上限为 "
                    + limits.maxUtf8Bytes() + " 字节。");
        }
        try {
            return new Document(canonicalJson, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                    validation.plain.toString().stripTrailing(), input.schemaVersion());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 为同空间副本创建独立的块标识，保留原正文结构。
     */
    public Document copy(DocumentInput input) {
        Document original = validate(input);
        JsonNode root = json.readTree(original.json());
        renewNodeIds(root);
        return validate(new DocumentInput(input.schemaVersion(), root.toString()));
    }

    /**
     * 递归为节点创建独立的块标识 UUID。
     *
     * @param node 节点
     */
    private void renewNodeIds(JsonNode node) {
        if (node.path("attrs") instanceof ObjectNode attrs && attrs.has("nodeId")) {
            attrs.put("nodeId", UUID.randomUUID().toString());
        }
        for (JsonNode child : node.path("content")) {
            renewNodeIds(child);
        }
    }

    /**
     * 校验正文时累计节点数量并检查节点标识。
     */
    private final class Validation {
        private final boolean versionedCanvas;
        final Set<String> ids = new HashSet<>();
        final List<Integer> path = new ArrayList<>();
        final StringBuilder plain = new StringBuilder();
        int count;

        Validation(boolean versionedCanvas) {
            this.versionedCanvas = versionedCanvas;
        }

        void node(JsonNode input, int depth, boolean allowMarks) {
            if (++count > limits.maxNodes()) {
                throw ArticleFailure.withReason(LIMIT_EXCEEDED, "正文节点超过 " + limits.maxNodes() + " 个。");
            }
            if (depth > limits.maxDepth()) {
                throw ArticleFailure.withReason(LIMIT_EXCEEDED, "正文嵌套超过 " + limits.maxDepth() + " 层。");
            }
            fields(input, NODE_KEYS, () -> issue("此处包含不支持的内容结构，请重新粘贴这一块。"));
            ObjectNode node = (ObjectNode) input;
            String type = string(node.path("type"), () -> issue("此处缺少内容类型，请重新粘贴这一块。"));
            JsonNode spec = schema.path("nodes").path(type);
            if (spec.isMissingNode() || ("doc".equals(type) && depth != 1)) {
                throw issue("此处的内容类型不受支持，请重新插入这一块。");
            }
            String label = nodeLabel(type);
            if ("canvasBlock".equals(type) && node.path("attrs") instanceof ObjectNode attrs) {
                // 旧修订中的空占位属性可在下次写入时清除，画布内容和版本引用继续正常校验。
                RETIRED_CANVAS_DEFAULTS.forEach((key, value) -> {
                    if (value.equals(attrs.get(key))) {
                        attrs.remove(key);
                    }
                });
                var canvas = attrs.remove("canvasId");
                var version = attrs.remove("canvasVersionId");
                boolean fixed = canvas != null && !canvas.isNull() || version != null && !version.isNull();
                if (fixed) {
                    if (!versionedCanvas || canvas == null || version == null
                            || !canvas.isString() || !version.isString()
                            || !STABLE_ID.matcher(canvas.asString()).matches()
                            || !STABLE_ID.matcher(version.asString()).matches()
                            || !Set.of("drawio", "mindmap", "whiteboard").contains(attrs.path("canvasType").asString(""))
                            || !attrs.path("data").asString("").isEmpty() || !attrs.path("sourceUrl").asString("").isEmpty()
                            || !attrs.path("preview").asString("").isEmpty()) {
                        throw issue("画布版本引用无效，请重新插入画布。");
                    }
                    attrs(node, spec, label);
                    ((ObjectNode) node.path("attrs")).set("canvasId", canvas).set("canvasVersionId", version);
                } else {
                    attrs(node, spec, label);
                }
            } else {
                attrs(node, spec, label);
            }
            if ("fileAttachment".equals(type)) {
                JsonNode file = node.path("attrs");
                String name = string(file.path("name"), () -> issue("附件名称无效，请重新插入附件。"));
                if (!file.hasNonNull("attachmentId") || name.isBlank() || name.length() > 200
                        || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                        || name.chars().anyMatch(Character::isISOControl)) {
                    throw issue("附件名称或引用无效，请重新插入附件。");
                }
                plain.append(name);
            }
            if ("text".equals(type)) {
                String text = string(node.path("text"), () -> issue("文字内容格式无效，请重新粘贴这段文字。"));
                if (text.isEmpty()) {
                    throw issue("此处包含空的文字节点，请删除后重新粘贴。");
                }
                plain.append(text);
            } else if (node.has("text")) {
                throw issue(label + "包含不支持的文字内容，请重新粘贴这一块。");
            }
            if (node.has("marks")) {
                if (!node.path("marks").isArray()) {
                    throw issue(label + "的文字格式无效，请清除该处格式后重试。");
                }
                HashSet<String> names = new HashSet<String>();
                for (JsonNode mark : node.path("marks")) {
                    Supplier<ArticleFailure> invalidMark = () -> issue("此处的文字格式不受支持，请清除格式后重试。");
                    fields(mark, MARK_KEYS, invalidMark);
                    String name = string(mark.path("type"), invalidMark);
                    JsonNode markSpec = schema.path("marks").path(name);
                    if (!allowMarks || !spec.path("inline").asBoolean(false)
                            || markSpec.isMissingNode() || !names.add(name)) {
                        throw invalidMark.get();
                    }
                    attrs((ObjectNode) mark, markSpec, "link".equals(name) ? "超链接" : "文字格式");
                }
                if (names.contains("code") && names.size() > 1) {
                    throw issue("行内代码叠加了其他文字格式，请清除该处格式后重试。");
                }
                if (names.isEmpty()) {
                    node.remove("marks");
                }
            }
            if (node.has("content") && !node.path("content").isArray()) {
                throw issue(label + "的内部结构无效，请重新插入这一块。");
            }
            ArrayNode children = node.has("content") ? (ArrayNode) node.path("content") : json.createArrayNode();
            int mismatch = firstChildMismatch(children, spec.path("content").asString(""));
            if (mismatch >= 0) {
                if (mismatch < children.size()) path.add(mismatch + 1);
                throw issue(label + "中存在不支持的内容或排列顺序，请调整这一块的结构。");
            }
            if (children.isEmpty()) {
                node.remove("content");
            }
            boolean childMarks = !"".equals(spec.path("marks").asString(null))
                    && spec.path("content").asString("").equals("inline*");
            for (int i = 0; i < children.size(); i++) {
                path.add(i + 1);
                node(children.get(i), depth + 1, childMarks);
                path.removeLast();
            }
            if ("hardBreak".equals(type) || Arrays.asList(spec.path("group").asString("").split(" ")).contains("block")) {
                plain.append('\n');
            }
        }

        ArticleFailure issue(String reason) {
            return ArticleFailure.invalidDocument(path, reason);
        }

        void attrs(ObjectNode item, JsonNode spec, String label) {
            JsonNode definitions = spec.path("attrs");
            if (item.has("attrs") && !item.path("attrs").isObject()) {
                throw issue(label + "的属性格式无效，请重新插入这一块。");
            }
            ObjectNode attrs = item.has("attrs") ? (ObjectNode) item.path("attrs") : json.createObjectNode();
            for (String key : attrs.propertyNames()) {
                if (!definitions.has(key)) {
                    throw issue(label + "带有不支持的属性，请清除格式或重新插入。");
                }
            }
            for (Map.Entry<String, JsonNode> entry : definitions.properties()) {
                String name = entry.getKey();
                JsonNode rule = entry.getValue();
                if (!attrs.has(name)) {
                    if (!rule.has("default")) {
                        continue;
                    }
                    attrs.set(name, rule.get("default"));
                }
                JsonNode value = attrs.get(name);
                String valueType = rule.path("valueType").asString();
                Supplier<ArticleFailure> invalidValue = () -> issue(attributeIssue(label, name, valueType));
                if ("nodeId".equals(name)) {
                    if (value.isNull()) {
                        throw invalidValue.get();
                    }
                    if (!ids.add(string(value, invalidValue))) {
                        throw issue(label + "的块标识与前面的内容重复，请剪切该块后重新粘贴。");
                    }
                }
                if (value.isNull() && rule.path("nullable").asBoolean(false)) {
                    continue;
                }
                if (rule.path("defaultOnly").asBoolean(false) && !value.equals(rule.get("default"))) {
                    throw invalidValue.get();
                }
                validateAttribute(name, value, valueType, invalidValue);
            }
            if (attrs.isEmpty()) {
                item.remove("attrs");
            } else {
                item.set("attrs", attrs);
            }
        }
    }

    private int firstChildMismatch(ArrayNode children, String expression) {
        Matcher terms = CONTENT_TERM.matcher(expression);
        int offset = 0;
        while (terms.find()) {
            String[] choices = terms.group(1).replace("(", "").replace(")", "").split("\\s*\\|\\s*");
            String repeat = terms.group(2);
            int start = offset;
            while (offset < children.size() && matches(children.get(offset).path("type").asString(), choices)) {
                offset++;
                if (repeat.isEmpty()) {
                    break;
                }
            }
            if (offset == start && !repeat.equals("*")) {
                return offset;
            }
        }
        return offset == children.size() ? -1 : offset;
    }

    private boolean matches(String type, String[] choices) {
        String groups = schema.path("nodes").path(type).path("group").asString("");
        return Arrays.stream(choices).anyMatch(choice -> choice.equals(type)
                || Arrays.asList(groups.split(" ")).contains(choice));
    }

    private void validateAttribute(String name, JsonNode value, String type, Supplier<ArticleFailure> invalid) {
        switch (type) {
            case "boolean" -> {
                if (!value.isBoolean()) {
                    throw invalid.get();
                }
            }
            case "integer", "positiveInteger", "nonnegativeInteger" -> {
                if (!value.isIntegralNumber() || !value.canConvertToInt()) {
                    throw invalid.get();
                }
                int number = value.asInt();
                if ((type.equals("positiveInteger") && number <= 0) || (type.equals("nonnegativeInteger") && number < 0)
                        || (name.equals("level") && (number < 1 || number > 6))
                        || ((name.equals("colspan") || name.equals("rowspan")) && (number < 1 || number > 1000))) {
                    throw invalid.get();
                }
            }
            case "positiveInteger[]" -> {
                if (!value.isArray() || value.size() > 1000) {
                    throw invalid.get();
                }
                for (JsonNode cell : value) {
                    validateAttribute(name, cell, "positiveInteger", invalid);
                }
            }
            case "decimal" -> {
                if (!value.isNumber() || value.asDouble() < 0 || value.asDouble() > 100
                        || Math.abs((long) value.decimalValue().scale()) > 128) {
                    throw invalid.get();
                }
            }
            case "stableId" -> {
                if (!STABLE_ID.matcher(string(value, invalid)).matches()) {
                    throw invalid.get();
                }
                if (name.equals("attachmentId") && !attachmentEnabled) {
                    throw new ArticleFailure(CAPABILITY_NOT_READY);
                }
            }
            case "linkUrl", "mediaUrl" -> {
                if (!validUrl(string(value, invalid), type.equals("linkUrl"))) throw invalid.get();
            }
            case "imageAlignment" -> {
                if (!Set.of("left", "center", "right").contains(string(value, invalid))) throw invalid.get();
            }
            case "canvasData", "canvasPreview" -> {
                String data = string(value, invalid);
                // Canvas data may be saved before rendering. Active markup and embedded URLs are excluded.
                if (data.indexOf('<') >= 0 || data.indexOf('>') >= 0 || type.equals("canvasPreview") && !data.isEmpty()) {
                    throw invalid.get();
                }
            }
            case "string" -> {
                String text = string(value, invalid);
                if (Set.of("fontFamily", "fontSize", "color", "backgroundColor", "lineHeight", "textAlign",
                        "align", "verticalAlign", "aspectRatio").contains(name)
                        && !text.matches("[\\p{L}\\p{N} _.,#%()/'\"+-]{0,160}")) {
                    throw invalid.get();
                }
                if (name.equals("target") && !Set.of("_blank", "_self").contains(text)) {
                    throw invalid.get();
                }
                if (name.equals("rel") && !text.equals("noopener noreferrer nofollow")) {
                    throw invalid.get();
                }
            }
            default -> throw new IllegalStateException("Unknown article attribute type");
        }
    }

    private static boolean validUrl(String value, boolean link) {
        if (value.isEmpty()) {
            return true;
        }
        if (!value.equals(value.strip()) || value.indexOf('\\') >= 0
                || value.chars().anyMatch(Character::isISOControl)) {
            return false;
        }
        try {
            URI uri = URI.create(value);
            if (link && !uri.isAbsolute() && !value.startsWith("//")
                    && (value.startsWith("#") || value.startsWith("/") && !value.startsWith("/arte/"))) {
                return true;
            }
            return uri.getHost() != null && uri.getUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || link && "http".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void canonical(JsonNode value, StringBuilder out) {
        if (value.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<String, JsonNode>();
            value.properties().forEach(e -> sorted.put(e.getKey(), e.getValue()));
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonNode> entry : sorted.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                out.append(json.writeValueAsString(entry.getKey())).append(':');
                canonical(entry.getValue(), out);
            }
            out.append('}');
        } else if (value.isArray()) {
            out.append('[');
            boolean first = true;
            for (JsonNode item : value) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                canonical(item, out);
            }
            out.append(']');
        } else if (value.isNumber()) {
            out.append(value.decimalValue().stripTrailingZeros().toPlainString());
        } else {
            out.append(json.writeValueAsString(value));
        }
    }

    private static void fields(JsonNode value, Set<String> allowed, Supplier<ArticleFailure> invalid) {
        if (!value.isObject()) {
            throw invalid.get();
        }
        for (String key : value.propertyNames()) {
            if (!allowed.contains(key)) {
                throw invalid.get();
            }
        }
    }

    private static String string(JsonNode value, Supplier<ArticleFailure> invalid) {
        if (!value.isString()) {
            throw invalid.get();
        }
        String text = value.asString();
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw invalid.get();
        }
        return text;
    }

    private static String nodeLabel(String type) {
        return switch (type) {
            case "doc" -> "正文";
            case "heading" -> "标题";
            case "paragraph" -> "段落";
            case "text" -> "文字";
            case "image" -> "图片";
            case "audio" -> "音频";
            case "video", "youtube" -> "视频";
            case "fileAttachment" -> "附件";
            case "table", "tableRow", "tableCell", "tableHeader" -> "表格";
            case "orderedList", "bulletList", "taskList", "listItem", "taskItem" -> "列表";
            case "codeBlock" -> "代码块";
            case "canvasBlock" -> "画布";
            default -> "内容块";
        };
    }

    private static String attributeIssue(String label, String name, String valueType) {
        if ("mediaUrl".equals(valueType)) return label + "地址无效，请使用 HTTPS 地址或重新插入附件。";
        if ("linkUrl".equals(valueType)) return "超链接地址无效，请修改或移除该链接。";
        return switch (name) {
            case "nodeId" -> label + "缺少有效的块标识，请剪切后重新粘贴。";
            case "attachmentId" -> label + "的附件引用无效，请重新上传或插入附件。";
            case "width", "height", "widthPercent" -> label + "的显示尺寸无效，请修改尺寸或重新插入。";
            case "colspan", "rowspan", "colwidth" -> "表格的合并范围或列宽无效，请调整表格。";
            case "level" -> "标题级别无效，请调整标题格式。";
            case "fontFamily", "fontSize", "color", "backgroundColor", "lineHeight", "textAlign", "align",
                 "verticalAlign" -> label + "含有不支持的字体、颜色或排版设置，请清除该处格式后重试。";
            default -> label + "含有无效的设置，请重新插入或清除格式后重试。";
        };
    }
}
