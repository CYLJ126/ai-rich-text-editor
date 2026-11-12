package com.arte.article.application;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 章节为顶级标题及其后续块，结束于同级或更高层标题。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
final class ArticleSections {

    private static final String PREFIX = "chapter:";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ArticleSections() {
    }

    static String reference(String heading) {
        return PREFIX + heading;
    }

    static String heading(String reference) {
        return reference.startsWith(PREFIX) ? reference.substring(PREFIX.length()) : null;
    }

    static String canonical(String document, String headingId) {
        ObjectNode section = JSON.createObjectNode().put("type", "doc");
        ArrayNode blocks = section.putArray("content");
        Integer level = null;
        for (JsonNode node : JSON.readTree(document).path("content")) {
            boolean heading = "heading".equals(node.path("type").asString());
            int depth = node.path("attrs").path("level").asInt(1);
            if (level == null && heading && headingId.equals(node.path("attrs").path("nodeId").asString(null))) {
                level = depth;
                blocks.add(node);
            } else if (level != null) {
                if (heading && depth <= level) {
                    break;
                }
                blocks.add(node);
            }
        }
        return level == null ? null : JSON.writeValueAsString(section);
    }
}
