package com.arte.app.web.controller.platform;

import com.arte.app.platform.ai.R2dbcLegacyModelRetirement;
import com.arte.app.platform.ai.R2dbcLegacyModelRetirement.Preview;
import com.arte.app.platform.ai.R2dbcLegacyModelRetirement.State;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.app.web.platform.StrictPlatformRequest;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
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

import java.util.Locale;

@RestController
@RequestMapping("/workspace/ai/legacy-model-retirement")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public class LegacyModelRetirementController {
    private final R2dbcLegacyModelRetirement retirement;

    public LegacyModelRetirementController(R2dbcLegacyModelRetirement retirement) {
        this.retirement = retirement;
    }

    public record RetireRequest(@NotNull @Min(0) Long expectedVersion, @NotBlank String approvalReference) implements StrictPlatformRequest {
    }

    @PostMapping("/preview")
    public Mono<ResultContext<Preview>> preview(Authentication auth, Locale locale) {
        return retirement.preview(auth).map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/retire")
    public Mono<ResultContext<CommandReceipt<State>>> retire(Authentication auth, @Valid @RequestBody RetireRequest request,
            @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        return retirement.retire(auth, meta, request.expectedVersion(), request.approvalReference())
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }
}
