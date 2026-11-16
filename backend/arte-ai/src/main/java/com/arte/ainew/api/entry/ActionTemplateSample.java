package com.arte.ainew.api.entry;

import com.arte.ainew.common.validation.ContractChecks;

/**
 * 由任务发布者注册的公开合成资料，可供配置页试跑。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 14:00 ✾
 */
public record ActionTemplateSample(String entryId, String sampleId, String title, String version,
                                   String target, String before, String after) {

    public ActionTemplateSample {
        ContractChecks.id(entryId, "entryId");
        ContractChecks.id(sampleId, "sampleId");
        ContractChecks.id(version, "version");
        ContractChecks.text(title, "title", 160);
        ContractChecks.text(target, "target", 4096);
        if (before != null) ContractChecks.text(before, "before", 4096);
        if (after != null) ContractChecks.text(after, "after", 4096);
    }
}
