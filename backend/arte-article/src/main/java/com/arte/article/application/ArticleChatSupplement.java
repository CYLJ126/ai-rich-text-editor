package com.arte.article.application;

import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.core.pojo.reference.ResourceVersionRef;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** 在同一正式修订内去除已经覆盖的补充证据。 */
final class ArticleChatSupplement {
    private static final String EVIDENCE = ArticleChatMarkdown.PREFIX + "evidence:";

    private ArticleChatSupplement() {
    }

    static List<ResourceVersionRef> uncovered(String canonical, List<ResourceSelection> required,
                                               List<ResourceVersionRef> candidates, int limit) {
        if (candidates.isEmpty()) return candidates;
        List<JsonNode> blocks = new ArrayList<>();
        Map<String, Integer> index = new HashMap<>();
        for (JsonNode node : ArticleAnchors.document(canonical).path("content")) {
            String id = id(node);
            if (!id.isBlank()) index.put(id, blocks.size());
            blocks.add(node);
        }
        var target = candidates.getFirst();
        BitSet covered = new BitSet(blocks.size());
        for (var selection : required) {
            if (!target.resourceId().equals(selection.resourceId()) || !target.version().equals(selection.version())
                    || selection.draftId() != null || selection.rangeRef() == null || !selection.rangeRef().startsWith(ArticleChatMarkdown.PREFIX)) continue;
            mark(selection.rangeRef().substring(ArticleChatMarkdown.PREFIX.length()).split(":", -1), blocks, index, covered);
        }
        var result = new LinkedHashSet<ResourceVersionRef>();
        for (var candidate : candidates) {
            if (!candidate.rangeRef().startsWith(EVIDENCE)) continue;
            String[] ends = candidate.rangeRef().substring(EVIDENCE.length()).split(":", -1);
            if (ends.length != 2) continue;
            Integer first = index.get(ends[0]);
            Integer last = index.get(ends[1]);
            if (first == null || last == null || first > last) continue;
            for (int start = covered.nextClearBit(first); start <= last; start = covered.nextClearBit(start)) {
                int nextCovered = covered.nextSetBit(start);
                int end = nextCovered < 0 ? last : Math.min(last, nextCovered - 1);
                if (id(blocks.get(start)).isBlank() || id(blocks.get(end)).isBlank()) break;
                result.add(new ResourceVersionRef(candidate.resourceType(), candidate.resourceId(), candidate.version(), null,
                        EVIDENCE + id(blocks.get(start)) + ":" + id(blocks.get(end)), candidate.contentDigest()));
                covered.set(start, end + 1);
                if (result.size() == limit) return List.copyOf(result);
            }
        }
        return List.copyOf(result);
    }

    private static void mark(String[] range, List<JsonNode> blocks, Map<String, Integer> index, BitSet covered) {
        if (range.length == 1 && range[0].equals("whole")) {
            covered.set(0, blocks.size());
        } else if (range.length >= 2 && index.containsKey(range[1])) {
            int start = index.get(range[1]);
            switch (range[0]) {
                case "chapter" -> {
                    int level = blocks.get(start).path("attrs").path("level").asInt(1);
                    int end = start + 1;
                    while (end < blocks.size() && !headingAtOrAbove(blocks.get(end), level)) end++;
                    covered.set(start, end);
                }
                case "range" -> covered.set(start);
                case "span" -> {
                    if (range.length == 5 && index.containsKey(range[3]) && index.get(range[3]) >= start) {
                        covered.set(start, index.get(range[3]) + 1);
                    }
                }
                default -> {
                }
            }
        }
    }

    private static String id(JsonNode node) {
        return node.path("attrs").path("nodeId").asString();
    }

    private static boolean headingAtOrAbove(JsonNode node, int level) {
        return node.path("type").asString().equals("heading") && node.path("attrs").path("level").asInt(1) <= level;
    }
}
