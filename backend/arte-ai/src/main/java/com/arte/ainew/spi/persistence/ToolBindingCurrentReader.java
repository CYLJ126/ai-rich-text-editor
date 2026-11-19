package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.tool.ToolBindingResolution;
import com.arte.ainew.pojo.tool.ToolBindingResult;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;

/**
 * 读取固定工具绑定并复核当前发布与启用状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:08 ✾
 */
public interface ToolBindingCurrentReader {
    Mono<ToolBindingResult<ToolBindingResolution>> fixed(ExecutionOwner owner, DefinitionRef ref);
}
