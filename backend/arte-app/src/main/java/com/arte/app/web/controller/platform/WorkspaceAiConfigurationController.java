package com.arte.app.web.controller.platform;

import com.arte.ainew.pojo.budget.Money;
import com.arte.ainew.pojo.model.ModelSelection;
import com.arte.app.platform.ai.AiControlData.*;
import com.arte.app.platform.ai.*;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.persistence.PlatformPersistenceExecutor;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.web.platform.*;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.DefinitionRef;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * 公共成员资格由服务端核验
 * <p>
 * 控制面导入／发布只允许平台配置管理者。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/13 17:22 ✾
 */
@RestController
@RequestMapping("/workspace/ai")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public class WorkspaceAiConfigurationController {

    private final DatabaseAiControlService service;
    private final RbacIdentityProvider identities;
    private final PlatformPersistenceExecutor executor;
    private final WorkspaceAiGovernanceService governance;
    private final R2dbcAiConfigurationService reactiveConfig;
    private final R2dbcWorkspaceAiGovernance reactiveGovernance;

    public WorkspaceAiConfigurationController(DatabaseAiControlService service, RbacIdentityProvider identities, PlatformPersistenceExecutor executor, WorkspaceAiGovernanceService governance) {
        this(service, identities, executor, governance, null, null);
    }

    @Autowired
    public WorkspaceAiConfigurationController(R2dbcAiConfigurationService reactiveConfig, R2dbcWorkspaceAiGovernance reactiveGovernance) {
        this(null, null, null, null, reactiveConfig, reactiveGovernance);
    }

    public WorkspaceAiConfigurationController(DatabaseAiControlService service, RbacIdentityProvider identities, PlatformPersistenceExecutor executor,
                                              WorkspaceAiGovernanceService governance, R2dbcAiConfigurationService reactiveConfig,
                                              R2dbcWorkspaceAiGovernance reactiveGovernance) {
        this.service = service;
        this.identities = identities;
        this.executor = executor;
        this.governance = governance;
        this.reactiveConfig = reactiveConfig;
        this.reactiveGovernance = reactiveGovernance;
    }

    public record ScopeRequest(@NotNull Scope scope) implements StrictPlatformRequest {
    }

    /**
     * 仅更新目标空间开关和实际资源版本，不接受预算或裸绑定。
     */
    public record UpdateRequest(@NotNull Scope scope, @NotNull @Min(0) Long expectedWorkspaceVersion,
                                @NotNull @Min(0) Long expectedVersion, @NotNull Boolean enabled,
                                @NotNull @Size(max = 100) List<@NotNull @Valid ModelSelectionFields> models) implements StrictPlatformRequest {
    }

    /**
     * 空间模型选择只接受稳定资源和精确版本定位。
     */
    public record ModelSelectionFields(@NotBlank @Size(max = 256) String resourceId,
                                       @NotNull DefinitionRef binding) implements StrictPlatformRequest {
    }

    /**
     * 显式首次准备同时比较公共空间及默认模板版本。
     */
    public record PrepareRequest(@NotNull Scope scope, @NotNull @Min(0) Long expectedWorkspaceVersion,
                                 @NotNull @Min(1) Long expectedTemplateVersion) implements StrictPlatformRequest {
    }

    /**
     * 候选游标由服务端生成并限定主体和目标空间。
     */
    public record OptionsRequest(@NotNull Scope scope,
                                 @Size(max = 256) String cursor) implements StrictPlatformRequest {
    }

    /**
     * 独立规则全量替换，与模型启用分别进行 CAS。
     */
    public record RulesRequest(@NotNull Scope scope, @NotNull @Min(0) Long expectedWorkspaceVersion,
                               @NotNull @Min(0) Long expectedRuleVersion,
                               @NotNull @Size(max = 100) List<@NotNull @Valid DefaultRateCap> rules) implements StrictPlatformRequest {
    }

    public record UpdateEgressPolicyRequest(@NotNull @Min(0) Long expectedVersion,
                                            @NotNull @Size(max = 64) List<@NotBlank @Size(max = 2048) String> origins)
            implements StrictPlatformRequest {
    }

    private <T> Mono<ResultContext<T>> call(Authentication authentication, Locale locale, Function<TrustedActor, T> work) {
        // Capture the immutable account identity before dispatch; actor() rechecks the current account in the DB thread.
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof JwtUserDto(UserOnlineInfo online))) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.UNAUTHENTICATED, "workspace-ai"));
        }
        var copy = new UserOnlineInfo().setId(online.getId()).setUserName(online.getUserName()).setAccountCreatedAt(online.getAccountCreatedAt());
        var snapshot = UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(copy), null, List.of());
        return executor.read(() -> work.apply(identities.actor(snapshot))).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    public record CapabilitiesRequest() implements StrictPlatformRequest {
    }

    public record PolicyConnectionOptionsRequest(@NotBlank @Size(max = 256) String tenantId, Scope scope)
            implements StrictPlatformRequest {
    }

    @PostMapping("/getConfigurationCapabilities")
    public Mono<ResultContext<DatabaseAiControlService.ConfigurationCapabilities>> capabilities(Authentication auth,
                                                                                                @Valid @RequestBody CapabilitiesRequest request,
                                                                                                Locale locale) {
        return reactiveConfig == null ? call(auth, locale, service::configurationCapabilities)
                : reactiveConfig.capabilities(auth).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getEgressPolicy")
    public Mono<ResultContext<EgressPolicyView>> egressPolicy(Authentication auth, @Valid @RequestBody CapabilitiesRequest request,
                                                              Locale locale) {
        return reactiveConfig == null ? call(auth, locale, service::getEgressPolicy)
                : reactiveConfig.egress(auth).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/updateEgressPolicy")
    public Mono<ResultContext<CommandReceipt<EgressPolicyView>>> updateEgressPolicy(
            Authentication auth, @Valid @RequestBody UpdateEgressPolicyRequest request,
            @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        return reactiveConfig == null ? call(auth, locale, actor -> service.updateEgressPolicy(actor, meta, request.expectedVersion(), request.origins()))
                : reactiveConfig.updateEgress(auth, meta, request.expectedVersion(), request.origins())
                        .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/listPolicyConnectionOptions")
    public Mono<ResultContext<PolicyConnectionOptions>> policyConnectionOptions(Authentication auth,
                                                                                @Valid @RequestBody PolicyConnectionOptionsRequest request, Locale locale) {
        return reactiveGovernance == null ? call(auth, locale, actor -> governance.policyConnectionOptions(actor, request.tenantId(), request.scope()))
                : reactiveGovernance.policyConnectionOptions(auth, request.tenantId(), request.scope())
                        .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getConfiguration")
    public Mono<ResultContext<WorkspaceView>> get(Authentication auth, @Valid @RequestBody ScopeRequest request, Locale locale) {
        return reactiveGovernance == null ? call(auth, locale, actor -> governance.get(actor, request.scope()))
                : reactiveGovernance.configuration(auth, request.scope()).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/prepareConfiguration")
    public Mono<ResultContext<CommandReceipt<WorkspaceView>>> prepare(Authentication auth, @Valid @RequestBody PrepareRequest request,
                                                                      @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        return reactiveGovernance == null ? call(auth, locale, actor -> governance.prepare(actor, meta,
                request.scope(), request.expectedWorkspaceVersion(), request.expectedTemplateVersion()))
                : reactiveGovernance.prepareConfiguration(auth, meta, request.scope(), request.expectedWorkspaceVersion(), request.expectedTemplateVersion())
                        .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/updateConfiguration")
    public Mono<ResultContext<CommandReceipt<WorkspaceView>>> update(Authentication auth, @Valid @RequestBody UpdateRequest request,
                                                                     @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        var selections = request.models().stream().map(model -> new ModelSelection(model.resourceId(), model.binding())).toList();
        return reactiveGovernance == null ? call(auth, locale, actor -> governance.update(actor, meta, request.scope(),
                request.expectedWorkspaceVersion(), request.expectedVersion(), request.enabled(), selections))
                : reactiveGovernance.updateConfiguration(auth, meta, request.scope(), request.expectedWorkspaceVersion(), request.expectedVersion(),
                        request.enabled(), selections).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/listModelOptions")
    public Mono<ResultContext<ModelOptions>> modelOptions(Authentication auth, @Valid @RequestBody OptionsRequest request, Locale locale) {
        return reactiveGovernance == null ? call(auth, locale, actor -> governance.modelOptions(actor, request.scope(), request.cursor()))
                : reactiveGovernance.modelOptions(auth, request.scope(), request.cursor())
                        .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getBudgetRules")
    public Mono<ResultContext<BudgetRulesView>> budgetRules(Authentication auth, @Valid @RequestBody ScopeRequest request, Locale locale) {
        return reactiveGovernance == null ? call(auth, locale, actor -> governance.getRules(actor, request.scope()))
                : reactiveGovernance.budgetRules(auth, request.scope()).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/listBudgetRateOptions")
    public Mono<ResultContext<BudgetRateOptions>> rateOptions(Authentication auth, @Valid @RequestBody OptionsRequest request, Locale locale) {
        return reactiveGovernance == null ? call(auth, locale, actor -> governance.rateOptions(actor, request.scope(), request.cursor()))
                : reactiveGovernance.rateOptions(auth, request.scope(), request.cursor())
                        .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/updateBudgetRules")
    public Mono<ResultContext<CommandReceipt<BudgetRulesView>>> updateBudgetRules(Authentication auth, @Valid @RequestBody RulesRequest request,
                                                                                  @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        var rules = request.rules().stream().map(DefaultRateCap::preset).toList();
        return reactiveGovernance == null ? call(auth, locale, actor -> governance.updateRules(actor, meta, request.scope(),
                request.expectedWorkspaceVersion(), request.expectedRuleVersion(), rules))
                : reactiveGovernance.updateRules(auth, meta, request.scope(), request.expectedWorkspaceVersion(), request.expectedRuleVersion(), rules)
                        .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getCatalog")
    @PreAuthorize("hasAnyAuthority('admin','aiConfiguration:manage')")
    public Mono<ResultContext<AiCatalogPayload.View>> catalog(Authentication auth, Locale locale) {
        return reactiveConfig == null ? call(auth, locale, actor -> AiCatalogPayload.View.from(service.catalog()))
                : reactiveConfig.catalog(auth).map(AiCatalogPayload.View::from)
                        .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/initializeCatalog")
    @PreAuthorize("hasAnyAuthority('admin','aiConfiguration:manage')")
    public Mono<ResultContext<CommandReceipt<AiCatalogPayload.View>>> initializeCatalog(Authentication auth,
                                                                                        @RequestHeader("Idempotency-Key") String key,
                                                                                        ServerWebExchange http, Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        return reactiveConfig == null ? call(auth, locale, actor -> AiCatalogPayload.View.receipt(service.initializeCatalog(actor, meta)))
                : reactiveConfig.initializeCatalog(auth, meta).map(AiCatalogPayload.View::receipt)
                        .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    public record ConnectionFields(
            @NotBlank @Size(max = 256) String id,
            @NotBlank String providerId, @NotNull java.net.URI endpoint,
            @Min(1) @Max(60) long connectTimeoutSeconds,
            @Min(1) @Max(900) long responseTimeoutSeconds,
            @Min(1) @Max(33554432) int maxResponseBytes,
            DefinitionRef protocol) implements StrictPlatformRequest {
        public ConnectionFields(String id, String providerId, java.net.URI endpoint, long connectTimeoutSeconds,
                                long responseTimeoutSeconds, int maxResponseBytes) {
            this(id, providerId, endpoint, connectTimeoutSeconds, responseTimeoutSeconds, maxResponseBytes, null);
        }

        DatabaseAiControlService.ConnectionSettings settings() {
            return new DatabaseAiControlService.ConnectionSettings(id, providerId, endpoint, connectTimeoutSeconds,
                    responseTimeoutSeconds, maxResponseBytes, protocol);
        }
    }

    public record ConnectionRequest(@NotNull @Min(0) Long expectedVersion,
                                    @NotNull @Valid ConnectionFields settings) implements StrictPlatformRequest {
    }

    public record ConnectionStateRequest(@NotNull @Min(0) Long expectedVersion,
                                         @NotBlank String id,
                                         @NotNull Boolean enabled) implements StrictPlatformRequest {
    }

    public record ConnectionVersionStateRequest(@NotNull @Min(0) Long expectedVersion,
                                                @NotNull @Valid DefinitionRef reference,
                                                @NotNull Boolean enabled) implements StrictPlatformRequest {
    }

    @PostMapping("/getConnections")
    @PreAuthorize("hasAnyAuthority('admin','aiConfiguration:manage')")
    public Mono<ResultContext<AiConnectionPayload.View>> connections(Authentication auth, Locale locale) {
        return reactiveConfig == null ? call(auth, locale, actor -> AiConnectionPayload.View.from(service.connectionCatalog(actor),
                service.allowedConnectionOrigins(), service.generationRoutes())) : reactiveConfig.connections(auth)
                .map(value -> AiConnectionPayload.View.from(value.getT1(), value.getT2(), reactiveConfig.generationRoutes()))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/publishConnection")
    @PreAuthorize("hasAnyAuthority('admin','aiConfiguration:manage')")
    public Mono<ResultContext<CommandReceipt<AiConnectionPayload.View>>> publishConnection(Authentication auth,
                                                                                           @Valid @RequestBody ConnectionRequest request,
                                                                                           @RequestHeader("Idempotency-Key") String key,
                                                                                           ServerWebExchange http, Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        var settings = request.settings().settings();
        return reactiveConfig == null ? call(auth, locale, actor -> AiConnectionPayload.View.receipt(service.publishConnection(actor, meta,
                request.expectedVersion(), settings), service.allowedConnectionOrigins(), service.generationRoutes()))
                : connectionReceipt(reactiveConfig.publishConnection(auth, meta, request.expectedVersion(), settings), locale);
    }

    @PostMapping("/setConnectionEnabled")
    @PreAuthorize("hasAnyAuthority('admin','aiConfiguration:manage')")
    public Mono<ResultContext<CommandReceipt<AiConnectionPayload.View>>> connectionState(Authentication auth,
                                                                                         @Valid @RequestBody ConnectionStateRequest request,
                                                                                         @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        return reactiveConfig == null ? call(auth, locale, actor -> AiConnectionPayload.View.receipt(service.setConnectionEnabled(actor, meta,
                request.expectedVersion(), request.id(), request.enabled()), service.allowedConnectionOrigins(), service.generationRoutes()))
                : connectionReceipt(reactiveConfig.setConnectionEnabled(auth, meta, request.expectedVersion(), request.id(), request.enabled()), locale);
    }

    @PostMapping("/setConnectionVersionEnabled")
    @PreAuthorize("hasAnyAuthority('admin','aiConfiguration:manage')")
    public Mono<ResultContext<CommandReceipt<AiConnectionPayload.View>>> connectionVersionState(Authentication auth,
                                                                                                @Valid @RequestBody ConnectionVersionStateRequest request, @RequestHeader("Idempotency-Key") String key,
                                                                                                ServerWebExchange http, Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        return reactiveConfig == null ? call(auth, locale, actor -> AiConnectionPayload.View.receipt(
                service.setConnectionVersionEnabled(actor, meta, request.expectedVersion(), request.reference(), request.enabled()),
                service.allowedConnectionOrigins(), service.generationRoutes()))
                : connectionReceipt(reactiveConfig.setConnectionVersionEnabled(auth, meta, request.expectedVersion(), request.reference(), request.enabled()), locale);
    }

    private Mono<ResultContext<CommandReceipt<AiConnectionPayload.View>>> connectionReceipt(Mono<CommandReceipt<CatalogView>> pending, Locale locale) {
        return pending.flatMap(receipt -> reactiveConfig.connectionOrigins()
                        .map(origins -> AiConnectionPayload.View.receipt(receipt, origins, reactiveConfig.generationRoutes())))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    public record DefaultPolicyRequest(@NotNull @Min(0) Long expectedCatalogVersion, @NotNull Boolean enabled,
                                       @NotNull @Size(max = 100) List<@NotNull @Valid DefaultRateCap> rateCaps) implements StrictPlatformRequest {
    }

    public record DefaultRateCap(@NotNull DefinitionRef rate,
                                 @NotNull @Valid DefaultBudgetLimit limit) implements StrictPlatformRequest {
        BudgetPreset preset() {
            return new BudgetPreset(rate,
                    new Money(new BigDecimal(limit.amount()), Currency.getInstance(limit.currency())));
        }
    }

    public record DefaultBudgetLimit(@NotBlank @Pattern(regexp = "[0-9]{1,18}(\\.[0-9]{1,18})?") String amount,
                                     @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency) implements StrictPlatformRequest {
    }

    @PostMapping("/updateDefaultAiPolicy")
    @PreAuthorize("hasAnyAuthority('admin','aiConfiguration:manage')")
    public Mono<ResultContext<CommandReceipt<AiCatalogPayload.View>>> updateDefaultAiPolicy(Authentication auth,
                                                                                            @Valid @RequestBody DefaultPolicyRequest request,
                                                                                            @RequestHeader("Idempotency-Key") String key,
                                                                                            ServerWebExchange http,
                                                                                            Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        var caps = request.rateCaps().stream().map(DefaultRateCap::preset).toList();
        return reactiveConfig == null ? call(auth, locale, actor -> AiCatalogPayload.View.receipt(service.updateDefaultAiPolicy(actor, meta,
                request.expectedCatalogVersion(), request.enabled(), caps)))
                : reactiveConfig.updateDefaultAiPolicy(auth, meta, request.expectedCatalogVersion(), request.enabled(), caps)
                        .map(AiCatalogPayload.View::receipt).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    public record ModelPlanFields(@NotBlank String id,
                                  @NotNull DefinitionRef connection,
                                  @NotBlank String remoteModel,
                                  @NotNull Long contextWindowTokens,
                                  @NotBlank String currency,
                                  @NotBlank String inputPerMillion,
                                  @NotBlank String outputPerMillion,
                                  @NotNull Boolean usageReporting,
                                  @NotNull Boolean toolCalls,
                                  Boolean thinking) implements StrictPlatformRequest {
        ReviewedModelSettings settings() {
            return new ReviewedModelSettings(id, connection, remoteModel, contextWindowTokens, currency, inputPerMillion,
                    outputPerMillion, usageReporting, toolCalls, Boolean.TRUE.equals(thinking));
        }
    }

    public record ModelPlanRequest(@NotNull @Min(0) Long expectedVersion,
                                   @NotNull @Valid ModelPlanFields settings,
                                   Boolean retireOtherVersions) implements StrictPlatformRequest {
        public ModelPlanRequest(Long expectedVersion, ModelPlanFields settings) {
            this(expectedVersion, settings, null);
        }
    }

    @PostMapping("/getModelPlans")
    @PreAuthorize("hasAnyAuthority('admin','aiConfiguration:manage')")
    public Mono<ResultContext<AiModelPlanPayload.View>> modelPlans(Authentication auth, Locale locale) {
        return reactiveConfig == null ? call(auth, locale, actor -> AiModelPlanPayload.View.from(service.connectionCatalog(actor)))
                : reactiveConfig.catalog(auth).map(AiModelPlanPayload.View::from)
                        .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/publishModelPlan")
    @PreAuthorize("hasAnyAuthority('admin','aiConfiguration:manage')")
    public Mono<ResultContext<CommandReceipt<AiModelPlanPayload.View>>> publishModelPlan(Authentication auth,
                                                                                         @Valid @RequestBody ModelPlanRequest request,
                                                                                         @RequestHeader("Idempotency-Key") String key,
                                                                                         ServerWebExchange http,
                                                                                         Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        var settings = request.settings().settings();
        boolean retireOtherVersions = Boolean.TRUE.equals(request.retireOtherVersions());
        return reactiveConfig == null ? call(auth, locale, actor -> AiModelPlanPayload.View.receipt(service.publishModelPlan(actor, meta,
                request.expectedVersion(), settings, retireOtherVersions)))
                : reactiveConfig.publishModelPlan(auth, meta, request.expectedVersion(), settings, retireOtherVersions)
                .map(AiModelPlanPayload.View::receipt).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    public record ModelPlanStateRequest(@NotNull @Min(0) Long expectedVersion,
                                        @NotNull @Valid DefinitionRef planRef,
                                        @NotNull Boolean enabled) implements StrictPlatformRequest {
    }

    @PostMapping("/setModelPlanEnabled")
    @PreAuthorize("hasAnyAuthority('admin','aiConfiguration:manage')")
    public Mono<ResultContext<CommandReceipt<AiModelPlanPayload.View>>> setModelPlanEnabled(Authentication auth,
                                                                                            @Valid @RequestBody ModelPlanStateRequest request, @RequestHeader("Idempotency-Key") String key,
                                                                                            ServerWebExchange http, Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        return reactiveConfig == null ? call(auth, locale, actor -> AiModelPlanPayload.View.receipt(service.setModelPlanEnabled(actor, meta,
                request.expectedVersion(), request.planRef(), request.enabled())))
                : reactiveConfig.setModelPlanEnabled(auth, meta, request.expectedVersion(), request.planRef(), request.enabled())
                .map(AiModelPlanPayload.View::receipt).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }
}
