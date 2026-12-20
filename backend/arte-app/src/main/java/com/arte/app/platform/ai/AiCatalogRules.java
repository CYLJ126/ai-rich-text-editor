package com.arte.app.platform.ai;

import com.arte.ai.application.model.ReviewedModelPlanChecks;
import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.control.ControlDefinitionChecks;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.control.*;
import com.arte.ai.pojo.model.ReviewedModelPlan;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.reference.DefinitionRef;
import tools.jackson.core.JacksonException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static com.arte.app.platform.ai.AiControlData.*;

/**
 * 审核目录的版本、引用、费率和发布规则。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 17:22 ✾
 */
final class AiCatalogRules {

    static final String MANAGE_EGRESS = "aiSecurity:manageEgress";

    private AiCatalogRules() {
    }

    /**
     * 读取精确目录载荷，旧格式或损坏数据明确拒绝，不补空审核方案或覆盖历史。
     *
     * @param json    平台 JSON 编解码器
     * @param version 持久化目录的精确修订版本，用于定位失败数据
     * @param payload 该版本的原始载荷；缺失时报告权威不可用
     * @return 当前结构的完整目录
     */
    static Catalog readCatalog(PlatformJson json, long version, String payload) {
        if (payload == null) {
            throw unavailable();
        }
        try {
            return json.read(payload, Catalog.class);
        } catch (JacksonException failure) {
            throw new IllegalStateException("AI 审核目录修订 " + version
                    + " 的载荷与当前格式不兼容或已损坏，请检查 reviewedPlans 等必填字段。"
                    + "按已确认的全新数据方案重新建立 AI 相关数据及初始化 schema；"
                    + "不要仅重置 arte_ai_control_head 或给旧载荷补空列表。"
                    + "详见 backend/arte-app/docs/history/models/model-configuration-m3.md。", failure);
        }
    }

    static ControlConfiguration nonGenerationDefinitions(Catalog data, AiProperties infrastructure) {
        Catalog safe = new Catalog(data.capabilities(), data.bindings().stream()
                .filter(binding -> binding.capability().kind() != CapabilityDescriptor.Kind.GENERATION).toList(),
                data.connections(), data.rates(), List.of(), List.of(), data.defaults(), data.disabledConnections(), data.reviewedPlans(), data.disabledModelPlans(), data.disabledConnectionVersions(), data.enabledConnectionVersions());
        return safe.properties(infrastructure, List.of(), List.of());
    }

    static void validateCatalog(Catalog catalog, Preset preset, AiProperties infrastructure) {
        for (ReviewedModelPlan plan : catalog.reviewedPlans()) {
            if (catalog.connections().stream().noneMatch(connection -> connection.definition().equals(plan.connection()))
                    || catalog.rates().stream().noneMatch(rate -> rate.definition().equals(plan.rate()) && rate.toolPerCall() == null)) {
                throw new IllegalArgumentException("Unresolved reviewed plan dependency");
            }
        }
        if (catalog.bindings().stream().anyMatch(b -> b.definition().version().equalsIgnoreCase("latest"))) {
            throw new IllegalArgumentException("Published models require fixed versions");
        }
        ControlConfiguration properties = catalog.properties(infrastructure, catalog.legacyGrants(), catalog.legacyBudgets());
        ControlDefinitionChecks.validate(properties);
        for (DefinitionRef ref : preset.bindings()) {
            ResolvedBinding binding = catalog.bindings().stream().filter(b -> b.definition().equals(ref)).findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown published model"));
            if (preset.budgets().stream().noneMatch(b -> b.rate().equals(binding.rate()))) {
                throw new IllegalArgumentException("Model requires compatible budget");
            }
        }
        for (BudgetPreset budget : preset.budgets()) {
            ControlConfiguration.Rate rate = catalog.rates().stream().filter(r -> r.definition().equals(budget.rate())).findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown published rate"));
            if (!rate.currency().equals(budget.limit().currency()) || budget.limit().amount().compareTo(new BigDecimal("1000000000")) > 0) {
                throw new IllegalArgumentException("Invalid budget currency or limit");
            }
        }

    }

    static String canonical(Preset preset) {
        var values = new ArrayList<String>();
        values.add(Boolean.toString(preset.enabled()));
        preset.bindings().stream().sorted(Comparator.comparing(DefinitionRef::id).thenComparing(DefinitionRef::version)).forEach(r -> {
            values.add(r.id());
            values.add(r.version());
        });
        values.add("budgets");
        preset.budgets().stream().sorted(Comparator.comparing(b -> b.rate().id() + ":" + b.rate().version())).forEach(b -> {
            values.add(b.rate().id());
            values.add(b.rate().version());
            values.add(b.limit().currency().toString());
            values.add(b.limit().amount().toPlainString());
        });
        return DefaultCommandExecutor.digest(values);
    }

    static List<ModelRouteKey> generationRoutes(ModelGateway gateway) {
        List<ModelRouteKey> routes = new ArrayList<>();
        if (gateway != null) {
            routes.addAll(gateway.routes().stream().filter(route -> route.kind() == CapabilityDescriptor.Kind.GENERATION).toList());
        }
        routes.add(new ModelRouteKey("qwen", com.arte.ai.infrastructure.provider.ImageGenerationRoute.QWEN_PROTOCOL, CapabilityDescriptor.Kind.MEDIA));
        routes.add(new ModelRouteKey("openai", com.arte.ai.infrastructure.provider.ImageGenerationRoute.OPENAI_PROTOCOL, CapabilityDescriptor.Kind.MEDIA));
        return List.copyOf(routes);
    }

    static Catalog withConnectionVersionState(Catalog old, DefinitionRef reference, boolean enabled) {
        reference.requireType("connection");
        var connection = old.connections().stream().filter(value -> value.definition().equals(reference)).findFirst()
                .orElseThrow(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "connection version"));
        var disabled = new HashSet<>(old.disabledConnectionVersions());
        var enabledVersions = new HashSet<>(old.enabledConnectionVersions());
        if (enabled) disabled.remove(reference);
        else disabled.add(reference);
        if (enabled && connection.state() == ConnectionDefinition.State.DISABLED) enabledVersions.add(reference);
        else enabledVersions.remove(reference);
        return new Catalog(old.capabilities(), old.bindings(), old.connections(), old.rates(), old.legacyGrants(), old.legacyBudgets(),
                old.defaults(), old.disabledConnections(), old.reviewedPlans(), old.disabledModelPlans(), disabled, enabledVersions);
    }

    static String modelPlanStateIntent(DefinitionRef planRef, boolean enabled) {
        return com.arte.ai.serialization.CanonicalJson.encode(List.of(planRef.type(), planRef.id(), planRef.version(), enabled));
    }

    static Catalog changeModelPlanState(Catalog old, DefinitionRef planRef, boolean enabled) {
        if (old.reviewedPlans().stream().noneMatch(plan -> plan.planRef().equals(planRef))) {
            throw new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "model-plan");
        }
        var disabled = new HashSet<>(old.disabledModelPlans());
        if (enabled) disabled.remove(planRef);
        else disabled.add(planRef);
        return new Catalog(old.capabilities(), old.bindings(), old.connections(), old.rates(), old.legacyGrants(), old.legacyBudgets(),
                old.defaults(), old.disabledConnections(), old.reviewedPlans(), disabled, old.disabledConnectionVersions(), old.enabledConnectionVersions());
    }

    static String modelPlanPublishIntent(PlatformJson json, ReviewedModelSettings settings, boolean retireOtherVersions) {
        // Keep the original digest for ordinary publication and pending retries created before this option existed.
        return retireOtherVersions ? "retire-other-versions:" + json.write(settings) : json.write(settings);
    }

    static ConnectionDefinition reviewedConnection(Catalog catalog, ReviewedModelSettings settings) {
        ConnectionDefinition connection = catalog.connections().stream().filter(c -> c.definition().equals(settings.connection()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown reviewed connection"));
        if (catalog.connectionDisabled(connection)) {
            throw new IllegalArgumentException("Reviewed connection is disabled");
        }
        return catalog.effectiveConnection(connection);
    }

    static Catalog appendReviewedPlan(Catalog old, long expected, ReviewedModelSettings settings, ConnectionDefinition connection,
                                      String subject, Instant publishedAt, ModelGateway gateway, boolean retireOtherVersions) {
        return appendReviewedPlan(old, expected, settings, connection, subject, publishedAt, gateway, retireOtherVersions, "");
    }

    static Catalog appendReviewedPlan(Catalog old, long expected, ReviewedModelSettings settings, ConnectionDefinition connection,
                                      String subject, Instant publishedAt, ModelGateway gateway, boolean retireOtherVersions, String versionSuffix) {
        String family = "reviewed-" + settings.id();
        List<ReviewedModelPlan> familyPlans = old.reviewedPlans().stream().filter(plan -> plan.planRef().id().equals(family)).toList();
        ReviewedModelPlan previous = familyPlans.isEmpty() ? null : familyPlans.getLast();
        boolean image = settings.imageRate() != null;
        if (previous != null && (previous.image() != null) != image) {
            throw new IllegalArgumentException("A model plan family cannot change capability kind");
        }
        Set<CapabilityDescriptor.Feature> features = new HashSet<>(Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.STREAMING));
        if (com.arte.ai.pojo.generation.VisionInput.supportsModel(connection.providerId(), settings.remoteModel())) {
            features.add(CapabilityDescriptor.Feature.IMAGE_INPUT);
        }
        if (settings.usageReporting()) {
            features.add(CapabilityDescriptor.Feature.USAGE_REPORTING);
        }
        if (settings.toolCalls()) {
            features.add(CapabilityDescriptor.Feature.TOOL_CALLS);
        }
        if (settings.thinking()) {
            features.add(CapabilityDescriptor.Feature.THINKING);
        }
        if (image) {
            features = Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.IMAGE_OUTPUT);
            if ((settings.imageRate().perImage() != null) != "qwen".equals(connection.providerId())) {
                throw new IllegalArgumentException("Image pricing units do not match the provider");
            }
        }
        List<ControlConfiguration.Rate> rates = new ArrayList<>(old.rates());
        Currency currency = Currency.getInstance(settings.currency());
        Money input = image ? null : new Money(new BigDecimal(settings.inputPerMillion()), currency);
        Money output = image ? null : new Money(new BigDecimal(settings.outputPerMillion()), currency);
        ControlConfiguration.Rate priorRate = previous == null ? null : rates.stream().filter(rate -> rate.definition().equals(previous.rate())).findFirst().orElseThrow();
        boolean unchangedPrice = previous != null && previous.remoteModel().equals(settings.remoteModel())
                && (versionSuffix.isEmpty() || previous.rate().version().endsWith(versionSuffix))
                && java.util.Objects.equals(priorRate.inputPerMillion(), input) && java.util.Objects.equals(priorRate.outputPerMillion(), output)
                && java.util.Objects.equals(priorRate.image(), settings.imageRate());
        DefinitionRef rateRef;
        if (unchangedPrice) {
            rateRef = previous.rate();
        } else {
            long rateVersion = rates.stream().filter(rate -> rate.definition().id().equals(family)).count() + 1;
            rateRef = new DefinitionRef("rate", family, "v" + rateVersion + versionSuffix);
            rates.add(new ControlConfiguration.Rate(rateRef, input, output, null, settings.imageRate()));
        }
        ReviewedModelPlan plan = new ReviewedModelPlan(new DefinitionRef("model-plan", family, "v" + (familyPlans.size() + 1) + versionSuffix),
                settings.remoteModel(), settings.connection(), settings.remoteModel(), features, settings.contextWindowTokens(), rateRef,
                publishedAt, subject, Math.incrementExact(expected), image
                ? new com.arte.ai.pojo.media.MediaRequest.ImageOptions("1024x1024", "standard", "png") : null);
        ResolvedBinding metadata = ReviewedModelPlanChecks.metadata(plan);
        if (image ? !com.arte.ai.infrastructure.provider.ImageGenerationRoute.supports(metadata, connection)
                : gateway == null || !gateway.supportsModel(metadata, connection)) {
            throw new IllegalArgumentException("Reviewed capabilities are not supported by the model adapter");
        }
        List<ReviewedModelPlan> plans = new ArrayList<>(old.reviewedPlans());
        plans.add(plan);
        var disabledPlans = new HashSet<>(old.disabledModelPlans());
        if (retireOtherVersions) {
            familyPlans.forEach(previousPlan -> disabledPlans.add(previousPlan.planRef()));
        }
        return new Catalog(old.capabilities(), old.bindings(), old.connections(), rates, old.legacyGrants(), old.legacyBudgets(),
                old.defaults(), old.disabledConnections(), plans, disabledPlans, old.disabledConnectionVersions(), old.enabledConnectionVersions());
    }

    static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "database-ai");
    }
}
