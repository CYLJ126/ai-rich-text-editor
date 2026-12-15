package com.arte.article.application;

import com.arte.ai.application.support.AdmissionException;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.ResourceVersionRef;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.node.ArrayNode;

/** 为同一正式修订冻结有序且有界的原文章节或子范围。 */
public final class ArticleChapterReviewPlan {
    private static final int MAX_PARTS = 24;
    private static final int MIN_INPUT_TOKENS = 12_000;
    private static final String BLOCKS = ArticleChatMarkdown.PREFIX + "review-blocks:";
    private static final String TEXT = ArticleChatMarkdown.PREFIX + "review-text:";

    private ArticleChapterReviewPlan() {
    }

    public static List<ResourceVersionRef> freeze(ResourceVersionRef target, String canonical, long inputTokens) {
        return freeze(target, canonical, inputTokens, List.of());
    }

    public static List<ResourceVersionRef> freeze(ResourceVersionRef target, String canonical, long inputTokens, List<String> chapterIds) {
        if (inputTokens < MIN_INPUT_TOKENS) throw capacity();
        // JSON 资料转义、动作提示词和汇总指令都要占用输入预算。
        long maxBytes = Math.min(24_000, (inputTokens - 4_096) / 2);
        var content = ArticleAnchors.document(canonical).path("content");
        if (!(content instanceof ArrayNode array)) throw capacity();
        var blocks = new ArrayList<JsonNode>();
        array.forEach(blocks::add);
        List<ResourceVersionRef> sources = new ArrayList<>();
        var selected = Set.copyOf(chapterIds);
        if (selected.isEmpty()) {
            append(sources, target, blocks, 0, blocks.size(), maxBytes);
        } else {
            int matched = 0;
            int coveredTo = 0;
            for (int index = 0; index < blocks.size(); index++) {
                var block = blocks.get(index);
                if (!block.path("type").asString().equals("heading")) continue;
                String headingId = block.path("attrs").path("nodeId").asString();
                if (!selected.contains(headingId)) continue;
                matched++;
                if (index < coveredTo) continue;
                coveredTo = ArticleSections.end(array, headingId);
                append(sources, target, blocks, index, coveredTo, maxBytes);
            }
            if (matched != selected.size()) throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED);
        }
        if (sources.isEmpty()) throw capacity();
        return List.copyOf(sources);
    }

    private static void append(List<ResourceVersionRef> sources, ResourceVersionRef target, List<JsonNode> blocks,
                               int from, int to, long maxBytes) {
        int start = from;
        long used = 0;
        for (int index = from; index < to; index++) {
            var block = blocks.get(index);
            long bytes = bytes(ArticleChatMarkdown.renderBlocks(List.of(block)));
            boolean heading = block.path("type").asString().equals("heading");
            if (index > start && (heading || used + bytes + 2 > maxBytes)) {
                if (used > 0) add(sources, target, BLOCKS + start + ":" + index);
                start = index;
                used = 0;
            }
            if (bytes > maxBytes) {
                split(sources, target, block, index, maxBytes);
                start = index + 1;
            } else {
                used += used == 0 ? bytes : bytes + 2;
            }
        }
        if (start < to && used > 0) add(sources, target, BLOCKS + start + ":" + to);
    }

    private static void split(List<ResourceVersionRef> sources, ResourceVersionRef target, JsonNode block,
                              int index, long maxBytes) {
        String text = ArticleChatMarkdown.reviewTextSource(block);
        if (text.isEmpty()) throw capacity();
        for (int start = 0; start < text.length();) {
            int low = 1;
            int high = Math.min((int) maxBytes, text.codePointCount(start, text.length()));
            int best = start;
            while (low <= high) {
                int amount = (low + high) / 2;
                int end = text.offsetByCodePoints(start, amount);
                if (bytes(ArticleChatMarkdown.reviewText(block, start, end)) <= maxBytes) {
                    best = end;
                    low = amount + 1;
                } else {
                    high = amount - 1;
                }
            }
            if (best == start) throw capacity();
            if (!ArticleChatMarkdown.reviewText(block, start, best).isBlank()) add(sources, target, TEXT + index + ":" + start + ":" + best);
            start = best;
        }
    }

    private static void add(List<ResourceVersionRef> sources, ResourceVersionRef target, String range) {
        if (sources.size() >= MAX_PARTS) throw capacity();
        sources.add(new ResourceVersionRef(target.resourceType(), target.resourceId(), target.version(),
                null, range, target.contentDigest()));
    }

    private static long bytes(String markdown) {
        return markdown.isBlank() ? 0 : markdown.getBytes(StandardCharsets.UTF_8).length;
    }

    private static AdmissionException capacity() {
        return new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
    }
}
