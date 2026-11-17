package com.arte.ainew.web.controller;

import com.arte.ainew.api.entry.ActionConfigurations.*;
import com.arte.ainew.api.entry.ActionMessageTemplate;
import com.arte.ainew.application.entry.ActionConfigurationService;
import com.arte.ainew.spi.auth.ActionConfigurationAccess;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.Map;

/**
 * AI 任务个人配置，调用身份由宿主认证适配器捕获。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:14 ✾
 */
@RestController
@RequestMapping("/ai-new/action")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-action.enabled"}, havingValue = "true")
public class NewAiActionConfigurationController {

    private final ActionConfigurationService configurations;
    private final ActionConfigurationAccess access;

    public NewAiActionConfigurationController(ActionConfigurationService configurations, ActionConfigurationAccess access) {
        this.configurations = configurations;
        this.access = access;
    }

    public record ListRequest(@NotNull Scope scope, String cursor, @Size(max = 100) String keyword,
                              VersionFilter versionFilter) {
    }

    public record DetailRequest(@NotNull Scope scope, @NotBlank String entryId, String cursor) {
    }

    public record SaveRequest(@NotNull Scope scope, @NotBlank String entryId, @NotBlank String expectedVersion,
                              @NotNull DefinitionRef definitionRef, String presetId, String fromPresetRevision,
                              @NotNull Map<String, JsonNode> overrides, ActionMessageTemplate.Mode templateMode,
                              ActionMessageTemplate.Personal messageTemplate) {
    }

    public record ValidateRequest(@NotNull Scope scope, @NotBlank String entryId, @NotNull DefinitionRef definitionRef,
                                  @NotNull @Size(max = 16) Map<String, JsonNode> overrides,
                                  ActionMessageTemplate.Personal messageTemplate) {
    }

    @PostMapping("/validateTemplate")
    public Mono<ResultContext<ActionMessageTemplate.Validation>> validate(Authentication authentication,
                       @Valid @RequestBody ValidateRequest request, Locale locale) {
        return configurations.validateTemplate(access.capture(authentication), request.scope(), request.entryId(),
                request.definitionRef(), request.overrides(), request.messageTemplate()).map(value -> success(value, locale));
    }

    public record ActivateRequest(@NotNull Scope scope, @NotBlank String entryId, @NotBlank String expectedVersion,
                                  @NotNull Selection selection, String presetId, String presetRevision) {
    }

    public record ReceiptRequest(@NotNull Scope scope, @NotBlank String entryId, @NotBlank String operationKey) {
    }

    public record EnableRequest(@NotNull Scope scope, @NotBlank String entryId, @NotBlank String expectedVersion,
                                @NotNull Boolean enabled) {
    }

    @PostMapping("/setEnabled")
    public Mono<ResultContext<Receipt>> enable(Authentication authentication, @Valid @RequestBody EnableRequest request,
                                               @RequestHeader("Idempotency-Key") String key, Locale locale) {
        return configurations.enable(access.capture(authentication), request.scope(), request.entryId(), key,
                new Enable(request.expectedVersion(), request.enabled())).map(value -> success(value, locale));
    }

    @PostMapping("/listConfigurations")
    public Mono<ResultContext<Page<Summary>>> list(Authentication authentication, @Valid @RequestBody ListRequest request, Locale locale) {
        return configurations.list(access.capture(authentication), request.scope(), request.cursor(),
                request.keyword(), request.versionFilter()).map(value -> success(value, locale));
    }

    @PostMapping("/getConfiguration")
    public Mono<ResultContext<Detail>> get(Authentication authentication, @Valid @RequestBody DetailRequest request, Locale locale) {
        return configurations.detail(access.capture(authentication), request.scope(), request.entryId(), request.cursor())
                .map(value -> success(value, locale));
    }

    @PostMapping("/saveRevision")
    public Mono<ResultContext<Receipt>> save(Authentication authentication, @Valid @RequestBody SaveRequest request,
                                             @RequestHeader("Idempotency-Key") String key, Locale locale) {
        var command = new Save(request.expectedVersion(), request.definitionRef(), request.presetId(), request.fromPresetRevision(), request.overrides(),
                request.templateMode(), request.messageTemplate());
        return configurations.save(access.capture(authentication), request.scope(), request.entryId(), key, command)
                .map(value -> success(value, locale));
    }

    @PostMapping("/setActiveRevision")
    public Mono<ResultContext<Receipt>> activate(Authentication authentication, @Valid @RequestBody ActivateRequest request,
                                                 @RequestHeader("Idempotency-Key") String key, Locale locale) {
        var ref = request.presetId() == null && request.presetRevision() == null ? null
                : new RevisionRef(request.presetId(), request.presetRevision());
        var command = new Activate(request.expectedVersion(), request.selection(), ref);
        return configurations.activate(access.capture(authentication), request.scope(), request.entryId(), key, command)
                .map(value -> success(value, locale));
    }

    @PostMapping("/configurationReceipt")
    public Mono<ResultContext<Receipt>> receipt(Authentication authentication, @Valid @RequestBody ReceiptRequest request, Locale locale) {
        return configurations.receipt(access.capture(authentication), request.scope(), request.entryId(), request.operationKey())
                .map(value -> success(value, locale));
    }

    private static <T> ResultContext<T> success(T value, Locale locale) {
        return ResultContext.success(value, ResultCodeEnum.SUCCESS, locale);
    }
}
