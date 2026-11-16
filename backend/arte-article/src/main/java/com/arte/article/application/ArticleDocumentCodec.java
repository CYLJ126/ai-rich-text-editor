package com.arte.article.application;

import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.pojo.ArticleContentLimits;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.arte.article.contract.ArticleErrorCode.*;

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
    public record Document(String json, String digest, String plainText) {
    }

    public static final String DIGEST_VERSION = "article-json-sha256-v1";
    public static final String CONVERTER_VERSION = "article-text-v1";
    private static final Pattern CONTENT_TERM = Pattern.compile("(\\([^)]*\\)|[a-zA-Z]+)([+*]?)");
    private static final Pattern STABLE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Set<String> NODE_KEYS = Set.of("type", "attrs", "content", "text", "marks");
    private static final Set<String> MARK_KEYS = Set.of("type", "attrs");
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
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        JsonNode root;
        try {
            root = json.readTree(input.canonicalJson());
        } catch (tools.jackson.core.JacksonException e) {
            throw invalid();
        }
        if (root == null || !"doc".equals(root.path("type").asString())) {
            throw invalid();
        }
        Validation validation = new Validation();
        validation.node(root, 1, false);
        StringBuilder output = new StringBuilder();
        canonical(root, output);
        String canonicalJson = output.toString();
        byte[] bytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > limits.maxUtf8Bytes()) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        try {
            return new Document(canonicalJson, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                    validation.plain.toString().stripTrailing());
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
        final Set<String> ids = new HashSet<>();
        final StringBuilder plain = new StringBuilder();
        int count;

        void node(JsonNode input, int depth, boolean allowMarks) {
            if (++count > limits.maxNodes() || depth > limits.maxDepth()) {
                throw new ArticleFailure(LIMIT_EXCEEDED);
            }
            fields(input, NODE_KEYS);
            ObjectNode node = (ObjectNode) input;
            String type = string(node.path("type"));
            JsonNode spec = schema.path("nodes").path(type);
            if (spec.isMissingNode() || ("doc".equals(type) && depth != 1)) {
                throw invalid();
            }
            attrs(node, spec);
            if ("fileAttachment".equals(type)) {
                JsonNode file = node.path("attrs");
                String name = string(file.path("name"));
                if (!file.hasNonNull("attachmentId") || name.isBlank() || name.length() > 200
                        || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                        || name.chars().anyMatch(Character::isISOControl)) {
                    throw invalid();
                }
                plain.append(name);
            }
            if ("text".equals(type)) {
                String text = string(node.path("text"));
                if (text.isEmpty()) {
                    throw invalid();
                }
                plain.append(text);
            } else if (node.has("text")) {
                throw invalid();
            }
            if (node.has("marks")) {
                if (!node.path("marks").isArray()) {
                    throw invalid();
                }
                HashSet<String> names = new HashSet<String>();
                for (JsonNode mark : node.path("marks")) {
                    fields(mark, MARK_KEYS);
                    String name = string(mark.path("type"));
                    JsonNode markSpec = schema.path("marks").path(name);
                    if (!allowMarks || !spec.path("inline").asBoolean(false)
                            || markSpec.isMissingNode() || !names.add(name)) {
                        throw invalid();
                    }
                    attrs((ObjectNode) mark, markSpec);
                }
                if (names.contains("code") && names.size() > 1) {
                    throw invalid();
                }
                if (names.isEmpty()) {
                    node.remove("marks");
                }
            }
            if (node.has("content") && !node.path("content").isArray()) {
                throw invalid();
            }
            ArrayNode children = node.has("content") ? (ArrayNode) node.path("content") : json.createArrayNode();
            checkChildren(children, spec.path("content").asString(""));
            if (children.isEmpty()) {
                node.remove("content");
            }
            boolean childMarks = !"".equals(spec.path("marks").asString(null))
                    && spec.path("content").asString("").equals("inline*");
            for (JsonNode child : children) {
                node(child, depth + 1, childMarks);
            }
            if ("hardBreak".equals(type) || Arrays.asList(spec.path("group").asString("").split(" ")).contains("block")) {
                plain.append('\n');
            }
        }

        void attrs(ObjectNode item, JsonNode spec) {
            JsonNode definitions = spec.path("attrs");
            if (item.has("attrs") && !item.path("attrs").isObject()) {
                throw invalid();
            }
            ObjectNode attrs = item.has("attrs") ? (ObjectNode) item.path("attrs") : json.createObjectNode();
            for (String key : attrs.propertyNames()) {
                if (!definitions.has(key)) {
                    throw invalid();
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
                if ("nodeId".equals(name)) {
                    if (value.isNull()) {
                        throw invalid();
                    }
                    if (!ids.add(string(value))) {
                        throw invalid();
                    }
                }
                if (value.isNull() && rule.path("nullable").asBoolean(false)) {
                    continue;
                }
                if (rule.path("defaultOnly").asBoolean(false) && !value.equals(rule.get("default"))) {
                    throw invalid();
                }
                validateAttribute(name, value, rule.path("valueType").asString());
            }
            if (attrs.isEmpty()) {
                item.remove("attrs");
            } else {
                item.set("attrs", attrs);
            }
        }
    }

    private void checkChildren(ArrayNode children, String expression) {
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
                throw invalid();
            }
        }
        if (offset != children.size()) {
            throw invalid();
        }
    }

    private boolean matches(String type, String[] choices) {
        String groups = schema.path("nodes").path(type).path("group").asString("");
        return Arrays.stream(choices).anyMatch(choice -> choice.equals(type)
                || Arrays.asList(groups.split(" ")).contains(choice));
    }

    private void validateAttribute(String name, JsonNode value, String type) {
        switch (type) {
            case "boolean" -> {
                if (!value.isBoolean()) {
                    throw invalid();
                }
            }
            case "integer", "positiveInteger", "nonnegativeInteger" -> {
                if (!value.isIntegralNumber() || !value.canConvertToInt()) {
                    throw invalid();
                }
                int number = value.asInt();
                if ((type.equals("positiveInteger") && number <= 0) || (type.equals("nonnegativeInteger") && number < 0)
                        || (name.equals("level") && (number < 1 || number > 6))
                        || ((name.equals("colspan") || name.equals("rowspan")) && (number < 1 || number > 1000))) {
                    throw invalid();
                }
            }
            case "positiveInteger[]" -> {
                if (!value.isArray() || value.size() > 1000) {
                    throw invalid();
                }
                for (JsonNode cell : value) {
                    validateAttribute(name, cell, "positiveInteger");
                }
            }
            case "decimal" -> {
                if (!value.isNumber() || value.asDouble() < 0 || value.asDouble() > 100
                        || Math.abs((long) value.decimalValue().scale()) > 128) {
                    throw invalid();
                }
            }
            case "stableId" -> {
                if (!STABLE_ID.matcher(string(value)).matches()) {
                    throw invalid();
                }
                if (name.equals("attachmentId") && !attachmentEnabled) {
                    throw new ArticleFailure(CAPABILITY_NOT_READY);
                }
            }
            case "linkUrl", "mediaUrl" -> checkUrl(string(value), type.equals("linkUrl"));
            case "canvasData", "canvasPreview" -> {
                String data = string(value);
                // Canvas data may be saved before rendering. Active markup and embedded URLs are excluded.
                if (data.indexOf('<') >= 0 || data.indexOf('>') >= 0 || type.equals("canvasPreview") && !data.isEmpty()) {
                    throw invalid();
                }
            }
            case "string" -> {
                String text = string(value);
                if (Set.of("fontFamily", "fontSize", "color", "backgroundColor", "lineHeight", "textAlign",
                        "align", "verticalAlign", "aspectRatio").contains(name)
                        && !text.matches("[\\p{L}\\p{N} _.,#%()/'\"+-]{0,160}")) {
                    throw invalid();
                }
                if (name.equals("target") && !Set.of("_blank", "_self").contains(text)) {
                    throw invalid();
                }
                if (name.equals("rel") && !text.equals("noopener noreferrer nofollow")) {
                    throw invalid();
                }
            }
            default -> throw new IllegalStateException("Unknown article attribute type");
        }
    }

    private static void checkUrl(String value, boolean link) {
        if (value.isEmpty()) {
            return;
        }
        if (!value.equals(value.strip()) || value.indexOf('\\') >= 0
                || value.chars().anyMatch(Character::isISOControl)) {
            throw invalid();
        }
        try {
            URI uri = URI.create(value);
            if (link && !uri.isAbsolute() && !value.startsWith("//")
                    && (value.startsWith("#") || value.startsWith("/") && !value.startsWith("/arte/"))) {
                return;
            }
            if (uri.getHost() != null && uri.getUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || link && "http".equalsIgnoreCase(uri.getScheme()))) {
                return;
            }
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        throw invalid();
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

    private static void fields(JsonNode value, Set<String> allowed) {
        if (!value.isObject()) {
            throw invalid();
        }
        for (String key : value.propertyNames()) {
            if (!allowed.contains(key)) {
                throw invalid();
            }
        }
    }

    private static String string(JsonNode value) {
        if (!value.isString()) {
            throw invalid();
        }
        String text = value.asString();
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw invalid();
        }
        return text;
    }

    private static ArticleFailure invalid() {
        return new ArticleFailure(INVALID_DOCUMENT);
    }
}
