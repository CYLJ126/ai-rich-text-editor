package com.arte.article.application;

import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.article.contract.ArticleEditPlan.Edit;
import com.arte.article.contract.ArticleEditPlan.Operation;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.utils.ContentDigests;
import tools.jackson.core.StreamReadConstraints;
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

import static com.arte.article.contract.ArticleErrorCode.INVALID_DOCUMENT;
import static com.arte.article.contract.ArticleErrorCode.STALE_ANCHOR;

/**
 * 只在固定树和稳定节点上构造候选，生成的节点标识可重放。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:59 ✾
 */
final class ArticleTreeEditor {

    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(256).maxNumberLength(128).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final Set<String> GENERATED = Set.of("paragraph", "heading", "bulletList", "orderedList", "listItem", "blockquote",
            "codeBlock", "text", "hardBreak", "horizontalRule");

    private ArticleTreeEditor() {
    }

    static DocumentInput apply(String canonical, ArticleEditPlan plan, String intent) {
        ObjectNode document = (ObjectNode) JSON.readTree(canonical);
        for (Edit edit : plan.operations()) {
            if (edit.operation() == Operation.REPLACE_RANGE) {
                String current = JSON.writeValueAsString(document);
                String text = ArticleAnchors.rangeText(current, edit.nodeId(), edit.range().from(), edit.range().to());
                expect(text, edit.expectedDigest());
                document = (ObjectNode) JSON.readTree(ArticleAiDocument.replace(current, edit.range(), false, edit.fragment()).canonicalJson());
                continue;
            }
            ArrayNode blocks = (ArrayNode) document.path("content");
            int at = index(blocks, edit.nodeId());
            JsonNode node = blocks.get(at);
            expect(JSON.writeValueAsString(node), edit.expectedDigest());
            switch (edit.operation()) {
                case HEADING_LEVEL -> {
                    if (!"heading".equals(node.path("type").asString())) {
                        throw new ArticleFailure(STALE_ANCHOR);
                    }
                    ((ObjectNode) node.path("attrs")).put("level", edit.headingLevel());
                }
                case DELETE_NODE -> blocks.remove(at);
                case INSERT_BEFORE -> insert(blocks, at, edit, intent);
                case INSERT_AFTER -> insert(blocks, at + 1, edit, intent);
                case APPEND_SECTION -> insert(blocks, sectionEnd(blocks, at), edit, intent);
                case REPLACE_NODE -> {
                    blocks.remove(at);
                    insert(blocks, at, edit, intent);
                }
                default -> throw new ArticleFailure(INVALID_DOCUMENT);
            }
        }
        return new DocumentInput(plan.schemaVersion(), JSON.writeValueAsString(document));
    }

    private static int index(ArrayNode blocks, String nodeId) {
        for (int index = 0; index < blocks.size(); index++) {
            if (nodeId.equals(blocks.get(index).path("attrs").path("nodeId").asString(null))) {
                return index;
            }
        }
        throw new ArticleFailure(STALE_ANCHOR);
    }

    private static int sectionEnd(ArrayNode blocks, int at) {
        JsonNode heading = blocks.get(at);
        if (!"heading".equals(heading.path("type").asString())) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        int level = heading.path("attrs").path("level").asInt(1);
        for (int next = at + 1; next < blocks.size(); next++) {
            JsonNode node = blocks.get(next);
            if ("heading".equals(node.path("type").asString()) && node.path("attrs").path("level").asInt(1) <= level) {
                return next;
            }
        }
        return blocks.size();
    }

    private static void insert(ArrayNode blocks, int at, Edit edit, String intent) {
        JsonNode fragment = switch (edit.format()) {
            case TEXT -> JSON.readTree(ArticleAiDocument.plain(edit.fragment()).canonicalJson()).path("content");
            case MARKDOWN -> JSON.readTree(ArticleAiDocument.fresh(edit.fragment()).canonicalJson()).path("content");
            case TIPTAP -> JSON.readTree(edit.fragment());
        };
        if (!fragment.isArray() || fragment.isEmpty() || fragment.size() > 128) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
        List<ObjectNode> generated = new ArrayList<>();
        for (JsonNode node : fragment) {
            generated.add(identify(node, intent, edit.id(), Integer.toString(generated.size()), 0));
        }
        for (ObjectNode node : generated) {
            blocks.insert(at++, node);
        }
    }

    private static ObjectNode identify(JsonNode node, String intent, String operation, String path, int depth) {
        if (!(node instanceof ObjectNode object) || !GENERATED.contains(node.path("type").asString()) || depth > 24) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
        String type = node.path("type").asString();
        if (!"text".equals(type) && !"hardBreak".equals(type)) {
            JsonNode attrs = object.path("attrs");
            if (!attrs.isMissingNode() && !attrs.isObject()) {
                throw new ArticleFailure(INVALID_DOCUMENT);
            }
            ObjectNode attributes = attrs instanceof ObjectNode existing ? existing : object.putObject("attrs");
            attributes.put("nodeId", ContentDigests.key(intent, operation, path).substring(0, 40));
        }
        int index = 0;
        for (JsonNode child : object.path("content")) {
            identify(child, intent, operation, path + "." + index++, depth + 1);
        }
        return object;
    }

    private static void expect(String current, String digest) {
        if (current == null || !ContentDigests.sha256(current).equals(digest)) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
    }
}
