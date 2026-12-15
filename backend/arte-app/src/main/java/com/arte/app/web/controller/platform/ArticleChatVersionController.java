package com.arte.app.web.controller.platform;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.ConversationExceptionHandler;
import com.arte.ai.web.request.ConversationRequests;
import com.arte.app.platform.article.ArticleChatVersionIndex;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.IResult;
import com.arte.core.pojo.ResultContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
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

/** 提供显式选定版本的索引状态与按需构建。 */
@RestController
@RequestMapping("/article/ai/chat-version")
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.article.writing.enabled", "arte.article.search.chat.enabled",
        "arte.article.search.chat.version-enabled", "arte.article.search.elasticsearch.enabled",
        "arte.article.search.semantic.enabled"}, havingValue = "true")
public class ArticleChatVersionController {
    private final AiHttpContext http;
    private final ArticleChatVersionIndex index;

    public ArticleChatVersionController(AiHttpContext http, ArticleChatVersionIndex index) {
        this.http = http;
        this.index = index;
    }

    public record Query(@Valid @NotNull ConversationRequests.Scope scope, @NotBlank @Size(max = 256) String articleId,
                        @Positive long revision, @Size(max = 256) String draftId, @PositiveOrZero Long draftRevision,
                        Boolean retry) {
    }

    @PostMapping("/index")
    @PreAuthorize("isAuthenticated()")
    public Mono<ResultContext<ArticleChatVersionIndex.Status>> status(@RequestBody @Valid Query request, Authentication authentication,
                                                                      Locale locale) {
        var selected = new ResourceSelection("article", request.articleId(), Long.toString(request.revision()), request.draftId(),
                request.draftRevision(), "@retrieve-version-v1", null);
        return http.preparePreview(authentication, request.scope(), Set.of(AdmissionAuthorization.READ, AdmissionAuthorization.INVOKE),
                        Duration.ofSeconds(15), context -> index.status(selected, Boolean.TRUE.equals(request.retry()), context))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<IResult> failure(Exception error, ServerWebExchange exchange, Locale locale) {
        return ConversationExceptionHandler.handleAiFailure(error, exchange, locale);
    }
}
