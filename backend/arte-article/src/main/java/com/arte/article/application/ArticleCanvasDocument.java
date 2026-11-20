package com.arte.article.application;

import com.arte.article.contract.ArticleCanvas.Position;
import com.arte.article.contract.ArticleCanvas.Source;
import com.arte.article.contract.ArticleCanvas.VersionView;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleCanvasStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;

import static com.arte.article.contract.ArticleErrorCode.*;

/**
 * 固定画布引用与 Tiptap 正文之间的校验和局部写入。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 09:42 ✾
 */
public final class ArticleCanvasDocument {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ArticleCanvasDocument() {
    }

    public record Reference(String nodeId, String canvasId, String version, String type) {
    }

    /**
     * 正文节点的画布位置与引用，旧内嵌画布提供可读取的原始内容。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 08:49 ✾
     */
    public record CanvasNode(Position position, Reference reference, Source inlineSource) {
    }

    record Node(JsonNode value, ArrayNode siblings, int index, List<String> parents) {
        String digest() {
            return ArticleAnchors.digest(JSON.writeValueAsString(value).getBytes(StandardCharsets.UTF_8));
        }

        Position position() {
            String id = value.path("attrs").path("nodeId").asString();
            Reference reference = reference(value);
            return "canvasBlock".equals(value.path("type").asString())
                    ? new Position("REPLACE", id, reference == null ? null : reference.canvasId(),
                    reference == null ? null : reference.version(), digest(), null, null)
                    : new Position("INSERT_AFTER", null, null, null, null, id, digest());
        }
    }

    static Node find(JsonNode root, String id) {
        Node result = find(root, id, List.of());
        if (result == null) throw new ArticleFailure(CANVAS_TARGET_MISSING);
        return result;
    }

    private static Node find(JsonNode root, String id, List<String> parents) {
        if (!(root.path("content") instanceof ArrayNode children)) return null;
        for (int i = 0; i < children.size(); i++) {
            JsonNode child = children.get(i);
            String childId = child.path("attrs").path("nodeId").asString(null);
            if (id.equals(childId)) return new Node(child, children, i, parents);
            var path = new ArrayList<>(parents);
            path.add(child.path("type").asString() + ":" + childId);
            Node found = find(child, id, path);
            if (found != null) return found;
        }
        return null;
    }

    static JsonNode parse(DocumentInput document) {
        return JSON.readTree(document.canonicalJson());
    }

    static Reference reference(JsonNode node) {
        if (!"canvasBlock".equals(node.path("type").asString()) || !node.path("attrs").hasNonNull("canvasId"))
            return null;
        var attrs = node.path("attrs");
        return new Reference(attrs.path("nodeId").asString(), attrs.path("canvasId").asString(),
                attrs.path("canvasVersionId").asString(), attrs.path("canvasType").asString());
    }

    static boolean hasFixedCanvas(JsonNode node) {
        if (reference(node) != null) return true;
        for (JsonNode child : node.path("content")) {
            if (hasFixedCanvas(child)) return true;
        }
        return false;
    }

    static void bind(ArticleCanvasStore store, Target target, ArticleDocumentCodec.Document document,
                     String draft, long revision, long inheritedRevision, String inheritedDraft, Long inheritedDraftVersion) {
        for (Reference ref : bindings(document)) {
            if (store == null) throw new ArticleFailure(CAPABILITY_NOT_READY);
            String branch = draft == null ? "" : draft;
            boolean reserved = store.linked(target, branch, revision, ref.nodeId(), ref.version());
            if (!reserved && !(inheritedRevision > 0 && store.linked(target, "", inheritedRevision, ref.nodeId(), ref.version()))
                    && !(inheritedDraft != null && inheritedDraftVersion != null
                    && store.linked(target, inheritedDraft, inheritedDraftVersion, ref.nodeId(), ref.version()))) {
                throw new ArticleFailure(CANVAS_CONFLICT);
            }
            var version = store.version(target, ref.version(), false).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view();
            if (!ref.canvasId().equals(version.canvasId()) || !ref.type().equals(version.canvasType())) {
                throw new ArticleFailure(CANVAS_CONFLICT);
            }
            if (!reserved) store.link(target, branch, revision, ref.nodeId(), ref.version());
        }
    }

    public static List<Reference> bindings(ArticleDocumentCodec.Document document) {
        if (!ArticleContracts.CANVAS_SCHEMA_VERSION.equals(document.schemaVersion())) return List.of();
        var bindings = new ArrayList<Reference>();
        visit(JSON.readTree(document.json()), node -> {
            Reference ref = reference(node);
            if (ref != null) bindings.add(ref);
        });
        return List.copyOf(bindings);
    }

    public static String positionPathDigest(DocumentInput current, Position position) {
        return positionPathDigest(parse(current), position);
    }

    public static Reference referenceAt(DocumentInput document, String nodeId) {
        return reference(find(parse(document), nodeId).value());
    }

    public static CanvasNode inspectAt(DocumentInput document, String nodeId) {
        var node = find(parse(document), nodeId);
        var reference = reference(node.value());
        return new CanvasNode(node.position(), reference, reference == null ? inlineSource(node) : null);
    }

    private static Source inlineSource(Node node) {
        var attrs = node.value().path("attrs");
        if (!"canvasBlock".equals(node.value().path("type").asString())) return null;
        String type = attrs.path("canvasType").asString();
        String encoded = attrs.path("data").asString("");
        if ("whiteboard".equals(type) && encoded.isBlank()) {
            String empty = ArticleWhiteboardSource.empty();
            return new Source(type, attrs.path("title").asString("手绘白板"), empty,
                    ArticleAnchors.digest(empty.getBytes(StandardCharsets.UTF_8)), 1);
        }
        if (!List.of("drawio", "mindmap", "whiteboard").contains(type) || encoded.isBlank()) return null;
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            Source source = new Source(type, attrs.path("title").asString(""), new String(bytes, StandardCharsets.UTF_8),
                    ArticleAnchors.digest(bytes), 1);
            ArticleCanvasSource.validate(source);
            return source;
        } catch (IllegalArgumentException | ArticleFailure invalid) {
            return null;
        }
    }

    static String positionPathDigest(JsonNode current, Position position) {
        if ("INSERT_EMPTY".equals(position.kind())) {
            if (!empty(current)) throw new ArticleFailure(CANVAS_TARGET_MISSING);
            return ArticleAnchors.digest(new byte[0]);
        }
        boolean replace = "REPLACE".equals(position.kind());
        String nodeId = replace ? position.nodeId() : position.anchorNodeId();
        Node latest = find(current, nodeId);
        String digest = replace ? position.nodeDigest() : position.anchorDigest();
        if (!latest.digest().equals(digest)) {
            throw new ArticleFailure(CANVAS_CONFLICT);
        }
        if (replace) {
            Reference ref = reference(latest.value());
            if (!"canvasBlock".equals(latest.value().path("type").asString())
                    || !Objects.equals(position.canvasId(), ref == null ? null : ref.canvasId())
                    || !Objects.equals(position.previousCanvasVersionId(), ref == null ? null : ref.version())) {
                throw new ArticleFailure(CANVAS_CONFLICT);
            }
        }
        return ArticleAnchors.digest(JSON.writeValueAsString(latest.parents()).getBytes(StandardCharsets.UTF_8));
    }

    private static boolean empty(JsonNode doc) {
        JsonNode blocks = doc.path("content");
        return blocks.isEmpty() || blocks.size() == 1 && "paragraph".equals(blocks.get(0).path("type").asString())
                && blocks.get(0).path("content").isEmpty();
    }

    public static DocumentInput patch(DocumentInput document, Position target, String nodeId, VersionView version) {
        return patch(parse(document), target, nodeId, version);
    }

    static DocumentInput patch(JsonNode root, Position target, String nodeId, VersionView version) {
        var node = JSON.createObjectNode().put("type", "canvasBlock");
        node.putObject("attrs").put("nodeId", nodeId).put("canvasType", version.canvasType()).put("title", version.title())
                .put("canvasId", version.canvasId()).put("canvasVersionId", version.canvasVersionId());
        switch (target.kind()) {
            case "REPLACE" -> {
                Node at = find(root, target.nodeId());
                at.siblings().set(at.index(), node);
            }
            case "INSERT_AFTER" -> {
                Node at = find(root, target.anchorNodeId());
                at.siblings().insert(at.index() + 1, node);
            }
            case "INSERT_EMPTY" -> ((tools.jackson.databind.node.ObjectNode) root).putArray("content").add(node);
            default -> throw new IllegalArgumentException("invalid canvas target");
        }
        return new DocumentInput(ArticleContracts.CANVAS_SCHEMA_VERSION, JSON.writeValueAsString(root));
    }

    private static void visit(JsonNode node, java.util.function.Consumer<JsonNode> visitor) {
        visitor.accept(node);
        node.path("content").forEach(child -> visit(child, visitor));
    }
}
