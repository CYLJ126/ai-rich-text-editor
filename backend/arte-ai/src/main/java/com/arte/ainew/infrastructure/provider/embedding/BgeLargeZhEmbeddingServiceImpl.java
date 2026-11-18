package com.arte.ainew.infrastructure.provider.embedding;

import com.arte.ainew.spi.gateway.LocalEmbeddingModel;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.util.List;

/**
 * <a href="https://huggingface.co/BAAI/bge-large-zh-v1.5">BAAI/bge-large-zh-v1.5</a>
 * BAAI/bge-large-zh-v1.5 嵌入向量
 * 维度：1024
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/6/29 17:17 ✾
 **/
@Slf4j
public class BgeLargeZhEmbeddingServiceImpl implements LocalEmbeddingModel {

    private final EmbeddingModel embeddingModel;

    public BgeLargeZhEmbeddingServiceImpl(EmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    @Override
    public String modelId() {
        return "BAAI/bge-large-zh-v1.5";
    }

    @Override
    public int getDimension() {
        return embeddingModel.dimensions();
    }

    @Override
    public float[] generateEmbedding(String text) {
        EmbeddingResponse response = embeddingModel.call(
                new EmbeddingRequest(List.of(text), EmbeddingOptions.builder().build())
        );
        return response.getResults().getFirst().getOutput();
    }

    @PostConstruct
    public void init() {
        log.info("BAAI/bge-large-zh-v1.5 嵌入向量模型维度：{}", getDimension());
    }
}
