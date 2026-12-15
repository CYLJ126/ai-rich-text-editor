package com.arte.article.application;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleSemanticIndex.Hit;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 为文章问答融合已通过范围、修订及权限复核的词法和向量命中。 */
final class ArticlePassageRanker {
    private static final int QUESTION_RRF_OFFSET = 8;
    private static final double QUESTION_LEXICAL_WEIGHT = 1.2;
    private static final double QUESTION_AGREEMENT_WEIGHT = 0.05;
    private static final double QUESTION_ARTICLE_LEXICAL_WEIGHT = 1.25;
    private static final int QUESTION_SHORT_PASSAGE_LENGTH = 80;
    private static final double QUESTION_SHORT_PASSAGE_DISCOUNT = 0.6;
    private static final int QUESTION_EVIDENCE_LIMIT = 5;
    private static final int QUESTION_VECTOR_LEADERS = 2;
    private static final Comparator<Ranked> PASSAGE_TIE_BREAKER = Comparator
            .comparing((Ranked item) -> item.target().articleId()).thenComparing(item -> item.passage().chunkId())
            .thenComparingInt(item -> item.passage().from()).thenComparingInt(item -> item.passage().to());

    private ArticlePassageRanker() {
    }

    private record Version(Target target, long version, long fence) {
        private Version(Hit hit) {
            this(hit.target(), hit.version(), hit.fence());
        }
    }

    private record Ranked(Target target, Hit passage, double score) {
    }

    private record PassageKey(Version version, String chunk, int from, int to) {
        private PassageKey(Hit hit) {
            this(new Version(hit), hit.chunkId(), hit.from(), hit.to());
        }
    }

    static List<Hit> rank(List<Hit> text, List<Hit> vectors) {
        Map<PassageKey, Ranked> scores = new HashMap<>();
        scorePassageBranch(scores, text, QUESTION_LEXICAL_WEIGHT);
        Map<Version, Double> articleLexicalScores = new HashMap<>();
        scores.forEach((key, ranked) -> articleLexicalScores.merge(key.version(), ranked.score(), Math::max));
        scorePassageBranch(scores, vectors, 1.0);
        var passageScores = scores.values().stream().map(ranked -> {
            var passage = ranked.passage();
            int passageLength = Math.clamp(passage.to() - passage.from(), 0, QUESTION_SHORT_PASSAGE_LENGTH);
            double shortfall = 1.0 - (double) passageLength / QUESTION_SHORT_PASSAGE_LENGTH;
            double passageWeight = 1.0 - QUESTION_SHORT_PASSAGE_DISCOUNT * shortfall;
            return new Ranked(ranked.target(), passage, passageWeight * ranked.score());
        }).toList();
        var fused = passageScores.stream().map(ranked -> {
                    // Use the strongest lexical passage once per article version, even when many passages match.
                    double articleScore = articleLexicalScores.getOrDefault(new Version(ranked.passage()), 0.0);
                    return new Ranked(ranked.target(), ranked.passage(), ranked.score()
                            + QUESTION_ARTICLE_LEXICAL_WEIGHT * articleScore);
                }).sorted(Comparator.comparingDouble(Ranked::score).reversed().thenComparing(PASSAGE_TIE_BREAKER))
                .map(Ranked::passage).toList();
        return retainIndependentVectorPassage(fused, passageScores, vectors);
    }

    private static List<Hit> retainIndependentVectorPassage(List<Hit> fused, List<Ranked> passageScores,
                                                            List<Hit> vectors) {
        if (fused.size() <= QUESTION_EVIDENCE_LIMIT || vectors.isEmpty()) return fused;
        var dominant = fused.getFirst().target();
        if (fused.subList(0, QUESTION_EVIDENCE_LIMIT).stream().anyMatch(hit -> !hit.target().equals(dominant))) {
            return fused;
        }
        var vectorLeaders = vectors.stream().map(PassageKey::new).distinct().limit(QUESTION_VECTOR_LEADERS).toList();
        var displaced = passageScores.stream()
                .sorted(Comparator.comparingDouble(Ranked::score).reversed().thenComparing(PASSAGE_TIE_BREAKER))
                .limit(QUESTION_EVIDENCE_LIMIT).map(Ranked::passage)
                .filter(hit -> !hit.target().equals(dominant) && vectorLeaders.contains(new PassageKey(hit)))
                .findFirst();
        if (displaced.isEmpty()) return fused;
        // Preserve one independently competitive passage without reordering the leading four.
        var guarded = new ArrayList<>(fused);
        guarded.remove(displaced.get());
        guarded.add(QUESTION_EVIDENCE_LIMIT - 1, displaced.get());
        return List.copyOf(guarded);
    }

    private static void scorePassageBranch(Map<PassageKey, Ranked> scores, List<Hit> branch, double weight) {
        Set<PassageKey> seen = new HashSet<>();
        int rank = 0;
        for (Hit hit : branch) {
            var key = new PassageKey(hit);
            if (!seen.add(key)) continue;
            double score = weight / (QUESTION_RRF_OFFSET + ++rank);
            // A strong rank in either branch carries more weight than weak agreement between branches.
            scores.merge(key, new Ranked(hit.target(), hit, score), (left, right) -> {
                double strongest = Math.max(left.score(), right.score());
                double agreement = Math.min(left.score(), right.score());
                return new Ranked(left.target(), left.passage(), strongest + QUESTION_AGREEMENT_WEIGHT * agreement);
            });
        }
    }
}
