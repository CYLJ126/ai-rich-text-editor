package com.arte.ainew.spi.gateway;

/**
 * Local embedding inference used by resource indexing adapters.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 20:26 ✾
 */
public interface LocalEmbeddingModel {

    String modelId();

    int getDimension();

    float[] generateEmbedding(String text);
}
