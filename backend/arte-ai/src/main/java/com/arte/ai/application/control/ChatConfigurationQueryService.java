package com.arte.ai.application.control;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.tool.chat.ToolChatService;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.control.ExecutionPolicies;
import com.arte.ai.pojo.budget.BudgetDefinition;
import com.arte.ai.pojo.control.AiEntitlement;
import com.arte.ai.pojo.control.AiExecutionPolicy;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ChatConfigurationOptions;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.thinking.ThinkingContracts;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.control.BudgetDefinitionProvider;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.gateway.ChatMedia;
import com.arte.ai.spi.gateway.ModelGateway;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.function.Supplier;

/**
 * 只读配置发现；按绑定保留不同模型及固定版本，过滤当前授权、网关支持和预算费率兼容性。
 * 不访问账本、不初始化账户、不解析凭据、不探测供应商或建立 Invocation。
 */
public final class ChatConfigurationQueryService {
    private final AiProperties properties;
    private final AdmissionAuthorization authorization;
    private final AiResourceEntitlementService entitlements;
    private final Supplier<ModelGateway> gateway;
    private final PublishedAiCatalog published;
    private final BudgetDefinitionProvider definitions;
    private final AiExecutionPolicyProvider policies;
    private Supplier<ToolChatService> tools = () -> null;
    private Supplier<ChatMedia> media = () -> null;

    public ChatConfigurationQueryService media(Supplier<ChatMedia> access) {
        this.media = access;
        return this;
    }

    public ChatConfigurationQueryService toolChat(Supplier<ToolChatService> tools) {
        this.tools = tools;
        return this;
    }

    private ThinkingContracts.Capability thinking(ModelGateway gateway, ResolvedBinding model, ConnectionDefinition connection) {
        var capability = gateway.thinking(model, connection);
        if (capability == null) return null;
        var service = tools.get();
        boolean combined = service != null && capability.options().stream().filter(option -> !"off".equals(option.value()))
                .anyMatch(option -> service.supportsThinking(model, connection, new GenerationOptions(1, null, null, List.of(), option.value())));
        return new ThinkingContracts.Capability(capability.configurable(), capability.options(), capability.defaultValue(),
                capability.visibility(), capability.streaming(), combined, capability.maxOutputTokens());
    }

    public ChatConfigurationQueryService(AiProperties properties, AdmissionAuthorization authorization,
                                         AiResourceEntitlementService entitlements, PublishedAiCatalog published, BudgetDefinitionProvider definitions,
                                         Supplier<ModelGateway> gateway, AiExecutionPolicyProvider policies) {
        this.published = published;
        this.definitions = definitions;
        this.properties = properties;
        this.authorization = authorization;
        this.entitlements = entitlements;
        this.gateway = gateway;
        this.policies = java.util.Objects.requireNonNull(policies);
    }

    public Mono<ChatConfigurationOptions> discover(ExecutionContext context) {
        return discover(context, false);
    }

    public Mono<ChatConfigurationOptions> discover(ExecutionContext context, boolean includeUnpreparedModels) {
        return authorization.require(context, AdmissionAuthorization.INVOKE).flatMap(current -> {
            var modelGateway = gateway.get();
            if (modelGateway == null) {
                return Mono.just(new ChatConfigurationOptions(List.of()));
            }
            var imageProvider = media.get();
            var kinds = imageProvider == null ? List.of(CapabilityDescriptor.Kind.GENERATION)
                    : List.of(CapabilityDescriptor.Kind.GENERATION, CapabilityDescriptor.Kind.MEDIA);
            return published.inSnapshot(current, configuration -> policies.current(current).flatMap(policyValue -> {
                var policy = policyValue.intersect(ExecutionPolicies.from(properties.limits()));
                return definitions.available(current, BudgetDefinitionProvider.Operation.EXECUTE)
                        .flatMap(available -> entitlements.discoverKinds(kinds, 256, current).collectList()
                                .map(values -> {
                                    var text = values.stream()
                                            .filter(value -> value.binding().capability().kind() == CapabilityDescriptor.Kind.GENERATION)
                                            .filter(value -> supportsText(modelGateway, value))
                                            .map(value -> textOption(modelGateway, policy, available, value))
                                            .filter(option -> includeUnpreparedModels || !option.budgetRefs().isEmpty())
                                            .toList();
                                    var images = mediaOptions(imageProvider, available, values, includeUnpreparedModels);
                                    return new ChatConfigurationOptions(text, images);
                                }));
            }));
        });
    }

    private static boolean supportsText(ModelGateway gateway, AiEntitlement value) {
        var binding = value.binding();
        return binding.contextWindowTokens() >= 2
                && binding.capability().features().contains(CapabilityDescriptor.Feature.TEXT_INPUT)
                && binding.capability().features().contains(CapabilityDescriptor.Feature.STREAMING)
                && gateway.supportsTextChat(binding, value.connection());
    }

    private ChatConfigurationOptions.ModelOption textOption(ModelGateway gateway, AiExecutionPolicy policy,
                                                              List<BudgetDefinition> available, AiEntitlement value) {
        var binding = value.binding();
        var access = value.modelAccess();
        long window = binding.contextWindowTokens();
        int outputLimit = (int) Math.min(policy.maxOutputTokens(), Math.min(1_000_000L, window - 1));
        if (access != null && access.maxOutputTokens() != null) {
            outputLimit = Math.min(outputLimit, access.maxOutputTokens());
        }
        var limits = new ChatConfigurationOptions.Limits(window - 1, outputLimit, policy.maxInputBytes(),
                policy.maxOutputBytes(), policy.maximumTimeout().toSeconds());
        int outputDefault = Math.min(512, outputLimit);
        var defaults = new ChatConfigurationOptions.Defaults(Math.min(32_768L, window - outputDefault),
                outputDefault, Math.min(60L, limits.maxTimeoutSeconds()));
        return new ChatConfigurationOptions.ModelOption(displayName(value), binding.definition(),
                binding.capability().definition(), window, limits, defaults, budgetRefs(available, binding),
                binding.capability().features().contains(CapabilityDescriptor.Feature.TOOL_CALLS)
                        && gateway.supportsToolChat(binding, value.connection()),
                access == null ? null : access.resource().resourceId(), access == null ? null : access.definitionSource().name(),
                thinking(gateway, binding, value.connection()), gateway.supportsImageChat(binding, value.connection()));
    }

    private static List<ChatConfigurationOptions.MediaOption> mediaOptions(ChatMedia provider, List<BudgetDefinition> available,
                                                                           List<AiEntitlement> values, boolean includeUnpreparedModels) {
        if (provider == null) return List.of();
        return values.stream()
                .filter(value -> value.binding().capability().kind() == CapabilityDescriptor.Kind.MEDIA)
                .filter(value -> provider.supports(value.binding(), value.connection()))
                .map(value -> {
                    var binding = value.binding();
                    var access = value.modelAccess();
                    return new ChatConfigurationOptions.MediaOption(displayName(value), binding.definition(),
                            binding.capability().definition(), budgetRefs(available, binding),
                            new com.arte.ai.pojo.media.MediaRequest.ImageOptions("1024x1024", "standard", "png"),
                            access == null ? null : access.resource().resourceId());
                }).filter(option -> !option.budgetRefs().isEmpty() || includeUnpreparedModels && option.resourceId() != null)
                .toList();
    }

    private static List<String> budgetRefs(List<BudgetDefinition> available, ResolvedBinding binding) {
        return available.stream().filter(budget -> budget.rate().equals(binding.rate()))
                .map(BudgetDefinition::budgetRef).sorted().toList();
    }

    private static String displayName(AiEntitlement entitlement) {
        var access = entitlement.modelAccess();
        return access == null || access.displayName() == null ? entitlement.binding().remoteOperation() : access.displayName();
    }
}
