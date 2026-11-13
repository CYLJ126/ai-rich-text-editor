package com.arte.article.infrastructure;

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import com.arte.ai.api.EmbeddingService;
import com.arte.ai.service.embedding.BgeLargeZhEmbeddingServiceImpl;
import com.arte.ai.service.embedding.BgeSmallZhEmbeddingServiceImpl;
import com.arte.article.spi.ArticleEmbeddingPort;
import com.arte.core.utils.ContentDigests;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * 文章本地嵌入向量实现
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/13 17:40 ✾
 */
public final class LocalArticleEmbedding implements ArticleEmbeddingPort, AutoCloseable {

    private final EmbeddingService model;
    private final HuggingFaceTokenizer tokenizer;
    private final String version;

    public LocalArticleEmbedding(EmbeddingService model, Resource weights, Resource tokenizerResource) throws IOException {
        this.model = model;
        String name;
        if (model instanceof BgeSmallZhEmbeddingServiceImpl) {
            name = "BAAI/bge-small-zh-v1.5";
            weights = new ClassPathResource("bge-small-zh-v1.5.onnx");
            tokenizerResource = new ClassPathResource("bge-small-zh-v1.5-tokenizer.json");
        } else if (model instanceof BgeLargeZhEmbeddingServiceImpl) {
            name = "BAAI/bge-large-zh-v1.5";
            requireLocal(weights);
            requireLocal(tokenizerResource);
        } else {
            throw new IllegalArgumentException("Article semantic search requires a local BGE model");
        }
        version = ContentDigests.key(name, digest(weights), digest(tokenizerResource));
        try (InputStream stream = tokenizerResource.getInputStream()) {
            tokenizer = HuggingFaceTokenizer.newInstance(stream, Map.of(
                    "truncation", "DO_NOT_TRUNCATE", "padding", "DO_NOT_PAD", "addSpecialTokens", "true"));
        }
    }

    @Override
    public String modelVersion() {
        return version;
    }

    @Override
    public int dimension() {
        return model.getDimension();
    }

    @Override
    public int tokenCount(String text) {
        return tokenizer.encode(text).getIds().length;
    }

    @Override
    public float[] embed(String text) {
        return model.generateEmbedding(text);
    }

    @Override
    public void close() {
        tokenizer.close();
    }

    private static void requireLocal(Resource resource) throws IOException {
        if (resource == null || !(resource instanceof ClassPathResource || "file".equals(resource.getURI().getScheme()))) {
            throw new IllegalArgumentException("Article semantic search requires local ONNX weights and tokenizer");
        }
    }

    private static String digest(Resource resource) throws IOException {
        try (DigestInputStream stream = new DigestInputStream(resource.getInputStream(), MessageDigest.getInstance("SHA-256"))) {
            stream.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(stream.getMessageDigest().digest());
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
