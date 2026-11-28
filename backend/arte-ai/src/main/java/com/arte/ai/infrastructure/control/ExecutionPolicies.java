package com.arte.ai.infrastructure.control;

import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.control.AiExecutionPolicy;

/**
 * 迁移期类型转换
 * <p>
 * 公共业务端口不暴露配置记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/30 15:00 ✾
 */
public final class ExecutionPolicies {

    private ExecutionPolicies() {
    }

    public static AiExecutionPolicy from(AiProperties.Limits value) {
        return new AiExecutionPolicy(value.maxInputBytes(), value.maxOutputTokens(), value.maxOutputBytes(),
                value.maximumTimeout(), value.snapshotRetention());
    }

    public static AiProperties.Limits legacy(AiExecutionPolicy value) {
        return new AiProperties.Limits(value.maxInputBytes(), value.maxOutputTokens(), value.maxOutputBytes(),
                value.maximumTimeout(), value.snapshotRetention());
    }
}
