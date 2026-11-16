package com.arte.ainew.api.entry;

import java.util.Objects;

/**
 * 由业务模块发布的一组任务配置和执行定义。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
public record WritingActionRegistration(ActionPresetDefinition preset, WritingActionDefinition action) {

    public WritingActionRegistration {
        Objects.requireNonNull(preset);
        Objects.requireNonNull(action);
        if (!preset.definitionRef().equals(action.action())) {
            throw new IllegalArgumentException("Writing action registration references must match");
        }
    }
}
