package com.arte.app.web.platform;

import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.model.ReviewedModelPlan;
import com.arte.app.platform.ai.AiControlData.CatalogView;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.reference.DefinitionRef;

import java.time.Instant;
import java.util.List;

/**
 * 审核模型及十进制费率的安全视图，不暴露连接凭据或旧授权。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/01 14:45 ✾
 */
public final class AiModelPlanPayload {

    private AiModelPlanPayload() {
    }

    public record Plan(DefinitionRef planRef, String displayName, DefinitionRef connection, DefinitionRef rate,
                       String remoteModel, long contextWindowTokens, String currency, String inputPerMillion,
                       String outputPerMillion, boolean usageReporting, boolean toolCalls, boolean thinking,
                       Instant publishedAt, String publishedBy, long catalogRevision, boolean enabled,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                       com.arte.ai.pojo.media.ImageRate imageRate) {
    }

    public record View(long version, boolean initialized, List<Plan> plans) {
        public static View from(CatalogView view) {
            if (view.catalog() == null) {
                return new View(view.version(), false, List.of());
            }
            List<Plan> plans = view.catalog().reviewedPlans().stream()
                    .map(plan -> plan(plan, view.catalog().rates().stream().filter(rate -> rate.definition().equals(plan.rate()))
                            .findFirst().orElseThrow(), !view.catalog().disabledModelPlans().contains(plan.planRef()))).toList();
            return new View(view.version(), true, plans);
        }

        private static Plan plan(ReviewedModelPlan plan, ControlConfiguration.Rate rate, boolean enabled) {
            return new Plan(plan.planRef(), plan.displayName(), plan.connection(), plan.rate(), plan.remoteModel(),
                    plan.contextWindowTokens(), rate.currency().getCurrencyCode(),
                    rate.image() != null ? null : rate.inputPerMillion().amount().toPlainString(),
                    rate.image() != null ? null : rate.outputPerMillion().amount().toPlainString(),
                    plan.features().contains(CapabilityDescriptor.Feature.USAGE_REPORTING),
                    plan.features().contains(CapabilityDescriptor.Feature.TOOL_CALLS), plan.features().contains(CapabilityDescriptor.Feature.THINKING),
                    plan.publishedAt(), plan.publishedBy(), plan.catalogRevision(), enabled, rate.image());
        }

        public static CommandReceipt<View> receipt(CommandReceipt<CatalogView> receipt) {
            return new CommandReceipt<>(receipt.operationId(), receipt.status(), receipt.delivery(), from(receipt.value()),
                    receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt());
        }
    }
}
