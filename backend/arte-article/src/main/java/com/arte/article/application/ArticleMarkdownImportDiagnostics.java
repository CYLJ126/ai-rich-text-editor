package com.arte.article.application;

import org.commonmark.node.Node;
import org.commonmark.node.SourceSpan;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static com.arte.article.application.ArticleMarkdownArchive.*;

/**
 * 跟踪 Markdown 源位置，汇总修复、兼容处理与阻断问题。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 18:39 ✾
 */
final class ArticleMarkdownImportDiagnostics {
    private static final int MAX_DETAILS_PER_CODE = 50;
    private static final int MAX_DETAILS_PER_KIND = 60;
    private static final int MAX_EXCERPT = 240;

    private final String path;
    private final List<String> lines;
    private final Map<JsonNode, Node> origins = new IdentityHashMap<>();
    private final List<Issue> issues = new ArrayList<>();
    private final Map<IssueKind, Integer> counts = new EnumMap<>(IssueKind.class);
    private final Map<String, Integer> detailsByCode = new HashMap<>();

    ArticleMarkdownImportDiagnostics(String path, String source) {
        this.path = path;
        this.lines = source.lines().toList();
    }

    void origin(JsonNode content, Node source) {
        origins.putIfAbsent(content, source);
    }

    Node origin(JsonNode content) {
        return origins.get(content);
    }

    void issue(IssueKind kind, String code, Node source, String message, String resource) {
        int total = counts.merge(kind, 1, Integer::sum);
        int sameCode = detailsByCode.merge(kind.name() + ":" + code, 1, Integer::sum);
        if (sameCode > MAX_DETAILS_PER_CODE || (total > MAX_DETAILS_PER_KIND && sameCode > 1)) {
            return;
        }
        List<SourceSpan> spans = spans(source);
        String excerpt = sourceText(source);
        if (excerpt.isBlank() && source != null) {
            excerpt = sourceText(source.getParent());
        }
        if (excerpt.length() > MAX_EXCERPT) {
            excerpt = excerpt.substring(0, MAX_EXCERPT) + "…";
        }
        issues.add(new Issue(kind, code, spans.isEmpty() ? null : spans.getFirst().getLineIndex() + 1,
                spans.isEmpty() ? null : spans.getLast().getLineIndex() + 1,
                message, excerpt.isBlank() ? null : excerpt, limitedResource(resource)));
    }

    private static String limitedResource(String resource) {
        return resource != null && resource.length() > MAX_EXCERPT ? resource.substring(0, MAX_EXCERPT) + "…" : resource;
    }

    String sourceText(Node node) {
        List<SourceSpan> spans = spans(node);
        if (spans.isEmpty()) {
            return "";
        }
        SourceSpan first = spans.getFirst();
        SourceSpan last = spans.getLast();
        if (first.getLineIndex() >= lines.size() || last.getLineIndex() >= lines.size()) {
            return "";
        }
        if (first.getLineIndex() == last.getLineIndex()) {
            String line = lines.get(first.getLineIndex());
            return line.substring(Math.min(line.length(), first.getColumnIndex()), Math.min(line.length(), last.getColumnIndex() + last.getLength()));
        }
        String head = lines.get(first.getLineIndex());
        StringBuilder result = new StringBuilder(head.substring(Math.min(head.length(), first.getColumnIndex())));
        for (int line = first.getLineIndex() + 1; line < last.getLineIndex(); line++) {
            result.append('\n').append(lines.get(line));
        }
        String tail = lines.get(last.getLineIndex());
        return result.append('\n').append(tail, 0, Math.min(tail.length(), last.getColumnIndex() + last.getLength())).toString();
    }

    FileReview review(Integer references) {
        return new FileReview(path, references, counts.getOrDefault(IssueKind.REPAIRED, 0),
                counts.getOrDefault(IssueKind.COMPATIBLE, 0), counts.getOrDefault(IssueKind.BLOCKING, 0),
                List.copyOf(issues));
    }

    private static List<SourceSpan> spans(Node node) {
        for (Node current = node; current != null; current = current.getParent()) {
            if (!current.getSourceSpans().isEmpty()) {
                return current.getSourceSpans();
            }
        }
        return List.of();
    }
}
