package com.arte.app.web.controller.platform;

import com.arte.app.platform.ai.R2dbcWorkspaceModelCutover;
import com.arte.app.platform.ai.WorkspaceModelCutover.Plan;
import com.arte.app.platform.ai.WorkspaceModelCutover.Preview;
import com.arte.app.platform.ai.WorkspaceModelCutover.View;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.app.web.platform.StrictPlatformRequest;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Locale;
import java.util.Optional;

@RestController
@RequestMapping("/workspace/ai/model-cutover")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public class WorkspaceModelCutoverController {
    private final R2dbcWorkspaceModelCutover cutover;

    public WorkspaceModelCutoverController(R2dbcWorkspaceModelCutover cutover) {
        this.cutover = cutover;
    }

    public record PlanRequest(@NotNull @Valid Plan plan) implements StrictPlatformRequest {
    }

    public record FinishRequest(@NotNull Scope scope, @NotNull @Min(1) Long expectedVersion) implements StrictPlatformRequest {
    }

    @PostMapping("/get")
    public Mono<ResultContext<Optional<View>>> get(Authentication auth,
            @RequestBody @Valid WorkspaceAiConfigurationController.ScopeRequest request, Locale locale) {
        return cutover.get(auth, request.scope()).singleOptional().map(value -> success(value, locale));
    }

    @PostMapping("/preview")
    public Mono<ResultContext<Preview>> preview(Authentication auth, @RequestBody @Valid PlanRequest request, Locale locale) {
        return cutover.preview(auth, request.plan()).map(value -> success(value, locale));
    }

    @PostMapping("/freeze")
    public Mono<ResultContext<CommandReceipt<View>>> freeze(Authentication auth, @RequestBody @Valid PlanRequest request,
            @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return cutover.freeze(auth, meta(key, http), request.plan()).map(value -> success(value, locale));
    }

    @PostMapping("/switch")
    public Mono<ResultContext<CommandReceipt<View>>> activate(Authentication auth, @RequestBody @Valid FinishRequest request,
            @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return cutover.finish(auth, meta(key, http), request.scope(), request.expectedVersion(), false).map(value -> success(value, locale));
    }

    @PostMapping("/rollback")
    public Mono<ResultContext<CommandReceipt<View>>> rollback(Authentication auth, @RequestBody @Valid FinishRequest request,
            @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return cutover.finish(auth, meta(key, http), request.scope(), request.expectedVersion(), true).map(value -> success(value, locale));
    }

    @PostMapping("/retire")
    public Mono<ResultContext<CommandReceipt<View>>> retire(Authentication auth, @RequestBody @Valid FinishRequest request,
            @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        return cutover.retire(auth, meta(key, http), request.scope(), request.expectedVersion()).map(value -> success(value, locale));
    }

    private static CommandMeta meta(String key, ServerWebExchange http) {
        return new CommandMeta(key, PlatformHttpContext.traceId(http));
    }

    private static <T> ResultContext<T> success(T value, Locale locale) {
        return ResultContext.success(value, ResultCodeEnum.SUCCESS, locale);
    }
}
