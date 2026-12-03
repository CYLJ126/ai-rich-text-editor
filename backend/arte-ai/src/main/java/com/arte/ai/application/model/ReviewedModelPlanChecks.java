package com.arte.ai.application.model;

import com.arte.ai.infrastructure.control.ControlDefinitionChecks;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.model.ReviewedModelPlan;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.serialize.CanonicalJson;

/**
 * 模型审核方案检查
 * <p>
 * 将审核规格适配为网关兼容性检查的本地元数据；不持久化或发布执行定义。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/03 12:50 ✾
 */
public final class ReviewedModelPlanChecks {

    private ReviewedModelPlanChecks() {
    }

    /**
     * 完整审核方案摘要绑定精确引用、能力、费率、容量和发布证据。
     */
    public static String digest(ReviewedModelPlan plan) {
        if (plan.image() != null) {
            return CanonicalJson.digest(CanonicalJson.fields("type", "image-generation-v1", "plan", CanonicalJson.fields(
                    "planRef", plan.planRef(), "displayName", plan.displayName(), "connection", plan.connection(),
                    "remoteModel", plan.remoteModel(), "features", plan.features().stream().map(Enum::name).sorted().toList(),
                    "contextWindowTokens", plan.contextWindowTokens(), "rate", plan.rate(), "publishedAt", plan.publishedAt(),
                    "publishedBy", plan.publishedBy(), "catalogRevision", plan.catalogRevision(), "image", plan.image())));
        }
        return CanonicalJson.digest(CanonicalJson.fields(
                "plan", plan.planRef(), "name", plan.displayName(), "connection", plan.connection(), "remoteModel", plan.remoteModel(),
                "features", plan.features().stream().map(Enum::name).sorted().toList(), "window", plan.contextWindowTokens(),
                "rate", plan.rate(), "publishedAt", plan.publishedAt(), "publishedBy", plan.publishedBy(), "revision", plan.catalogRevision()));
    }

    /**
     * 返回仅供本地能力判断的临时结构，不作为实际模型绑定或授权使用。
     */
    public static ResolvedBinding metadata(ReviewedModelPlan plan) {
        CapabilityDescriptor capability = capability(plan, new DefinitionRef("capability", "plan-check-" + plan.planRef().id(), plan.planRef().version()));
        return new ResolvedBinding(new DefinitionRef("binding", "plan-check-" + plan.planRef().id(), plan.planRef().version()),
                capability, plan.connection(), plan.remoteModel(), plan.image() == null ? plan.contextWindowTokens() : null, plan.rate());
    }

    public static CapabilityDescriptor capability(ReviewedModelPlan plan, DefinitionRef reference) {
        boolean image = plan.image() != null;
        return new CapabilityDescriptor(reference, image ? CapabilityDescriptor.Kind.MEDIA : CapabilityDescriptor.Kind.GENERATION,
                image ? ControlDefinitionChecks.MEDIA_INPUT : ControlDefinitionChecks.INPUT_SCHEMA,
                image ? ControlDefinitionChecks.MEDIA_OUTPUT : ControlDefinitionChecks.OUTPUT_SCHEMA, plan.features(),
                CapabilityDescriptor.SideEffect.READ_ONLY, CapabilityDescriptor.Availability.EXECUTABLE);
    }
}
