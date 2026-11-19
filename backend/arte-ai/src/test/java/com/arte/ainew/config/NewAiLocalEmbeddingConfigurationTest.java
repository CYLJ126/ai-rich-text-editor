package com.arte.ainew.config;

import com.arte.ainew.spi.gateway.LocalEmbeddingModel;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class NewAiLocalEmbeddingConfigurationTest {
    @Test
    public void disabledConfigurationDoesNotInitializeAModel() {
        try (var context = new AnnotationConfigApplicationContext(NewAiLocalEmbeddingConfiguration.class)) {
            assertTrue(context.getBeansOfType(LocalEmbeddingModel.class).isEmpty());
        }
    }

    @Test
    public void smallModelNeedsOnlyTheCurrentConfiguration() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "arte.ai-new-local-embedding.enabled", "true",
                    "arte.ai-new-local-embedding.provider", "bge-small")));
            context.register(NewAiLocalEmbeddingConfiguration.class);
            context.refresh();
            var model = context.getBean(LocalEmbeddingModel.class);
            assertEquals("BAAI/bge-small-zh-v1.5", model.modelId());
            assertEquals(512, model.generateEmbedding("文章语义检索").length);
        }
    }

    @Test
    public void largeModelRequiresExplicitLocalResources() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "arte.ai-new-local-embedding.enabled", "true",
                    "arte.ai-new-local-embedding.provider", "bge-large",
                    "arte.ai-new-local-embedding.model-uri", "file:/missing/arte-model.onnx",
                    "arte.ai-new-local-embedding.tokenizer-uri", "file:/missing/arte-tokenizer.json")));
            context.register(NewAiLocalEmbeddingConfiguration.class);
            assertThrows(RuntimeException.class, context::refresh);
        }
    }
}
