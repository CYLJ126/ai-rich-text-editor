package com.arte.article.application;

import com.arte.article.spi.ArticleSemanticIndex.Hit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ArticleRetrievalStrategyTest {
    @Test
    void rewritesOnlyShortFollowUpsWithAnAvailablePriorQuestion() {
        assertThat(ArticleRetrievalStrategy.rewrite("那如何退款？", "快捷支付如何鉴权？"))
                .isEqualTo("快捷支付如何鉴权？\n那如何退款？");
        assertThat(ArticleRetrievalStrategy.rewrite("快捷支付如何退款？", "无关问题")).isEqualTo("快捷支付如何退款？");
        assertThat(ArticleRetrievalStrategy.rewrite("那如何退款？", null)).isEqualTo("那如何退款？");
        assertThat(ArticleRetrievalStrategy.rewrite("那如何退款？", "🧪".repeat(257)))
                .isEqualTo("🧪".repeat(256) + "\n那如何退款？");
    }

    @Test
    void branchesAreBoundedAndRepeatedEvidenceAppearsOnce() {
        String query = "什么是账户支付；以及如何做支付退款；同时说明异常流程；另请提供授权方式";
        assertThat(ArticleRetrievalStrategy.queries(query, false)).containsExactly(query);
        assertThat(ArticleRetrievalStrategy.queries(query, true))
                .containsExactly(query, "什么是账户支付", "如何做支付退款");
        Hit first = hit("first", 100);
        Hit second = hit("second", 100);
        Hit otherRange = hit("second", 110);
        assertThat(ArticleRetrievalStrategy.merge(List.of(List.of(first, second), List.of(second, otherRange)), 3))
                .containsExactly(second, first, otherRange);
    }

    @Test
    void reranksOnlyExistingEvidenceAndLeavesTiesInOriginalOrder() {
        Hit first = hit("first", 100);
        Hit second = hit("second", 100);
        assertThat(ArticleRetrievalStrategy.rerank("支付退款", List.of(first, second),
                hit -> hit == second ? "支付退款后的余额" : "交易历史")).containsExactly(second, first);
        assertThat(ArticleRetrievalStrategy.rerank("?", List.of(first, second), Hit::chunkId)).containsExactly(first, second);
    }

    private static Hit hit(String id, int end) {
        return new Hit(null, 1, 1, 1, id, 0, end, 0.5);
    }
}
