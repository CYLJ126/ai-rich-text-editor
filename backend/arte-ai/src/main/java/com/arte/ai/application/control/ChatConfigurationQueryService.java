package com.arte.ai.application.control;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.tool.chat.ToolChatService;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.control.ExecutionPolicies;
import com.arte.ai.pojo.budget.BudgetDefinition;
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
    private Supplier<com.arte.ai.spi.gateway.ChatMedia> media = () -> null;

    public ChatConfigurationQueryService media(Supplier<com.arte.ai.spi.gateway.ChatMedia> access) {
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
            return published.inSnapshot(current, configuration -> policies.current(current).flatMap(policyValue -> {
                var policy = policyValue.intersect(ExecutionPolicies.from(properties.limits()));
                return definitions.available(current, BudgetDefinitionProvider.Operation.EXECUTE)
                    .flatMap(available -> entitlements.discover(CapabilityDescriptor.Kind.GENERATION, 256, current)
                            .filter(value -> value.binding().contextWindowTokens() >= 2
                                    && value.binding().capability().features().contains(CapabilityDescriptor.Feature.TEXT_INPUT)
                                    && value.binding().capability().features().contains(CapabilityDescriptor.Feature.STREAMING))
                            .filter(value -> modelGateway.supportsTextChat(value.binding(), value.connection()))
                            .map(value -> {
                                var binding = value.binding();
                        var budgets = available.stream()
                                .filter(budget -> budget.rate().equals(binding.rate()))
                                .map(BudgetDefinition::budgetRef).sorted().toList();
                        long window = binding.contextWindowTokens();
                                int outputLimit = (int) Math.min(policy.maxOutputTokens(), Math.min(1_000_000L, window - 1));
                                if (value.modelAccess() != null && value.modelAccess().maxOutputTokens() != null) {
                                    outputLimit = Math.min(outputLimit, value.modelAccess().maxOutputTokens());
                                }
                                var limits = new ChatConfigurationOptions.Limits(window - 1, outputLimit, policy.maxInputBytes(),
                                        policy.maxOutputBytes(), policy.maximumTimeout().toSeconds());
                        int outputDefault = Math.min(512, outputLimit);
                        var defaults = new ChatConfigurationOptions.Defaults(Math.min(32_768L, window - outputDefault),
                                outputDefault, Math.min(60L, limits.maxTimeoutSeconds()));
                                String name = value.modelAccess() == null || value.modelAccess().displayName() == null ? binding.remoteOperation() : value.modelAccess().displayName();
                                return new ChatConfigurationOptions.ModelOption(name, binding.definition(),
                                binding.capability().definition(), window, limits, defaults, budgets,
                                binding.capability().features().contains(CapabilityDescriptor.Feature.TOOL_CALLS)
                                        && modelGateway.supportsToolChat(binding, value.connection()),
                                        value.modelAccess() == null ? null : value.modelAccess().resource().resourceId(),
                                        value.modelAccess() == null ? null : value.modelAccess().definitionSource().name(),
                                        thinking(modelGateway, binding, value.connection()),
                                        modelGateway.supportsImageChat(binding, value.connection()));
                    })
                            .filter(option -> includeUnpreparedModels || !option.budgetRefs().isEmpty())
                            .collectList().flatMap(text -> mediaOptions(current, available, includeUnpreparedModels)
                                    .map(images -> new ChatConfigurationOptions(text, images))));
            }));
        });
    }

    private Mono<List<ChatConfigurationOptions.MediaOption>> mediaOptions(ExecutionContext context, List<BudgetDefinition> available,
                                                                           boolean includeUnpreparedModels) {
        com.arte.ai.spi.gateway.ChatMedia locally = media.get();
        if (locally == null) {
            return Mono.just(List.of());
        }
        return entitlements.discover(CapabilityDescriptor.Kind.MEDIA, 256, context)
                .filter(value -> locally.supports(value.binding(), value.connection()))
                .map(value -> {
                    ResolvedBinding binding = value.binding();
                    String resourceId = value.modelAccess() == null ? null : value.modelAccess().resource().resourceId();
                    List<String> accounts = available.stream().filter(budget -> budget.rate().equals(binding.rate()))
                            .map(BudgetDefinition::budgetRef).sorted().toList();
                    String name = value.modelAccess() == null || value.modelAccess().displayName() == null
                            ? binding.remoteOperation() : value.modelAccess().displayName();
                    return new ChatConfigurationOptions.MediaOption(name, binding.definition(), binding.capability().definition(),
                            accounts, new com.arte.ai.pojo.media.MediaRequest.ImageOptions("1024x1024", "standard", "png"), resourceId);
                }).filter(option -> !option.budgetRefs().isEmpty() || includeUnpreparedModels && option.resourceId() != null)
                .collectList();
    }
}
