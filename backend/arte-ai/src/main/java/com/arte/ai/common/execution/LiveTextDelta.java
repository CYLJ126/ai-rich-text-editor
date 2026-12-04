package com.arte.ai.common.execution;

import com.arte.ai.common.validation.ContractChecks;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.springframework.http.codec.ServerSentEvent;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/**
 * 模型文字的非耐久预览，不携带事件 sequence，也不证明调用成功或已结算。
 * offset 是本 Attempt 输出中的 UTF-16 起始偏移；重复／乱序或缺失片段由浏览器结合耐久 OUTPUT 修复。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/8 05:00 ✾
 */
public record LiveTextDelta(ExecutionOwner owner, String executionId, String attemptId, int offset, String text) {
    public static final int MAX_CHARS = 256;
    public static final String SSE_EVENT = "text-delta";
    private static final int SSE_OVERHEAD = ServerSentEvent.builder("").event(SSE_EVENT).build().format().length() + "\n\n".length();
    private static final JsonMapper SSE_JSON = JsonMapper.builder().build();

    public LiveTextDelta {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(executionId, "executionId");
        ContractChecks.id(attemptId, "attemptId");
        Objects.requireNonNull(text, "text");
        ContractChecks.range(text.length(), "text.length", 1, MAX_CHARS);
        ContractChecks.range(offset, "offset", 0, ContractChecks.MAX_TEXT_CHARS - text.length());
    }

    public String sseData() {
        return SSE_JSON.writeValueAsString(Map.of("executionId", executionId, "attemptId", attemptId,
                "offset", offset, "text", text));
    }

    public int sseFrameBytes() {
        // 紧凑 JSON 的换行已转义，Spring 只写一个 data 字段。
        return SSE_OVERHEAD + sseData().getBytes(StandardCharsets.UTF_8).length;
    }
}
