package com.arte.article.application;

import com.arte.article.contract.ArticleCanvas.Source;
import com.arte.article.contract.ArticleFailure;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import static com.arte.article.contract.ArticleErrorCode.CANVAS_INVALID_SOURCE;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;

/**
 * 文章画布原生文件检查
 * <p>
 * 校验当前支持的原生文件。压缩页也参与总大小预算。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 09:42 ✾
 */
final class ArticleCanvasSource {

    static final int MAX_SOURCE = 4 * 1024 * 1024;
    private static final int MAX_EXPANDED = 24 * 1024 * 1024;
    private static final int MAX_PAGES = 50;
    private static final Pattern ACTIVE = Pattern.compile("(?i)(?:javascript|vbscript)\\s*:|<\\s*(?:script|iframe|object|embed|foreignObject)\\b|\\bon[a-z]+\\s*=");
    private static final String RASTER_DATA_HEADER = "data:(image/(?:png|jpeg|gif))(?:(?:;|%3[bB])base64)?,";
    private static final Pattern EXTERNAL_IMAGE = Pattern.compile("(?i)\\b(?:image|src)\\s*=\\s*['\"]?\\s*(?!" + RASTER_DATA_HEADER + ")[^;\\s'\"]");
    private static final Pattern IMAGE_DATA = Pattern.compile(RASTER_DATA_HEADER + "([A-Za-z0-9+/]+={0,2})");
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(128).build()).build()).build();

    private ArticleCanvasSource() {
    }

    static List<String> validate(Source source) {
        byte[] bytes = source.source().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_SOURCE) throw new ArticleFailure(LIMIT_EXCEEDED);
        if (!ArticleAnchors.digest(bytes).equals(source.sourceDigest())) throw invalid();
        try {
            List<String> pages;
            if ("whiteboard".equals(source.canvasType())) {
                ArticleWhiteboardSource.validate(source.source());
                pages = List.of("手绘白板");
            } else {
                pages = "drawio".equals(source.canvasType()) ? drawio(source.source()) : mindmap(source.source());
            }
            if (source.coverPage() > pages.size()) throw invalid();
            return pages;
        } catch (ArticleFailure failure) {
            throw failure;
        } catch (Exception failure) {
            throw invalid();
        }
    }

    private static List<String> drawio(String source) throws Exception {
        Element root = xml(source);
        var images = new HashSet<String>();
        if ("mxGraphModel".equals(root.getTagName())) {
            verifyGraph(root, images);
            return List.of("第 1 页");
        }
        if (!"mxfile".equals(root.getTagName())) throw invalid();
        var diagrams = root.getElementsByTagName("diagram");
        if (diagrams.getLength() == 0 || diagrams.getLength() > MAX_PAGES) throw invalid();
        int remaining = MAX_EXPANDED;
        var pages = new ArrayList<String>();
        for (int i = 0; i < diagrams.getLength(); i++) {
            Element diagram = (Element) diagrams.item(i);
            if (diagram.getParentNode() != root) throw invalid();
            var models = diagram.getElementsByTagName("mxGraphModel");
            Element graph;
            if (models.getLength() == 1 && models.item(0).getParentNode() == diagram) {
                graph = (Element) models.item(0);
            } else if (models.getLength() == 0) {
                byte[] packed = Base64.getDecoder().decode(diagram.getTextContent().strip());
                Inflater inflater = new Inflater(true);
                try (var stream = new InflaterInputStream(new ByteArrayInputStream(packed), inflater)) {
                    byte[] plain = stream.readNBytes(remaining + 1);
                    remaining -= plain.length;
                    if (remaining < 0) throw new ArticleFailure(LIMIT_EXCEEDED);
                    graph = xml(URLDecoder.decode(new String(plain, StandardCharsets.UTF_8), StandardCharsets.UTF_8));
                } finally {
                    inflater.end();
                }
            } else {
                throw invalid();
            }
            verifyGraph(graph, images);
            String title = diagram.getAttribute("name");
            pages.add(title.isBlank() ? "第 " + (i + 1) + " 页" : title.substring(0, Math.min(title.length(), 200)));
        }
        return List.copyOf(pages);
    }

    private static Element xml(String source) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        var builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new DefaultHandler());
        return builder.parse(new InputSource(new StringReader(source.replaceFirst("^\\uFEFF", "")))).getDocumentElement();
    }

    private static void verifyGraph(Element graph, HashSet<String> images) {
        if (!"mxGraphModel".equals(graph.getTagName()) || graph.getElementsByTagName("root").getLength() != 1)
            throw invalid();
        var elements = graph.getElementsByTagName("*");
        if (elements.getLength() > 30_000) throw new ArticleFailure(LIMIT_EXCEEDED);
        for (int i = 0; i < elements.getLength(); i++) {
            var item = elements.item(i);
            if (ACTIVE.matcher("<" + item.getNodeName()).find()) throw invalid();
            var attrs = item.getAttributes();
            for (int a = 0; a < attrs.getLength(); a++) {
                var attr = attrs.item(a);
                String value = attr.getNodeValue();
                String key = attr.getNodeName().toLowerCase(Locale.ROOT);
                if (key.startsWith("on") || ACTIVE.matcher(value).find() || EXTERNAL_IMAGE.matcher(value).find()
                        || key.equals("style") && value.toLowerCase(Locale.ROOT).contains("url(")
                        || (key.equals("src") || key.equals("image") || key.equals("href") && item.getNodeName().equals("image"))
                        && !localImage(value)) {
                    throw invalid();
                }
                inspectImages(value, images);
            }
        }
    }

    private static boolean localImage(String value) {
        return IMAGE_DATA.matcher(value).matches();
    }

    private static void inspectImages(String value, HashSet<String> images) {
        if (!value.contains("data:image/")) return;
        var matcher = IMAGE_DATA.matcher(value);
        while (matcher.find()) {
            if (images.add(matcher.group())) {
                if (images.size() > 32) throw new ArticleFailure(LIMIT_EXCEEDED);
                ArticleAttachmentService.inspect(matcher.group(1), Base64.getDecoder().decode(matcher.group(2)));
            }
        }
    }

    private static List<String> mindmap(String source) {
        JsonNode root = JSON.readTree(source);
        if (!root.isObject() || !root.path("nodeData").isObject()) throw invalid();
        var ids = new HashSet<String>();
        var pending = new java.util.ArrayDeque<JsonNode>();
        pending.push(root.path("nodeData"));
        while (!pending.isEmpty()) {
            JsonNode node = pending.pop();
            if (!node.isObject() || !node.path("id").isString() || !ids.add(node.path("id").asString())
                    || !node.path("topic").isString() || node.path("topic").asString().length() > 4096
                    || node.has("children") && !node.path("children").isArray()) {
                throw invalid();
            }
            if (ids.size() > 5000) throw new ArticleFailure(LIMIT_EXCEEDED);
            node.path("children").forEach(pending::push);
        }
        verifyMapValues(root, new HashSet<>());
        return List.of("思维导图");
    }

    private static void verifyMapValues(JsonNode value, HashSet<String> images) {
        if (value.isString()) {
            String text = value.asString();
            if (ACTIVE.matcher(text).find() || EXTERNAL_IMAGE.matcher(text).find()) throw invalid();
            inspectImages(text, images);
        }
        if (value.isObject()) {
            for (String key : value.propertyNames()) {
                JsonNode child = value.get(key);
                if ("src".equalsIgnoreCase(key) && child.isString() && !localImage(child.asString())) throw invalid();
                verifyMapValues(child, images);
            }
        } else if (value.isArray()) {
            value.forEach(child -> verifyMapValues(child, images));
        }
    }

    private static ArticleFailure invalid() {
        return new ArticleFailure(CANVAS_INVALID_SOURCE);
    }
}
