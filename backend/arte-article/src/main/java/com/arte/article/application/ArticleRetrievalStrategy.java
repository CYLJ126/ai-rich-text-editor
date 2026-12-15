package com.arte.article.application;

import com.arte.article.spi.ArticleSemanticIndex.Hit;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 为同篇文章检索生成有界查询线索，并对授权候选进行本地重排。 */
final class ArticleRetrievalStrategy {
    private static final Pattern FOLLOW_UP = Pattern.compile("^(那|那么|它|这里|这个|该|其中|上述|前者|后者|这些|还有|是否还|and\\b|what about\\b|how about\\b|it\\b).*",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern SPLIT = Pattern.compile("[；;？?\\n]|(?:以及|同时|另请|分别说明|并比较)");
    private static final Pattern WORD = Pattern.compile("[\\p{IsHan}]+|[\\p{L}\\p{N}]+");
    private static final int FOLLOW_UP_CHARS = 256;
    private static final int MAX_BRANCHES = 3;

    private ArticleRetrievalStrategy() {
    }

    static String rewrite(String question, String previousQuestion) {
        if (previousQuestion == null || previousQuestion.isBlank() || !isFollowUp(question)) return question;
        String clean = previousQuestion.strip();
        int end = clean.offsetByCodePoints(0, Math.min(FOLLOW_UP_CHARS, clean.codePointCount(0, clean.length())));
        return clean.substring(0, end) + "\n" + question;
    }

    static boolean isFollowUp(String question) {
        return question.length() <= 80 && FOLLOW_UP.matcher(question).matches();
    }

    static List<String> queries(String question, boolean multiChapter) {
        if (!multiChapter) return List.of(question);
        var queries = new LinkedHashSet<String>();
        queries.add(question);
        for (String raw : SPLIT.split(question)) {
            String branch = raw.strip();
            if (branch.codePointCount(0, branch.length()) >= 6) queries.add(branch);
            if (queries.size() == MAX_BRANCHES) break;
        }
        return List.copyOf(queries);
    }

    static List<Hit> merge(List<List<Hit>> branches, int limit) {
        Map<Passage, Rank> ranks = new HashMap<>();
        for (int branch = 0; branch < branches.size(); branch++) {
            var hits = branches.get(branch);
            for (int i = 0; i < hits.size(); i++) {
                var hit = hits.get(i);
                double score = (branch == 0 ? 1.2 : 1.0) / (8 + i + 1);
                ranks.merge(new Passage(hit.chunkId(), hit.from(), hit.to()), new Rank(hit, score),
                        (old, next) -> new Rank(old.hit(), old.score() + next.score()));
            }
        }
        return ranks.values().stream().sorted(Comparator.comparingDouble(Rank::score).reversed()
                        .thenComparing(item -> item.hit().chunkId()).thenComparingInt(item -> item.hit().from())
                        .thenComparingInt(item -> item.hit().to()))
                .limit(limit).map(Rank::hit).toList();
    }

    static List<Hit> rerank(String question, List<Hit> candidates, Function<Hit, String> evidence) {
        Set<String> terms = terms(question);
        if (terms.isEmpty()) return candidates;
        return java.util.stream.IntStream.range(0, candidates.size()).mapToObj(i -> {
                    Hit hit = candidates.get(i);
                    Set<String> source = terms(evidence.apply(hit));
                    double coverage = (double) terms.stream().filter(source::contains).count() / terms.size();
                    return new Rank(hit, 1.0 / (8 + i + 1) + coverage * 0.10);
                }).sorted(Comparator.comparingDouble(Rank::score).reversed()).map(Rank::hit).toList();
    }

    private static Set<String> terms(String text) {
        var terms = new LinkedHashSet<String>();
        var matcher = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String word = matcher.group();
            int[] points = word.codePoints().toArray();
            if (points.length > 1 && Character.UnicodeScript.of(points[0]) == Character.UnicodeScript.HAN) {
                for (int i = 0; i + 1 < points.length; i++) terms.add(new String(points, i, 2));
            } else if (points.length > 1) {
                terms.add(word);
            }
        }
        return terms;
    }

    private record Passage(String id, int from, int to) {
    }

    private record Rank(Hit hit, double score) {
    }
}
