package com.arte.article.application;

import com.arte.ai.application.support.AdmissionException;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArticleChapterReviewPlanTest {
    @Test
    void freezesIntroductionAndEveryChapterIncludingTheLastBlock() {
        String canonical = """
                {"type":"doc","content":[
                  {"type":"paragraph","content":[{"type":"text","text":"导言"}]},
                  {"type":"heading","attrs":{"level":2},"content":[{"type":"text","text":"第一节"}]},
                  {"type":"paragraph","content":[{"type":"text","text":"正文"}]},
                  {"type":"heading","attrs":{"level":2},"content":[{"type":"text","text":"结尾"}]},
                  {"type":"paragraph","content":[{"type":"text","text":"附记"}]}
                ]}
                """;
        var target = target(canonical);
        var sources = ArticleChapterReviewPlan.freeze(target, canonical, 16_000);
        assertThat(sources).extracting(ResourceVersionRef::rangeRef)
                .containsExactly("@md1:review-blocks:0:1", "@md1:review-blocks:1:3", "@md1:review-blocks:3:5");
        assertThat(sources).allMatch(ref -> ref.version().equals("7") && ref.contentDigest().equals(target.contentDigest()));
        assertThat(sources).map(ref -> ArticleAiContextAdapter.fixedText(ref, canonical))
                .containsExactly("导言", "## 第一节\n\n正文", "## 结尾\n\n附记");
    }

    @Test
    void splitsAnOversizedTextWithoutBreakingUnicodeOrDroppingContent() {
        String text = "退款🙂".repeat(2_000);
        String canonical = """
                {"type":"doc","content":[{"type":"paragraph","content":[{"type":"text","text":"%s"}]}]}
                """.formatted(text);
        var sources = ArticleChapterReviewPlan.freeze(target(canonical), canonical, 16_000);
        assertThat(sources.size()).isGreaterThan(1);
        assertThat(sources).allMatch(ref -> ref.rangeRef().startsWith("@md1:review-text:"));
        assertThat(sources.stream().map(ref -> ArticleAiContextAdapter.fixedText(ref, canonical))
                .peek(value -> assertThat(value.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(5952))
                .collect(Collectors.joining())).isEqualTo(text);
        assertThatThrownBy(() -> ArticleChapterReviewPlan.freeze(target(canonical), canonical, 512))
                .isInstanceOf(AdmissionException.class);
    }

    private static ResourceVersionRef target(String canonical) {
        return new ResourceVersionRef("article", "article-1", "7", null, null, ContentDigests.sha256(canonical));
    }
}
