package com.arte.ainew.web.controller;

import com.arte.ainew.api.entry.ActionTemplateTrial;
import com.arte.ainew.api.entry.PreparedActionService;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.entry.ActionConfigurationService;
import com.arte.ainew.application.entry.ActionTemplateSamples;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.spi.auth.ActionConfigurationAccess;
import com.arte.ainew.web.NewAiHttpContext;
import com.arte.ainew.web.request.ConversationRequests;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.Scope;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.arte.core.enums.ResultCodeEnum.AI_ACTION_NOT_FOUND;

/**
 * 配置页固定示例以及独立的试跑受理和恢复接口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 14:00 ✾
 */
@RestController
@RequestMapping("/ai-new/action")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-action.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public class NewAiActionTemplateTrialController {

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
    private final PreparedActionService actions;
    private final ActionTemplateSamples samples;
    private final ActionConfigurationService configurations;
    private final ActionConfigurationAccess access;
    private final NewAiHttpContext contexts;

    public NewAiActionTemplateTrialController(PreparedActionService actions, ActionTemplateSamples samples,
                                              ActionConfigurationService configurations, ActionConfigurationAccess access,
                                              NewAiHttpContext contexts) {
        this.actions = actions;
        this.samples = samples;
        this.configurations = configurations;
        this.access = access;
        this.contexts = contexts;
    }

    public record SampleQuery(@NotNull Scope scope, @NotBlank String entryId) {
    }

    public record Prepare(@NotNull Scope scope, @NotBlank String entryId, @NotBlank String sampleId,
                          @NotNull ActionTemplateTrial.Variant variant, boolean compareWithDefault,
                          String instruction, @NotNull com.arte.core.pojo.reference.DefinitionRef capability,
                          @NotNull com.arte.core.pojo.reference.DefinitionRef binding, @NotBlank String budgetRef,
                          long maxInputTokens, int maxOutputTokens, int timeoutSeconds) {
    }

    public record Submit(@NotNull Scope scope, @NotBlank String prepareId) {
    }

    public record Receipt(@NotNull Scope scope, @NotBlank String prepareId, @NotBlank String operationKey) {
    }

    public record ReceiptView(boolean accepted, AcceptedExecution execution) {
    }

    public record ResultQuery(@NotNull Scope scope, @NotBlank String invocationId) {
    }

    @PostMapping("/templateSamples")
    public Mono<ResultContext<List<ActionTemplateSamples.SampleInfo>>> samples(Authentication authentication,
                                                                               @Valid @RequestBody SampleQuery body) {
        if (!configurations.templatesEnabled()) throw new AdmissionException(AI_ACTION_NOT_FOUND);
        return configurations.detail(access.capture(authentication), body.scope(), body.entryId(), null)
                .map(detail -> ResultContext.success(samples.catalog(body.entryId())));
    }

    @PostMapping("/prepareTemplateTrial")
    public Mono<ResultContext<ActionTemplateTrial.Comparison>> prepare(@Valid @RequestBody Prepare body,
                                                                       HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!configurations.templatesEnabled()) throw new AdmissionException(AI_ACTION_NOT_FOUND);
        var sample = samples.get(body.entryId(), body.sampleId());
        var intent = new PreparedActionService.Intent(body.entryId(), samples.reference(sample, "target"),
                samples.reference(sample, "before"), samples.reference(sample, "after"), List.of(), Map.of(), body.instruction(),
                body.capability(), body.binding(), body.maxInputTokens(), body.maxOutputTokens());
        return contexts.prepare(scope(body.scope()), Set.of(AdmissionAuthorization.INVOKE), Duration.ofSeconds(body.timeoutSeconds()),
                        body.budgetRef(), null, current -> actions.prepareTemplateTrial(intent, body.variant(), body.compareWithDefault(), null, current))
                .map(value -> value.withSource(new ActionTemplateTrial.Source("SAMPLE", sample.title(), sample.version(), null)))
                .map(ResultContext::success);
    }

    @PostMapping("/submitTemplateTrial")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<ResultContext<AcceptedExecution>> submit(@Valid @RequestBody Submit body,
                                                         @RequestHeader("Idempotency-Key") String key) {
        return contexts.create(scope(body.scope()), Set.of(AdmissionAuthorization.INVOKE), READ_TIMEOUT, null, key)
                .flatMap(current -> actions.submitTemplateTrial(body.prepareId(), current)).map(ResultContext::success);
    }

    @PostMapping("/templateTrialReceipt")
    public Mono<ResultContext<ReceiptView>> receipt(@Valid @RequestBody Receipt body) {
        return contexts.read(scope(body.scope()), Set.of(AdmissionAuthorization.INVOKE), READ_TIMEOUT, false, body.operationKey(),
                        current -> actions.templateTrialReceipt(body.prepareId(), current).map(Optional::of).defaultIfEmpty(Optional.empty()))
                .map(value -> ResultContext.success(new ReceiptView(value.isPresent(), value.orElse(null))));
    }

    @PostMapping("/templateTrialResult")
    public Mono<ResultContext<ActionTemplateTrial.Result>> result(@Valid @RequestBody ResultQuery body, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return contexts.read(scope(body.scope()), Set.of(AdmissionAuthorization.READ), READ_TIMEOUT, false,
                current -> actions.templateTrialResult(body.invocationId(), current)).map(ResultContext::success);
    }

    private static ConversationRequests.Scope scope(Scope scope) {
        return new ConversationRequests.Scope(scope.tenantId(), scope.workspaceId());
    }
}
