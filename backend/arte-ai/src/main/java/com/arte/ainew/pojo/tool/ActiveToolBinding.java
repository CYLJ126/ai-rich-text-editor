package com.arte.ainew.pojo.tool;

import com.arte.core.pojo.reference.DefinitionRef;

/**
 * 一次明确启用所固定的 TOOL 版本和配置修订。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
public record ActiveToolBinding(DefinitionRef tool, DefinitionRef revision, DefinitionRef binding,
                                String name, String version) {
}
