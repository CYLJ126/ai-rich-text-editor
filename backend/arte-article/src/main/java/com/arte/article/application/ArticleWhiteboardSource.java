package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;


/**
 * 白板固定源的闭合边界、笔迹预算和附件清单校验。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 13:26 ✾
 */
public final class ArticleWhiteboardSource {

    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(128).build())
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Set<String> TYPES = Set.of("freedraw", "line", "arrow", "rectangle", "ellipse", "diamond", "text", "image", "frame");
    private static final Set<String> STATE = Set.of("viewBackgroundColor", "gridSize", "gridStep", "gridModeEnabled");
    private static final Set<String> ELEMENT = Set.of("type", "id", "x", "y", "width", "height", "angle", "strokeColor", "backgroundColor", "fillStyle", "strokeWidth", "strokeStyle",
            "roundness", "roughness", "opacity", "seed", "version", "versionNonce", "index", "isDeleted", "groupIds", "frameId", "boundElements", "updated", "link", "locked",
            "points", "pressures", "simulatePressure", "lastCommittedPoint", "startBinding", "endBinding", "startArrowhead", "endArrowhead", "elbowed", "fixedSegments", "startIsSpecial", "endIsSpecial",
            "fontSize", "fontFamily", "text", "textAlign", "verticalAlign", "containerId", "originalText", "autoResize", "lineHeight", "fileId", "status", "scale", "crop", "name");

    public record Asset(String fileId, String attachmentId, String mediaType, long size, String sha256) {
    }

    private ArticleWhiteboardSource() {
    }

    static String empty() {
        return "{\"format\":\"arte-whiteboard-v1\",\"scene\":{\"type\":\"excalidraw\",\"elements\":[],\"appState\":{\"viewBackgroundColor\":\"#ffffff\"}},\"assets\":[]}";
    }

    public static List<Asset> validate(String source) {
        JsonNode root = JSON.readTree(source);
        fields(root, Set.of("format", "scene", "assets"), "source");
        require("arte-whiteboard-v1".equals(root.path("format").asString()), "format");
        JsonNode scene = root.path("scene");
        fields(scene, Set.of("type", "elements", "appState"), "scene");
        require("excalidraw".equals(scene.path("type").asString()), "scene.type");
        JsonNode state = scene.path("appState");
        fields(state, STATE, "scene.appState");
        require(state.path("viewBackgroundColor").isString() && state.path("viewBackgroundColor").asString().length() <= 128,
                "scene.appState.viewBackgroundColor");
        require(color(state.path("viewBackgroundColor").asString()), "scene.appState.viewBackgroundColor");
        for (String key : List.of("gridSize", "gridStep")) {
            if (state.has(key) && !state.path(key).isNull()) {
                finite(state.path(key), 1000, "scene.appState." + key);
                require(state.path(key).asDouble() > 0, "scene.appState." + key);
            }
        }
        if (state.has("gridModeEnabled")) {
            require(state.path("gridModeEnabled").isBoolean(), "scene.appState.gridModeEnabled");
        }
        JsonNode assets = root.path("assets");
        require(assets.isArray() && assets.size() <= 32, "assets");
        Map<String, Asset> files = new HashMap<>();
        long bytes = 0;
        for (JsonNode asset : assets) {
            fields(asset, Set.of("fileId", "attachmentId", "mediaType", "size", "sha256"), "assets");
            String fileId = id(asset.path("fileId"), "assets.fileId");
            String attachment = id(asset.path("attachmentId"), "assets.attachmentId");
            String media = asset.path("mediaType").asString();
            String digest = asset.path("sha256").asString();
            require(Set.of("image/png", "image/jpeg").contains(media) && digest.matches("[0-9a-f]{64}"), "assets." + fileId);
            require(asset.path("size").isIntegralNumber() && asset.path("size").asLong() > 0, "assets.size");
            long size = asset.path("size").asLong();
            require(size <= 24 * 1024 * 1024 && bytes <= 24 * 1024 * 1024 - size, "assets.size");
            bytes += size;
            require(files.put(fileId, new Asset(fileId, attachment, media, size, digest)) == null, "assets.fileId");
        }
        JsonNode elements = scene.path("elements");
        require(elements.isArray() && elements.size() <= 5000, "scene.elements");
        Map<String, JsonNode> ids = new HashMap<>();
        Set<String> usedFiles = new HashSet<>();
        long points = 0;
        for (JsonNode element : elements) {
            fields(element, ELEMENT, "elements");
            String elementId = id(element.path("id"), "elements.id");
            require(ids.put(elementId, element) == null, "elements." + elementId + ".id");
            require(TYPES.contains(element.path("type").asString()) && !element.path("isDeleted").asBoolean(false), "elements." + elementId + ".type");
            for (String key : List.of("x", "y", "width", "height", "angle")) {
                finite(element.path(key), 1000000, "elements." + elementId + "." + key);
            }
            require(element.path("width").asDouble() >= 0 && element.path("height").asDouble() >= 0, "elements." + elementId + ".size");
            for (String color : List.of("strokeColor", "backgroundColor")) {
                if (element.has(color)) {
                    require(element.path(color).isString() && color(element.path(color).asString()), "elements." + elementId + "." + color);
                }
            }
            if (element.has("fontSize")) {
                finite(element.path("fontSize"), 1000, "elements." + elementId + ".fontSize");
                require(element.path("fontSize").asDouble() > 0, "elements." + elementId + ".fontSize");
            }
            JsonNode line = element.path("points");
            if (element.has("points")) {
                require(line.isArray() && line.size() <= 20000, "elements." + elementId + ".points");
                points += line.size();
                require(points <= 200000, "elements.points");
                for (JsonNode point : line) {
                    require(point.isArray() && point.size() == 2, "elements." + elementId + ".points");
                    finite(point.path(0), 1000000, "elements." + elementId + ".points");
                    finite(point.path(1), 1000000, "elements." + elementId + ".points");
                }
            }
            if ("freedraw".equals(element.path("type").asString())) {
                JsonNode pressures = element.path("pressures");
                require(pressures.isArray() && pressures.size() <= line.size(), "elements." + elementId + ".pressures");
                for (JsonNode pressure : pressures) {
                    finite(pressure, 1, "elements." + elementId + ".pressures");
                    require(pressure.asDouble() >= 0, "elements." + elementId + ".pressures");
                }
            }
            if ("text".equals(element.path("type").asString())) {
                require(element.path("text").isString() && element.path("text").asString().length() <= 4096, "elements." + elementId + ".text");
            }
            if ("image".equals(element.path("type").asString())) {
                String file = id(element.path("fileId"), "elements." + elementId + ".fileId");
                require(files.containsKey(file), "elements." + elementId + ".fileId");
                usedFiles.add(file);
            }
            if (element.hasNonNull("link")) {
                require(element.path("link").isString() && element.path("link").asString().matches("(?i)^https?://[^\\s]+$"), "elements." + elementId + ".link");
            }
        }
        require(usedFiles.equals(files.keySet()), "assets.unused");
        for (JsonNode element : elements) {
            String elementId = element.path("id").asString();
            for (String key : List.of("containerId", "frameId")) {
                if (element.hasNonNull(key)) {
                    require(ids.containsKey(element.path(key).asString()) && !elementId.equals(element.path(key).asString()), "elements." + elementId + "." + key);
                    Set<String> ancestors = new HashSet<>();
                    String next = elementId;
                    while (next != null) {
                        require(ancestors.add(next), "elements." + elementId + "." + key);
                        JsonNode owner = ids.get(next);
                        next = owner != null && owner.hasNonNull(key) ? owner.path(key).asString() : null;
                    }
                }
            }
            for (String key : List.of("startBinding", "endBinding")) {
                if (element.hasNonNull(key)) {
                    require(ids.containsKey(element.path(key).path("elementId").asString()), "elements." + elementId + "." + key);
                }
            }
            for (JsonNode bound : element.path("boundElements")) {
                require(ids.containsKey(bound.path("id").asString()), "elements." + elementId + ".boundElements");
            }
        }
        return List.copyOf(files.values());
    }

    static String canonical(String source) {
        validate(source);
        return JSON.writeValueAsString(sorted(JSON.readTree(source)));
    }

    private static JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            ObjectNode result = JSON.createObjectNode();
            for (String key : new TreeSet<>(node.propertyNames())) {
                result.set(key, sorted(node.get(key)));
            }
            return result;
        }
        if (node.isArray()) {
            ArrayNode result = JSON.createArrayNode();
            for (JsonNode child : node) {
                result.add(sorted(child));
            }
            return result;
        }
        return node;
    }

    private static String id(JsonNode node, String path) {
        require(node.isString() && node.asString().matches("[A-Za-z0-9_-]{1,64}"), path);
        return node.asString();
    }

    private static boolean color(String value) {
        return value.matches("(?i)(#[0-9a-f]{3}|#[0-9a-f]{4}|#[0-9a-f]{6}|#[0-9a-f]{8}|transparent)");
    }

    private static void fields(JsonNode node, Set<String> allowed, String path) {
        require(node.isObject() && allowed.containsAll(node.propertyNames()), path);
    }

    private static void finite(JsonNode node, double maximum, String path) {
        require(node.isNumber() && Double.isFinite(node.asDouble()) && Math.abs(node.asDouble()) <= maximum, path);
    }

    private static void require(boolean condition, String path) {
        if (!condition) {
            throw ArticleFailure.invalidCanvas(path);
        }
    }
}
