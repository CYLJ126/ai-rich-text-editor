package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.tool.ToolBindingResolution;
import com.arte.ainew.pojo.tool.ToolBindingResult;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;

import java.util.function.Consumer;

/**
 * 读取固定工具绑定并复核当前发布与启用状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:08 ✾
 */
public interface ToolBindingCurrentReader {
    Mono<ToolBindingResult<ToolBindingResolution>> fixed(ExecutionOwner owner, DefinitionRef ref);

    default Mono<ToolBindingResult<ToolBindingResolution>> fixed(ExecutionOwner owner, DefinitionRef ref, Consumer<ToolCatalogStore.Batch> artifacts) {
        return fixed(owner, ref);
    }

    /** 只读预览当前方案，不保存解析材料。 */
    default Mono<ToolBindingResult<ToolBindingResolution>> inspect(ExecutionOwner owner, String bindingId) {
        return Mono.error(new UnsupportedOperationException("Read-only tool inspection is required"));
    }

    /** 同次读取可向受理准备提供已核验的发布材料。 */
    default Mono<ToolBindingResult<ToolBindingResolution>> inspect(ExecutionOwner owner, String bindingId, Consumer<ToolCatalogStore.Batch> artifacts) {
        return inspect(owner, bindingId);
    }

    /** 检查调用方指定的固定方案仍为当前生效项。 */
    default Mono<ToolBindingResult<ToolBindingResolution>> inspectActive(ExecutionOwner owner, DefinitionRef ref) {
        return Mono.error(new UnsupportedOperationException("Active tool bindings are not configured"));
    }
}
