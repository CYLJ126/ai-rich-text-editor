package com.arte.ainew.config;

import com.arte.ainew.infrastructure.provider.embedding.BgeLargeZhEmbeddingServiceImpl;
import com.arte.ainew.infrastructure.provider.embedding.BgeSmallZhEmbeddingServiceImpl;
import com.arte.ainew.spi.gateway.LocalEmbeddingModel;
import org.springframework.ai.transformers.TransformersEmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.Resource;

import java.util.Map;

/**
 * 显式装配本地嵌入模型。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 20:26 ✾
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "arte.ai-new-local-embedding", name = "enabled", havingValue = "true")
public class NewAiLocalEmbeddingConfiguration {

    @Bean
    @ConditionalOnMissingBean(LocalEmbeddingModel.class)
    @ConditionalOnProperty(prefix = "arte.ai-new-local-embedding", name = "provider", havingValue = "bge-small")
    LocalEmbeddingModel smallLocalEmbeddingModel() {
        return new BgeSmallZhEmbeddingServiceImpl();
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-new-local-embedding", name = "provider", havingValue = "bge-large", matchIfMissing = true)
    TransformersEmbeddingModel localTransformerEmbeddingModel(
            @Value("${arte.ai-new-local-embedding.model-uri}") Resource weights,
            @Value("${arte.ai-new-local-embedding.tokenizer-uri}") Resource tokenizer,
            @Value("${arte.ai-new-local-embedding.gpu-device-id:-1}") int device) throws Exception {
        if (!weights.exists() || !tokenizer.exists()
                || !"file".equals(weights.getURI().getScheme()) || !"file".equals(tokenizer.getURI().getScheme())) {
            throw new IllegalArgumentException("Local embedding requires readable local model and tokenizer files");
        }
        TransformersEmbeddingModel model = new TransformersEmbeddingModel();
        model.setModelResource(weights);
        model.setTokenizerResource(tokenizer);
        model.setGpuDeviceId(device);
        model.setTokenizerOptions(Map.of("padding", "true"));
        return model;
    }

    @Bean
    @ConditionalOnMissingBean(LocalEmbeddingModel.class)
    @ConditionalOnProperty(prefix = "arte.ai-new-local-embedding", name = "provider", havingValue = "bge-large", matchIfMissing = true)
    LocalEmbeddingModel largeLocalEmbeddingModel(TransformersEmbeddingModel model) {
        return new BgeLargeZhEmbeddingServiceImpl(model);
    }
}
