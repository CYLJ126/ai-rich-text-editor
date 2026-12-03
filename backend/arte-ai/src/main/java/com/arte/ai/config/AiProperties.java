package com.arte.ai.config;

import com.arte.ai.common.validation.ContractChecks;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

/**
 * AI 模块部署参数。模型、授权、连接、费率和预算定义只从数据库控制面读取。
 *
 * @param enabled AI 启用开关
 * @param releaseRef 部署发布标识
 * @param limits 执行限制的部署上限
 * @param automation 写作自动化开关
 * @param vision 图片输入配置
 * @param imageGeneration 聊天生图配置
 * @param images 图片存储配置
 */
@ConfigurationProperties(prefix = "arte.ai", ignoreUnknownFields = false)
public record AiProperties(boolean enabled, String releaseRef,
                           Limits limits, Automation automation, Vision vision, ImageGeneration imageGeneration, Images images) {

    public AiProperties(boolean enabled, String releaseRef, Limits limits) {
        this(enabled, releaseRef, limits, null);
    }

    public AiProperties(boolean enabled, String releaseRef, Limits limits, Automation automation) {
        this(enabled, releaseRef, limits, automation, null, null, null);
    }

    @ConstructorBinding
    public AiProperties {
        limits = limits == null ? defaultLimits() : limits;
        automation = automation == null ? new Automation(false, false) : automation;
        if (enabled) ContractChecks.id(releaseRef, "releaseRef");
    }

    public static Limits defaultLimits() {
        return new Limits(65_536, 4096, 1_048_576, Duration.ofMinutes(2), Duration.ofMinutes(15));
    }

    /**
     * 控制写作自动化及证据审阅 Agent。
     *
     * @param enabled 是否启用写作自动化
     * @param agentEnabled 是否启用证据审阅 Agent
     */
    public record Automation(boolean enabled, boolean agentEnabled) {
    }

    /**
     * 控制聊天图片输入的启用状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 14:49 ✾
     */
    public record Vision(boolean enabled) {
    }

    /**
     * 控制聊天生图的启用状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 14:49 ✾
     */
    public record ImageGeneration(boolean enabled) {
    }

    /**
     * 图片存储后端、目录、大小限制与七牛专用配置。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 14:49 ✾
     */
    public record Images(String storage, String localRoot, Integer maxUploadBytes, Long maxDerivativeBytes, Qiniu qiniu) {
    }

    /**
     * AI 图片单独使用七牛时的一组覆盖配置。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 14:49 ✾
     */
    public record Qiniu(String accessKey, String secretKey, String bucket, String origin) {
        @Override
        public String toString() {
            return "AI image Qiniu settings";
        }
    }

    /**
     * 配置 AI 执行的输入、输出、超时及输入快照有效期上限。
     *
     * @param maxInputBytes     最大输入字节数，默认 65,536
     * @param maxOutputTokens   单次模型调用允许的最大输出 Token 数，默认 4,096
     * @param maxOutputBytes    单次执行允许的最大输出字节数，默认 1,048,576
     * @param maximumTimeout    单次执行的最大超时时长，默认 2 分钟
     * @param snapshotRetention 输入快照有效时长，默认 15 分钟，不能短于 maximumTimeout；到期禁止新调用，不表示立即删除数据
     */
    public record Limits(int maxInputBytes, int maxOutputTokens, long maxOutputBytes,
                         Duration maximumTimeout, Duration snapshotRetention) {
        public Limits {
            ContractChecks.range(maxInputBytes, "maxInputBytes", 1, 1_000_000);
            ContractChecks.range(maxOutputTokens, "maxOutputTokens", 1, 1_000_000);
            ContractChecks.range(maxOutputBytes, "maxOutputBytes", 1, 32 * 1024 * 1024);
            ContractChecks.require(maximumTimeout != null && maximumTimeout.compareTo(Duration.ofSeconds(1)) >= 0
                    && maximumTimeout.compareTo(Duration.ofHours(1)) <= 0, "Invalid maximum timeout");
            ContractChecks.require(snapshotRetention != null && snapshotRetention.compareTo(maximumTimeout) >= 0
                    && snapshotRetention.compareTo(Duration.ofDays(30)) <= 0, "Invalid snapshot retention");
        }
    }

}
