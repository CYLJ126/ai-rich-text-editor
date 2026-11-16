package com.arte.article.application;

import com.arte.article.contract.ArticleContracts.DocumentInput;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;

/**
 * 在文章正文、纯文本和 Markdown 格式之间转换。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
final class ArticlePortableDocument {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ArticlePortableDocument() {
    }

    static DocumentInput fromText(String text) {
        ObjectNode doc = node("doc");
        ArrayNode blocks = doc.putArray("content");
        for (String line : text.split("\\R", -1)) {
            ObjectNode paragraph = block("paragraph");
            if (!line.isEmpty()) {
                paragraph.putArray("content").add(node("text").put("text", line));
            }
            blocks.add(paragraph);
        }
        return new DocumentInput(SCHEMA_VERSION, doc.toString());
    }

    static DocumentInput fromMarkdown(String text, Set<String> warnings) {
        ObjectNode doc = node("doc");
        ArrayNode blocks = doc.putArray("content");
        String[] lines = text.split("\\R", -1);
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            if (line.isBlank()) {
                continue;
            }
            if (line.startsWith("```") || line.startsWith("~~~")) {
                String fence = line.substring(0, 3);
                String language = line.substring(3).strip();
                StringBuilder body = new StringBuilder();
                boolean closed = false;
                while (++index < lines.length) {
                    if (lines[index].strip().equals(fence)) {
                        closed = true;
                        break;
                    }
                    if (!body.isEmpty()) {
                        body.append('\n');
                    }
                    body.append(lines[index]);
                }
                if (!closed) {
                    warnings.add("未闭合的代码块按代码文本保留。");
                }
                ObjectNode code = block("codeBlock");
                if (language.matches("[A-Za-z0-9_+-]{1,40}")) {
                    ((ObjectNode) code.path("attrs")).put("language", language);
                }
                if (!body.isEmpty()) {
                    code.putArray("content").add(node("text").put("text", body.toString()));
                }
                blocks.add(code);
            } else if (line.matches("#{1,6} .+")) {
                int level = line.indexOf(' ');
                ObjectNode heading = block("heading");
                ((ObjectNode) heading.path("attrs")).put("level", level);
                heading.putArray("content").add(node("text").put("text", line.substring(level + 1)));
                blocks.add(heading);
            } else {
                if (line.matches(".*([<>`*_!\\[\\]|]|^[-+] |^[0-9]+\\. ).*")) {
                    warnings.add("内联样式、列表、表格、链接及 HTML 标记按可见原文保留。");
                }
                ObjectNode paragraph = block("paragraph");
                paragraph.putArray("content").add(node("text").put("text", line));
                blocks.add(paragraph);
            }
        }
        if (blocks.isEmpty()) {
            blocks.add(block("paragraph"));
        }
        return new DocumentInput(SCHEMA_VERSION, doc.toString());
    }

    static DocumentInput remap(DocumentInput input, Function<String, String> attachments) {
        JsonNode document = JSON.readTree(input.canonicalJson());
        walk(document, node -> {
            if (node.path("attrs") instanceof ObjectNode attrs) {
                if (attrs.hasNonNull("nodeId")) {
                    attrs.put("nodeId", UUID.randomUUID().toString());
                }
                if (attrs.hasNonNull("attachmentId")) {
                    attrs.put("attachmentId", attachments.apply(attrs.get("attachmentId").asString()));
                }
            }
        });
        return new DocumentInput(SCHEMA_VERSION, document.toString());
    }

    static String markdown(String canonical) {
        List<String> blocks = new ArrayList<>();
        for (JsonNode child : JSON.readTree(canonical).path("content")) {
            blocks.add(markdown(child, 0));
        }
        return String.join("\n\n", blocks);
    }

    private static String markdown(JsonNode node, int depth) {
        List<String> children = new ArrayList<>();
        for (JsonNode child : node.path("content")) {
            children.add(markdown(child, depth + 1));
        }
        String inline = String.join("", children);
        return switch (node.path("type").asString("")) {
            case "text" -> text(node);
            case "paragraph", "tableCell", "tableHeader", "detailsSummary", "detailsContent", "listItem", "taskItem" ->
                    inline;
            case "heading" -> "#".repeat(node.path("attrs").path("level").asInt(1)) + " " + inline;
            case "hardBreak" -> "  \n";
            case "horizontalRule" -> "---";
            case "blockquote" -> "> " + String.join("\n\n", children).replace("\n", "\n> ");
            case "bulletList", "taskList" -> "- " + String.join("\n- ", children);
            case "orderedList" -> "1. " + String.join("\n1. ", children);
            case "codeBlock", "mermaid" -> fence(plain(node), node.path("type").asString().equals("mermaid")
                    ? "mermaid" : node.path("attrs").path("language").asString(""));
            case "image", "audio", "video", "youtube" ->
                    "[媒体：" + escape(node.path("attrs").path("alt").asString("请使用文章包")) + "]";
            case "fileAttachment" -> "[附件：" + escape(node.path("attrs").path("name").asString("附件")) + "]";
            case "table" -> "[表格]\n" + String.join("\n", children);
            case "tableRow" -> String.join(" | ", children);
            default -> "[结构：" + node.path("type").asString("") + "] " + inline;
        };
    }

    private static String text(JsonNode node) {
        String raw = node.path("text").asString("");
        String value = escape(raw);
        for (JsonNode mark : node.path("marks")) {
            value = switch (mark.path("type").asString("")) {
                case "bold" -> "**" + value + "**";
                case "italic" -> "*" + value + "*";
                case "strike" -> "~~" + value + "~~";
                case "code" -> "`` " + raw.replace("``", "` `") + " ``";
                case "link" ->
                        "[" + value + "](<" + mark.path("attrs").path("href").asString("").replace(">", "%3E") + ">)";
                default -> value;
            };
        }
        return value;
    }

    static String escape(String text) {
        return text.replace("\\", "\\\\").replace("<", "&lt;").replace(">", "&gt;")
                .replace("[", "\\[").replace("]", "\\]").replace("*", "\\*").replace("_", "\\_");
    }

    private static String plain(JsonNode node) {
        StringBuilder text = new StringBuilder();
        walk(node, item -> {
            if (item.path("type").asString("").equals("text")) {
                text.append(item.path("text").asString(""));
            }
        });
        return text.toString();
    }

    private static String fence(String text, String language) {
        String fence = "```";
        while (text.contains(fence)) {
            fence += "`";
        }
        String safeLanguage = language.matches("[A-Za-z0-9_+-]{1,40}") ? language : "";
        return fence + safeLanguage + "\n" + text + "\n" + fence;
    }

    private static void walk(JsonNode node, Consumer<JsonNode> consumer) {
        consumer.accept(node);
        for (JsonNode child : node.path("content")) {
            walk(child, consumer);
        }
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
