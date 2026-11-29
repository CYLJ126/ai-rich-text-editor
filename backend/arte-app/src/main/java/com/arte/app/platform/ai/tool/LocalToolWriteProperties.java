package com.arte.app.platform.ai.tool;


/**
 * 业务写工具默认关闭；S3-04／05 核对闭环验收前仅供隔离开发验收显式启用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 09:48 ✾
 */
public record LocalToolWriteProperties(boolean enabled) {
}
