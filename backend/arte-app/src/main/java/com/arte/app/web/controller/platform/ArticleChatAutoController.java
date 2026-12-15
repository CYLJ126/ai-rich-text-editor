package com.arte.app.web.controller.platform;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.ConversationExceptionHandler;
import com.arte.ai.web.request.ConversationRequests;
import com.arte.app.platform.article.ArticleChatAutoPreparation;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.IResult;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.reference.DefinitionRef;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;

/** 将自动选材的报价、独立授权及恢复与聊天发送分开。 */
@RestController
@RequestMapping("/article/ai/chat-auto")
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.article.writing.enabled", "arte.article.search.chat.auto-enabled"},
        havingValue = "true")
public class ArticleChatAutoController {
    private static final Set<String> SCOPES = Set.of(AdmissionAuthorization.CONVERSATION,
            AdmissionAuthorization.READ, AdmissionAuthorization.INVOKE);
    private final AiHttpContext http;
    private final ArticleChatAutoPreparation preparations;

    public ArticleChatAutoController(AiHttpContext http, ArticleChatAutoPreparation preparations) {
        this.http = http;
        this.preparations = preparations;
    }

    public record Quote(@Valid @NotNull ConversationRequests.Scope scope,
                        @NotBlank @Size(max = 128) String draftKey, @NotBlank @Size(max = 128) String draftVersion,
                        @NotBlank @Size(max = 256) String conversationId, @NotBlank @Size(max = 256) String articleId,
                        @Positive long revision, @NotBlank @Size(max = 2000) String question,
                        @NotNull DefinitionRef binding, @NotNull DefinitionRef capability,
                        @NotBlank @Size(max = 256) String budgetRef) {
        ArticleChatAutoPreparation.Input input() {
            return new ArticleChatAutoPreparation.Input(draftKey, draftVersion, conversationId, articleId, Long.toString(revision),
                    question.trim(), binding.requireType("binding"), capability.requireType("capability"), budgetRef);
        }
    }

    public record Confirm(@Valid @NotNull ConversationRequests.Scope scope,
                          @NotBlank @Size(min = 64, max = 64) String preparationId,
                          @NotBlank @Size(min = 64, max = 64) String fingerprint) {
    }

    public record Lookup(@Valid @NotNull ConversationRequests.Scope scope,
                          @NotBlank @Size(min = 64, max = 64) String preparationId) {
    }

    @PostMapping("/quote")
    @PreAuthorize("isAuthenticated()")
    public Mono<ResultContext<ArticleChatAutoPreparation.Preview>> quote(@RequestBody @Valid Quote request, Authentication auth, Locale locale) {
        return http.preparePreview(auth, request.scope(), SCOPES, Duration.ofSeconds(15), context ->
                        preparations.quote(request.input(), context))
                .map(out -> ResultContext.success(out, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/confirm")
    @PreAuthorize("isAuthenticated()")
    public Mono<ResultContext<ArticleChatAutoPreparation.Status>> confirm(@RequestBody @Valid Confirm request, Authentication auth, Locale locale) {
        return http.prepare(auth, request.scope(), SCOPES, Duration.ofSeconds(20), null, request.preparationId(), context ->
                        preparations.authorizeAndStart(request.preparationId(), request.fingerprint(), context))
                .map(out -> ResultContext.success(out, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/status")
    @PreAuthorize("isAuthenticated()")
    public Mono<ResultContext<ArticleChatAutoPreparation.Status>> status(@RequestBody @Valid Lookup request, Authentication auth, Locale locale) {
        return http.preparePreview(auth, request.scope(), SCOPES, Duration.ofSeconds(15), context ->
                        preparations.status(request.preparationId(), context))
                .map(out -> ResultContext.success(out, ResultCodeEnum.SUCCESS, locale));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<IResult> failure(Exception error, ServerWebExchange exchange, Locale locale) {
        return ConversationExceptionHandler.handleAiFailure(error, exchange, locale);
    }
}
