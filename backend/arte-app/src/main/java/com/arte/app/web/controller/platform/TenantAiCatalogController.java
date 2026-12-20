package com.arte.app.web.controller.platform;

import com.arte.app.platform.ai.R2dbcAiConfigurationService;
import com.arte.app.platform.ai.R2dbcModelAclOperations;
import com.arte.app.platform.ai.R2dbcTenantAiCatalog;
import com.arte.app.platform.ai.TenantAiCatalog;
import com.arte.app.platform.ai.TenantAiCatalog.Audience;
import com.arte.app.platform.ai.TenantAiCatalog.PlanAudience;
import com.arte.app.web.platform.AiConnectionPayload;
import com.arte.app.web.platform.AiModelPlanPayload;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.app.web.platform.StrictPlatformRequest;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import static com.arte.app.web.controller.platform.WorkspaceAiConfigurationController.*;

/** Management endpoints for the current tenant directory, authorized against the path tenant. */
@RestController
@RequestMapping("/tenant/{tenantId}/ai")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public class TenantAiCatalogController {
    private final R2dbcTenantAiCatalog catalog;
    private final R2dbcAiConfigurationService platform;
    private final R2dbcModelAclOperations models;

    public TenantAiCatalogController(R2dbcTenantAiCatalog catalog, R2dbcAiConfigurationService platform, R2dbcModelAclOperations models) {
        this.catalog = catalog;
        this.platform = platform;
        this.models = models;
    }

    @PostMapping("/getConnections")
    public Mono<ResultContext<AiConnectionPayload.View>> connections(Authentication auth, @PathVariable String tenantId, Locale locale) {
        return catalog.get(auth, tenantId).flatMap(this::connectionView).map(value -> success(value, locale));
    }

    @PostMapping("/publishConnection")
    public Mono<ResultContext<CommandReceipt<AiConnectionPayload.View>>> publishConnection(Authentication auth, @PathVariable String tenantId,
                    @Valid @RequestBody ConnectionRequest request, @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return connectionReceipt(catalog.publishConnection(auth, tenantId, meta(key, http), request.expectedVersion(), request.settings().settings()), locale);
    }

    @PostMapping("/setConnectionEnabled")
    public Mono<ResultContext<CommandReceipt<AiConnectionPayload.View>>> connectionState(Authentication auth, @PathVariable String tenantId,
                    @Valid @RequestBody ConnectionStateRequest request, @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return connectionReceipt(catalog.setConnectionEnabled(auth, tenantId, meta(key, http), request.expectedVersion(), request.id(), request.enabled()), locale);
    }

    @PostMapping("/setConnectionVersionEnabled")
    public Mono<ResultContext<CommandReceipt<AiConnectionPayload.View>>> connectionVersionState(Authentication auth, @PathVariable String tenantId,
                    @Valid @RequestBody ConnectionVersionStateRequest request, @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return connectionReceipt(catalog.setConnectionVersionEnabled(auth, tenantId, meta(key, http), request.expectedVersion(), request.reference(), request.enabled()), locale);
    }

    @PostMapping("/getModelPlans")
    public Mono<ResultContext<PlanView>> plans(Authentication auth, @PathVariable String tenantId, Locale locale) {
        return catalog.get(auth, tenantId).map(PlanView::from).map(value -> success(value, locale));
    }

    @PostMapping("/listWorkspaces")
    public Mono<ResultContext<List<R2dbcTenantAiCatalog.WorkspaceOption>>> workspaces(Authentication auth, @PathVariable String tenantId, Locale locale) {
        return catalog.workspaces(auth, tenantId).map(value -> success(value, locale));
    }

    @PostMapping("/publishModelPlan")
    public Mono<ResultContext<CommandReceipt<PlanView>>> publishPlan(Authentication auth, @PathVariable String tenantId,
                    @Valid @RequestBody PublishPlan request, @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return planReceipt(catalog.publishModelPlan(auth, tenantId, meta(key, http), request.expectedVersion(), request.settings().settings(),
                Boolean.TRUE.equals(request.retireOtherVersions()), request.audience()), locale);
    }

    @PostMapping("/setModelPlanEnabled")
    public Mono<ResultContext<CommandReceipt<PlanView>>> planState(Authentication auth, @PathVariable String tenantId,
                    @Valid @RequestBody ModelPlanStateRequest request, @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return planReceipt(catalog.setModelPlanEnabled(auth, tenantId, meta(key, http), request.expectedVersion(), request.planRef(), request.enabled()), locale);
    }

    @PostMapping("/setModelPlanAudience")
    public Mono<ResultContext<CommandReceipt<PlanView>>> planAudience(Authentication auth, @PathVariable String tenantId,
                    @Valid @RequestBody SetAudience request, @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return planReceipt(catalog.setModelPlanAudience(auth, tenantId, meta(key, http), request.expectedVersion(), request.planRef(), request.audience()), locale);
    }

    public record PublishPlan(@NotNull @Min(0) Long expectedVersion, @NotNull @Valid ModelPlanFields settings,
                              Boolean retireOtherVersions, @NotNull @Valid Audience audience) implements StrictPlatformRequest {
    }

    public record SetAudience(@NotNull @Min(0) Long expectedVersion, @NotNull DefinitionRef planRef,
                              @NotNull @Valid Audience audience) implements StrictPlatformRequest {
    }

    public record ActivateAdoption(@NotNull @Min(1) Long expectedVersion, @NotBlank String approvalReference) implements StrictPlatformRequest {
    }

    @PostMapping("/activateAdoption")
    public Mono<ResultContext<CommandReceipt<PlanView>>> activateAdoption(Authentication auth, @PathVariable String tenantId,
            @Valid @RequestBody ActivateAdoption request, @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return planReceipt(catalog.activateAdoption(auth, tenantId, meta(key, http), request.expectedVersion(), request.approvalReference()), locale);
    }

    public record ImportLegacyPlan(@NotNull @Min(0) Long expectedVersion, @NotBlank String workspaceId,
                                   @NotNull DefinitionRef sourceBinding, @NotBlank String connectionId, @NotBlank String planId,
                                   @NotNull Boolean continueRate, @NotBlank String approvalReference) implements StrictPlatformRequest {
    }

    @PostMapping("/importLegacyPlan")
    public Mono<ResultContext<CommandReceipt<PlanView>>> importLegacyPlan(Authentication auth, @PathVariable String tenantId,
            @Valid @RequestBody ImportLegacyPlan request, @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return planReceipt(catalog.importLegacyPlan(auth, meta(key, http), new Scope(tenantId, request.workspaceId()), request.expectedVersion(),
                request.sourceBinding(), request.connectionId(), request.planId(), request.continueRate(), request.approvalReference(), models), locale);
    }

    public record PlanView(String tenantId, long version, boolean initialized, boolean adoptionEnabled, List<AiModelPlanPayload.Plan> plans,
                           List<PlanAudience> audiences) {
        static PlanView from(TenantAiCatalog.View view) {
            var definition = AiModelPlanPayload.View.from(view.catalogView());
            return new PlanView(view.tenantId(), definition.version(), definition.initialized(), view.adoptionEnabled(),
                    definition.plans(), view.state().audiences());
        }
    }

    private Mono<AiConnectionPayload.View> connectionView(TenantAiCatalog.View view) {
        return catalog.allowedConnectionOrigins(view)
                .map(origins -> AiConnectionPayload.View.from(view.catalogView(), origins, platform.generationRoutes()).scopedTo(view.tenantId()));
    }

    private Mono<ResultContext<CommandReceipt<AiConnectionPayload.View>>> connectionReceipt(
            Mono<CommandReceipt<TenantAiCatalog.View>> command, Locale locale) {
        return command.flatMap(receipt -> connectionView(receipt.value()).map(value -> map(receipt, ignored -> value)))
                .map(value -> success(value, locale));
    }

    private static Mono<ResultContext<CommandReceipt<PlanView>>> planReceipt(Mono<CommandReceipt<TenantAiCatalog.View>> command, Locale locale) {
        return command.map(receipt -> map(receipt, PlanView::from)).map(value -> success(value, locale));
    }

    private static <R, T> CommandReceipt<T> map(CommandReceipt<R> receipt, Function<R, T> project) {
        return new CommandReceipt<>(receipt.operationId(), receipt.status(), receipt.delivery(), project.apply(receipt.value()),
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt());
    }

    private static CommandMeta meta(String key, ServerWebExchange http) {
        return new CommandMeta(key, PlatformHttpContext.traceId(http));
    }

    private static <T> ResultContext<T> success(T value, Locale locale) {
        return ResultContext.success(value, ResultCodeEnum.SUCCESS, locale);
    }
}
