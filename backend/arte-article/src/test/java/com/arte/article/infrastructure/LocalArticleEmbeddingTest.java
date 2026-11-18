package com.arte.article.infrastructure;

import com.arte.ainew.infrastructure.provider.embedding.BgeSmallZhEmbeddingServiceImpl;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalArticleEmbeddingTest {
    @Test
    void usesTheExistingBgeModelAndCountsWithoutTruncation() throws Exception {
        try (var embedding = new LocalArticleEmbedding(new BgeSmallZhEmbeddingServiceImpl(), null, null)) {
            String query = "为这个句子生成表示以用于检索相关文章：怎么收回别人看文档的权限";
            float[] search = embedding.embed(query);
            float[] relevant = embedding.embed("撤销文章共享后，原有读者会失去访问权限。");
            float[] unrelated = embedding.embed("番茄洗净切块，加入锅中熬汤。");

            assertEquals(512, embedding.dimension());
            assertEquals(embedding.dimension(), search.length);
            assertTrue(embedding.tokenCount("字".repeat(600)) > 512);
            assertTrue(cosine(search, relevant) > cosine(search, unrelated));
        }
    }

    private static double cosine(float[] first, float[] second) {
        double dot = 0;
        double firstNorm = 0;
        double secondNorm = 0;
        for (int i = 0; i < first.length; i++) {
            dot += (double) first[i] * second[i];
            firstNorm += (double) first[i] * first[i];
            secondNorm += (double) second[i] * second[i];
        }
        return dot / Math.sqrt(firstNorm * secondNorm);
    }
}
