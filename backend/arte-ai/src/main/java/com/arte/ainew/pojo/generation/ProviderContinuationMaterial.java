package com.arte.ainew.pojo.generation;

import com.arte.ainew.common.validation.ContractChecks;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.Objects;

/**
 * 单轮供应商原始材料，仅在适配层和内部续传存储之间传递。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 17:13 ✾
 */
public record ProviderContinuationMaterial(String messageDigest, @JsonIgnore byte[] payload) {

    public static final int MAX_BYTES = 1_048_576;
    public static final int MAX_PRIOR_ROUNDS = 31;

    public ProviderContinuationMaterial {
        ContractChecks.digest(messageDigest, "messageDigest");
        ContractChecks.range(Objects.requireNonNull(payload).length, "payload length", 1, MAX_BYTES);
        payload = payload.clone();
    }

    @Override
    @JsonIgnore
    public byte[] payload() {
        return payload.clone();
    }

    public int size() {
        return payload.length;
    }

    @Override
    public String toString() {
        return "ProviderContinuationMaterial[redacted]";
    }
}
