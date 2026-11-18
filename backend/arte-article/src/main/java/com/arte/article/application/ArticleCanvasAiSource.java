package com.arte.article.application;

import com.arte.article.contract.ArticleCanvasAi.Selection;
import com.arte.article.contract.ArticleFailure;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.parser.ParserDelegator;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import static com.arte.article.contract.ArticleErrorCode.CANVAS_AI_INVALID_OUTPUT;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_AI_SCOPE_EXCEEDED;

/**
 * AI 只输出受限结构与动作；原生图的创建和局部变更由 article 处理。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 13:26 ✾
 */
public final class ArticleCanvasAiSource {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> SHAPES = Set.of("PROCESS", "DECISION", "TERMINATOR", "DOCUMENT");

    private ArticleCanvasAiSource() {
    }

    public static String digest(String value) {
        return ArticleAnchors.digest(value.getBytes(StandardCharsets.UTF_8));
    }

    public static boolean question(JsonNode result) {
        if (!result.isObject()) {
            throw invalid();
        }
        if ("NEEDS_INPUT".equals(result.path("status").asString())) {
            fields(result, Set.of("status", "question", "options"));
            text(result.path("question"), 1000);
            require(result.path("options").isArray() && result.path("options").size() <= 3);
            for (JsonNode option : result.path("options")) {
                text(option, 120);
            }
            return true;
        }
        fields(result, Set.of("status", "summary", "data"));
        require("READY".equals(result.path("status").asString()));
        text(result.path("summary"), 1000);
        require(result.path("data").isObject() && result.path("data").path("schemaVersion").isIntegralNumber() && result.path("data").path("schemaVersion").asInt() == 1);
        return false;
    }

    public static String generate(String type, JsonNode envelope) {
        require(!question(envelope));
        JsonNode data = envelope.path("data");
        if ("mindmap".equals(type)) {
            fields(data, Set.of("schemaVersion", "root"));
            Set<String> ids = new HashSet<>();
            ObjectNode root = tree(data.path("root"), ids, 1);
            root.put("root", true);
            return JSON.writeValueAsString(JSON.createObjectNode().set("nodeData", root));
        }
        fields(data, Set.of("schemaVersion", "pages"));
        JsonNode pages = data.path("pages");
        require(pages.isArray() && pages.size() > 0 && pages.size() <= 5);
        Document doc = xml("<mxfile/>");
        Set<String> ids = new HashSet<>();
        int totalNodes = 0;
        int totalEdges = 0;
        for (JsonNode page : pages) {
            fields(page, Set.of("id", "title", "layout", "nodes", "edges"));
            String pageId = id(page.path("id"));
            require(ids.add(pageId));
            String layout = page.path("layout").asString();
            require(Set.of("TOP_DOWN", "LEFT_RIGHT").contains(layout));
            require(page.path("nodes").isArray() && page.path("edges").isArray());
            totalNodes += page.path("nodes").size();
            totalEdges += page.path("edges").size();
            require(totalNodes <= 500 && totalEdges <= 1000);
            Element diagram = doc.createElement("diagram");
            diagram.setAttribute("id", pageId);
            diagram.setAttribute("name", text(page.path("title"), 200));
            doc.getDocumentElement().appendChild(diagram);
            Element model = doc.createElement("mxGraphModel");
            diagram.appendChild(model);
            Element root = doc.createElement("root");
            model.appendChild(root);
            cell(root, "0", null, "");
            cell(root, "1", "0", "");
            Map<String, JsonNode> nodes = new LinkedHashMap<>();
            for (JsonNode node : page.path("nodes")) {
                fields(node, Set.of("id", "label", "shape"));
                String nodeId = id(node.path("id"));
                require(ids.add(nodeId) && !Set.of("0", "1").contains(nodeId));
                require(SHAPES.contains(node.path("shape").asString()));
                text(node.path("label"), 1000);
                nodes.put(nodeId, node);
            }
            List<JsonNode> edges = new ArrayList<>();
            for (JsonNode edge : page.path("edges")) {
                fields(edge, Set.of("id", "source", "target", "label"));
                String edgeId = id(edge.path("id"));
                require(ids.add(edgeId) && !Set.of("0", "1").contains(edgeId) && nodes.containsKey(edge.path("source").asString()) && nodes.containsKey(edge.path("target").asString()));
                textAllowEmpty(edge.path("label"), 1000);
                edges.add(edge);
            }
            Map<String, Integer> layers = layers(nodes.keySet(), edges);
            Map<Integer, Integer> columns = new HashMap<>();
            Map<Integer, Integer> counts = new HashMap<>();
            layers.values().forEach(layer -> counts.merge(layer, 1, Integer::sum));
            Map<Integer, Integer> offsets = new HashMap<>();
            int offset = 0;
            for (int layer : counts.keySet().stream().sorted().toList()) {
                offsets.put(layer, offset);
                int breadth = Math.max(1, (int) Math.ceil(Math.sqrt(counts.get(layer))));
                offset += (int) Math.ceil((double) counts.get(layer) / breadth) + 1;
            }
            for (String nodeId : nodes.keySet().stream().sorted().toList()) {
                int layer = layers.get(nodeId);
                int column = columns.merge(layer, 1, Integer::sum) - 1;
                int breadth = Math.max(1, (int) Math.ceil(Math.sqrt(counts.get(layer))));
                int across = column % breadth, down = column / breadth;
                JsonNode node = nodes.get(nodeId);
                vertex(root, nodeId, node.path("label").asString(), node.path("shape").asString(),
                        "TOP_DOWN".equals(layout) ? across * 200 : (offsets.get(layer) + down) * 240,
                        "TOP_DOWN".equals(layout) ? (offsets.get(layer) + down) * 160 : across * 120);
            }
            for (JsonNode edge : edges) {
                edge(root, edge.path("id").asString(), edge.path("source").asString(), edge.path("target").asString(), edge.path("label").asString());
            }
        }
        return serialize(doc);
    }

    private static ObjectNode tree(JsonNode node, Set<String> ids, int depth) {
        fields(node, Set.of("id", "topic", "children"));
        String id = id(node.path("id"));
        require(depth <= 32 && ids.add(id) && ids.size() <= 500 && node.path("children").isArray());
        ObjectNode result = JSON.createObjectNode();
        result.put("id", id);
        result.put("topic", text(node.path("topic"), 1000));
        ArrayNode children = result.putArray("children");
        for (JsonNode child : node.path("children")) {
            children.add(tree(child, ids, depth + 1));
        }
        return result;
    }

    public static JsonNode projection(String type, String source, Selection selection) {
        ObjectNode result = JSON.createObjectNode();
        result.set("selection", JSON.valueToTree(selection));
        if ("mindmap".equals(type)) {
            JsonNode nativeRoot = JSON.readTree(source).path("nodeData");
            JsonNode selected = "WHOLE".equals(selection.kind()) ? nativeRoot : find(nativeRoot, selection.rootNodeId());
            require(Set.of("WHOLE", "BRANCH").contains(selection.kind()) && selected != null);
            Map<String, JsonNode> nodes = new LinkedHashMap<>();
            collect(selected, nodes);
            require(nodes.size() <= 200);
            result.set("tree", logicalTree(selected));
            return result;
        }
        Document doc = xml(source);
        Element root = page(doc, selection.pageId());
        Map<String, Element> all = cells(root);
        Set<String> selected = selected(all, selection);
        ArrayNode nodes = result.putArray("nodes");
        ArrayNode boundaries = result.putArray("edges");
        for (String selectedId : selected.stream().sorted().toList()) {
            Element node = all.get(selectedId);
            ObjectNode item = nodes.addObject();
            item.put("id", selectedId);
            item.put("label", label(node));
        }
        for (Element edge : all.values()) {
            if ("1".equals(edge.getAttribute("edge")) && (selected.contains(edge.getAttribute("source")) || selected.contains(edge.getAttribute("target")))) {
                ObjectNode item = boundaries.addObject();
                item.put("id", edge.getAttribute("id"));
                item.put("source", edge.getAttribute("source"));
                item.put("target", edge.getAttribute("target"));
                if (selected.contains(edge.getAttribute("source")) && selected.contains(edge.getAttribute("target"))) {
                    item.put("label", label(edge));
                }
            }
        }
        return result;
    }

    private static ObjectNode logicalTree(JsonNode node) {
        ObjectNode result = JSON.createObjectNode();
        result.put("id", node.path("id").asString());
        result.put("topic", node.path("topic").asString());
        ArrayNode children = result.putArray("children");
        for (JsonNode child : node.path("children")) {
            children.add(logicalTree(child));
        }
        return result;
    }

    /**
     * 只返回选择器所需的标识及文字，不外发原生样式和资源。
     */
    public static JsonNode options(String type, String source) {
        ArrayNode output = JSON.createArrayNode();
        if ("mindmap".equals(type)) {
            Map<String, JsonNode> nodes = new LinkedHashMap<>();
            collect(JSON.readTree(source).path("nodeData"), nodes);
            require(nodes.size() <= 500);
            nodes.forEach((id, node) -> output.addObject().put("id", id).put("label", node.path("topic").asString()));
        } else {
            Document doc = xml(source);
            NodeList diagrams = doc.getElementsByTagName("diagram");
            List<String> pages = new ArrayList<>();
            for (int i = 0; i < diagrams.getLength(); i++) {
                pages.add(((Element) diagrams.item(i)).getAttribute("id"));
            }
            if (pages.isEmpty()) {
                pages.add("");
            }
            for (String pageId : pages) {
                cells(page(doc, pageId)).forEach((id, node) -> {
                    if ("1".equals(node.getAttribute("vertex"))) {
                        require(output.size() < 500);
                        output.addObject().put("id", id).put("label", label(node)).put("pageId", pageId);
                    }
                });
            }
        }
        return output;
    }

    public static String patch(String type, String source, Selection selection, String basisDigest, String selectionDigest, JsonNode envelope) {
        require(!question(envelope));
        JsonNode data = envelope.path("data");
        fields(data, Set.of("schemaVersion", "basisDigest", "selectionDigest", "operations"));
        require(basisDigest.equals(data.path("basisDigest").asString()) && selectionDigest.equals(data.path("selectionDigest").asString()));
        JsonNode operations = data.path("operations");
        require(operations.isArray() && operations.size() <= 100);
        if ("mindmap".equals(type)) {
            ObjectNode nativeFile = (ObjectNode) JSON.readTree(source);
            JsonNode selectedRoot = "WHOLE".equals(selection.kind()) ? nativeFile.path("nodeData") : find(nativeFile.path("nodeData"), selection.rootNodeId());
            require(selectedRoot != null);
            Map<String, JsonNode> permitted = new LinkedHashMap<>();
            collect(selectedRoot, permitted);
            Map<String, JsonNode> all = new LinkedHashMap<>();
            collect(nativeFile.path("nodeData"), all);
            for (JsonNode operation : operations) {
                String action = operation.path("op").asString();
                if ("RENAME_NODE".equals(action)) {
                    fields(operation, Set.of("op", "nodeId", "text"));
                    String id = id(operation.path("nodeId"));
                    scope(permitted.containsKey(id));
                    ((ObjectNode) permitted.get(id)).put("topic", text(operation.path("text"), 1000));
                } else if ("ADD_CHILD".equals(action)) {
                    fields(operation, Set.of("op", "parentNodeId", "subtree"));
                    String id = id(operation.path("parentNodeId"));
                    scope(permitted.containsKey(id));
                    Set<String> used = new HashSet<>();
                    ObjectNode child = tree(operation.path("subtree"), used, 1);
                    require(Collections.disjoint(used, all.keySet()));
                    ObjectNode parent = (ObjectNode) permitted.get(id);
                    if (!parent.has("children")) {
                        parent.putArray("children");
                    }
                    ((ArrayNode) parent.path("children")).add(child);
                    collect(child, all);
                    collect(child, permitted);
                    require(all.size() <= 500);
                } else {
                    throw invalid();
                }
            }
            require(depth(nativeFile.path("nodeData")) <= 32);
            return JSON.writeValueAsString(nativeFile);
        }
        Document doc = xml(source);
        Element root = page(doc, selection.pageId());
        Map<String, Element> all = cells(root);
        Set<String> globalIds = allIds(source);
        Set<String> permitted = selected(all, selection);
        Map<String, String> temporary = new HashMap<>();
        for (JsonNode operation : operations) {
            String action = operation.path("op").asString();
            if ("RENAME_NODE".equals(action)) {
                fields(operation, Set.of("op", "nodeId", "text"));
                String id = id(operation.path("nodeId"));
                scope(permitted.contains(id));
                Element target = all.get(id);
                String value = text(operation.path("text"), 1000);
                target.setAttribute("value", target.getAttribute("style").contains("html=1") ? value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") : value);
            } else if ("ADD_NODE".equals(action)) {
                fields(operation, Set.of("op", "tempId", "anchorNodeId", "label", "shape"));
                String anchor = resolve(operation.path("anchorNodeId"), temporary);
                scope(permitted.contains(anchor));
                String id = temporary(operation.path("tempId"), temporary, globalIds, basisDigest);
                globalIds.add(id);
                require(SHAPES.contains(operation.path("shape").asString()));
                Element geometry = (Element) all.get(anchor).getElementsByTagName("mxGeometry").item(0);
                require(geometry != null);
                double x = number(geometry, "x") + 200;
                double y = number(geometry, "y");
                for (int attempt = 0; attempt < 1000 && overlaps(all, x, y); attempt++) {
                    y += 120;
                }
                require(!overlaps(all, x, y));
                Element added = vertex(root, id, text(operation.path("label"), 1000), operation.path("shape").asString(), x, y);
                all.put(id, added);
                permitted.add(id);
            } else if ("ADD_EDGE".equals(action)) {
                fields(operation, Set.of("op", "tempId", "source", "target", "label"));
                String from = resolve(operation.path("source"), temporary);
                String to = resolve(operation.path("target"), temporary);
                scope(permitted.contains(from) && permitted.contains(to));
                String id = temporary(operation.path("tempId"), temporary, globalIds, basisDigest);
                globalIds.add(id);
                Element added = edge(root, id, from, to, textAllowEmpty(operation.path("label"), 1000));
                all.put(id, added);
            } else {
                throw invalid();
            }
        }
        return serialize(doc);
    }

    private static Map<String, Integer> layers(Set<String> nodes, List<JsonNode> edges) {
        // 先求强连通分量，再对缩点后的 DAG 分层，循环不导致丢点或无限布局。
        Map<String, List<String>> adjacency = new HashMap<>();
        nodes.forEach(id -> adjacency.put(id, new ArrayList<>()));
        for (JsonNode edge : edges) {
            adjacency.get(edge.path("source").asString()).add(edge.path("target").asString());
        }
        Map<String, Integer> index = new HashMap<>(), low = new HashMap<>(), component = new HashMap<>();
        ArrayDeque<String> stack = new ArrayDeque<>();
        Set<String> onStack = new HashSet<>();
        int[] next = {0, 0};
        for (String node : nodes.stream().sorted().toList()) {
            if (!index.containsKey(node)) {
                visit(node, adjacency, index, low, component, stack, onStack, next);
            }
        }
        Map<Integer, Set<Integer>> links = new HashMap<>();
        Map<Integer, Integer> incoming = new HashMap<>(), layer = new HashMap<>();
        component.values().forEach(id -> {
            links.putIfAbsent(id, new HashSet<>());
            incoming.putIfAbsent(id, 0);
            layer.put(id, 0);
        });
        for (JsonNode edge : edges) {
            int from = component.get(edge.path("source").asString()), to = component.get(edge.path("target").asString());
            if (from != to && links.get(from).add(to)) {
                incoming.merge(to, 1, Integer::sum);
            }
        }
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        incoming.forEach((id, count) -> {
            if (count == 0) {
                queue.add(id);
            }
        });
        while (!queue.isEmpty()) {
            int from = queue.removeFirst();
            for (int to : links.get(from)) {
                layer.put(to, Math.max(layer.get(to), layer.get(from) + 1));
                if (incoming.merge(to, -1, Integer::sum) == 0) {
                    queue.add(to);
                }
            }
        }
        Map<String, Integer> result = new HashMap<>();
        component.forEach((node, id) -> result.put(node, layer.get(id)));
        return result;
    }

    private static void visit(String id, Map<String, List<String>> links, Map<String, Integer> index, Map<String, Integer> low,
                              Map<String, Integer> component, ArrayDeque<String> stack, Set<String> onStack, int[] next) {
        index.put(id, next[0]);
        low.put(id, next[0]++);
        stack.push(id);
        onStack.add(id);
        for (String to : links.get(id).stream().sorted().toList()) {
            if (!index.containsKey(to)) {
                visit(to, links, index, low, component, stack, onStack, next);
                low.put(id, Math.min(low.get(id), low.get(to)));
            } else if (onStack.contains(to)) {
                low.put(id, Math.min(low.get(id), index.get(to)));
            }
        }
        if (low.get(id).equals(index.get(id))) {
            String node;
            do {
                node = stack.pop();
                onStack.remove(node);
                component.put(node, next[1]);
            } while (!node.equals(id));
            next[1]++;
        }
    }

    private static Set<String> selected(Map<String, Element> nodes, Selection selection) {
        require(Set.of("WHOLE", "NODES").contains(selection.kind()));
        Set<String> selected = new HashSet<>("WHOLE".equals(selection.kind()) ? nodes.values().stream().filter(node -> "1".equals(node.getAttribute("vertex"))).map(node -> node.getAttribute("id")).toList() : selection.nodeIds());
        require(!selected.isEmpty() && selected.size() <= 200);
        for (String id : selected) {
            require(nodes.containsKey(id) && "1".equals(nodes.get(id).getAttribute("vertex")));
        }
        return selected;
    }

    private static Map<String, Element> cells(Element root) {
        Map<String, Element> result = new LinkedHashMap<>();
        NodeList cells = root.getElementsByTagName("mxCell");
        for (int i = 0; i < cells.getLength(); i++) {
            Element cell = (Element) cells.item(i);
            require(result.put(cell.getAttribute("id"), cell) == null);
        }
        return result;
    }

    private static Set<String> allIds(String source) {
        Document doc = xml(source);
        Set<String> ids = new HashSet<>();
        NodeList diagrams = doc.getElementsByTagName("diagram");
        if (diagrams.getLength() == 0) {
            ids.addAll(cells(page(doc, null)).keySet());
        }
        for (int i = 0; i < diagrams.getLength(); i++) {
            String pageId = ((Element) diagrams.item(i)).getAttribute("id");
            ids.add(pageId);
            ids.addAll(cells(page(doc, pageId)).keySet());
        }
        return ids;
    }

    private static Element page(Document doc, String pageId) {
        if ("mxGraphModel".equals(doc.getDocumentElement().getTagName())) {
            return (Element) doc.getElementsByTagName("root").item(0);
        }
        NodeList pages = doc.getElementsByTagName("diagram");
        for (int i = 0; i < pages.getLength(); i++) {
            Element page = (Element) pages.item(i);
            if ((pageId == null && i == 0) || page.getAttribute("id").equals(pageId)) {
                if (page.getElementsByTagName("root").getLength() == 0) {
                    Inflater inflater = new Inflater(true);
                    try (InflaterInputStream input = new InflaterInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(page.getTextContent().strip())), inflater)) {
                        byte[] expanded = input.readNBytes(24 * 1024 * 1024 + 1);
                        require(expanded.length <= 24 * 1024 * 1024);
                        Document graph = xml(URLDecoder.decode(new String(expanded, StandardCharsets.UTF_8), StandardCharsets.UTF_8));
                        require("mxGraphModel".equals(graph.getDocumentElement().getTagName()));
                        page.setTextContent("");
                        page.appendChild(doc.importNode(graph.getDocumentElement(), true));
                    } catch (Exception failure) {
                        throw invalid();
                    } finally {
                        inflater.end();
                    }
                }
                return (Element) page.getElementsByTagName("root").item(0);
            }
        }
        throw invalid();
    }

    private static Element cell(Element root, String id, String parent, String value) {
        Element cell = root.getOwnerDocument().createElement("mxCell");
        cell.setAttribute("id", id);
        if (parent != null) {
            cell.setAttribute("parent", parent);
        }
        cell.setAttribute("value", value);
        root.appendChild(cell);
        return cell;
    }

    private static Element vertex(Element root, String id, String label, String shape, double x, double y) {
        Element cell = cell(root, id, "1", label);
        cell.setAttribute("vertex", "1");
        String style = switch (shape) {
            case "DECISION" -> "rhombus;";
            case "TERMINATOR" -> "rounded=1;arcSize=50;";
            case "DOCUMENT" -> "shape=document;";
            default -> "rounded=0;";
        };
        cell.setAttribute("style", style + "whiteSpace=wrap;html=0;");
        Element geometry = root.getOwnerDocument().createElement("mxGeometry");
        geometry.setAttribute("as", "geometry");
        geometry.setAttribute("x", Double.toString(x));
        geometry.setAttribute("y", Double.toString(y));
        geometry.setAttribute("width", "160");
        geometry.setAttribute("height", "80");
        cell.appendChild(geometry);
        return cell;
    }

    private static Element edge(Element root, String id, String from, String to, String label) {
        Element cell = cell(root, id, "1", label);
        cell.setAttribute("edge", "1");
        cell.setAttribute("source", from);
        cell.setAttribute("target", to);
        cell.setAttribute("style", "edgeStyle=orthogonalEdgeStyle;html=0;");
        Element geometry = root.getOwnerDocument().createElement("mxGeometry");
        geometry.setAttribute("as", "geometry");
        geometry.setAttribute("relative", "1");
        cell.appendChild(geometry);
        return cell;
    }

    private static boolean overlaps(Map<String, Element> all, double x, double y) {
        for (Element node : all.values()) {
            if (!"1".equals(node.getAttribute("vertex"))) {
                continue;
            }
            Element g = (Element) node.getElementsByTagName("mxGeometry").item(0);
            if (g != null && x < number(g, "x") + number(g, "width") + 20 && x + 180 > number(g, "x") && y < number(g, "y") + number(g, "height") + 20 && y + 100 > number(g, "y")) {
                return true;
            }
        }
        return false;
    }

    private static double number(Element element, String name) {
        String value = element.getAttribute(name);
        double result = value.isBlank() ? 0 : Double.parseDouble(value);
        require(Double.isFinite(result));
        return result;
    }

    private static String temporary(JsonNode value, Map<String, String> temp, Set<String> existing, String digest) {
        String key = id(value);
        String id = "ai-" + digest(digest + ":" + key).substring(0, 32);
        require(!temp.containsKey(key) && !existing.contains(id));
        temp.put(key, id);
        return id;
    }

    private static String resolve(JsonNode value, Map<String, String> temp) {
        String key = id(value);
        return temp.getOrDefault(key, key);
    }

    private static JsonNode find(JsonNode node, String id) {
        if (node.path("id").asString().equals(id)) {
            return node;
        }
        for (JsonNode child : node.path("children")) {
            JsonNode found = find(child, id);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static void collect(JsonNode node, Map<String, JsonNode> result) {
        require(result.put(node.path("id").asString(), node) == null);
        for (JsonNode child : node.path("children")) {
            collect(child, result);
        }
    }

    private static int depth(JsonNode node) {
        int max = 0;
        for (JsonNode child : node.path("children")) {
            max = Math.max(max, depth(child));
        }
        return max + 1;
    }

    private static Document xml(String source) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            return factory.newDocumentBuilder().parse(new InputSource(new StringReader(source)));
        } catch (Exception failure) {
            throw invalid();
        }
    }

    private static String serialize(Document doc) {
        try {
            TransformerFactory factory = TransformerFactory.newInstance();
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
            Transformer writer = factory.newTransformer();
            writer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
            StringWriter out = new StringWriter();
            writer.transform(new DOMSource(doc), new StreamResult(out));
            return out.toString();
        } catch (Exception failure) {
            throw invalid();
        }
    }

    private static void fields(JsonNode value, Set<String> keys) {
        if (!value.isObject() || !value.propertyNames().equals(keys)) {
            throw ArticleFailure.invalidCanvasAi("$.data", "对象字段不符合本轮结构契约，请重新生成");
        }
    }

    private static String id(JsonNode value) {
        require(value.isString() && value.asString().matches("[A-Za-z0-9_-]{1,64}"));
        return value.asString();
    }

    private static String text(JsonNode value, int limit) {
        require(value.isString() && !value.asString().isBlank() && value.asString().length() <= limit);
        return value.asString();
    }

    private static String textAllowEmpty(JsonNode value, int limit) {
        require(value.isString() && value.asString().length() <= limit);
        return value.asString();
    }

    private static String label(Element element) {
        String value = element.getAttribute("value");
        if (!element.getAttribute("style").contains("html=1")) {
            return value;
        }
        StringBuilder plain = new StringBuilder();
        try {
            new ParserDelegator().parse(new StringReader(value), new HTMLEditorKit.ParserCallback() {
                @Override
                public void handleText(char[] data, int position) {
                    plain.append(data).append(' ');
                }
            }, true);
        } catch (IOException failure) {
            throw invalid();
        }
        return plain.toString().strip();
    }

    private static void scope(boolean allowed) {
        if (!allowed) {
            throw new ArticleFailure(CANVAS_AI_SCOPE_EXCEEDED);
        }
    }

    private static void require(boolean allowed) {
        if (!allowed) {
            throw invalid();
        }
    }

    private static ArticleFailure invalid() {
        return new ArticleFailure(CANVAS_AI_INVALID_OUTPUT);
    }
}
