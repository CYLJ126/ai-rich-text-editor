package com.arte.app.web.controller.platform;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.ConversationExceptionHandler;
import com.arte.ai.web.request.ConversationRequests;
import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.app.platform.article.R2dbcArticleChatPassages;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.IResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.http.ResponseEntity;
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

/** 文章聊天的试检索与勾选入口。 */
@RestController
@RequestMapping("/article/ai/chat-trial")
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.article.writing.enabled", "arte.article.search.chat.enabled",
        "arte.article.search.chat.trial-enabled"}, havingValue = "true")
public class ArticleChatTrialController {
    private static final Set<String> SCOPES = Set.of(AdmissionAuthorization.CONVERSATION,
            AdmissionAuthorization.READ, AdmissionAuthorization.INVOKE);
    private final AiHttpContext http;
    private final ConversationService conversations;
    private final R2dbcArticleChatPassages passages;

    public ArticleChatTrialController(AiHttpContext http, ConversationService conversations, R2dbcArticleChatPassages passages) {
        this.http = http;
        this.conversations = conversations;
        this.passages = passages;
    }

    public record Target(@Valid @NotNull ConversationRequests.Scope scope,
                         @NotBlank @Size(max = 256) String conversationId,
                         @NotBlank @Size(max = 256) String articleId,
                         @Positive long revision, Boolean retained,
                         @Size(max = 64) String draftId, @PositiveOrZero Long draftRevision,
                         @Size(max = 128) @Pattern(regexp = "[A-Za-z0-9_-]+") String chapter) {
        ResourceSelection selection() {
            if ((draftId == null) != (draftRevision == null) || draftId != null && !Boolean.TRUE.equals(retained)) {
                throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED);
            }
            String range = Boolean.TRUE.equals(retained) ? ArticleAiContextAdapter.ChatPassages.RETAINED_VERSION
                    : ArticleAiContextAdapter.ChatPassages.DISCOVER;
            return new ResourceSelection("article", articleId, Long.toString(revision), draftId, draftRevision, range, null);
        }
    }

    public record Trial(@Valid @NotNull Target target, @NotBlank @Size(max = 16_000) String question) {
    }

    public record Apply(@Valid @NotNull Target target, @NotBlank @Size(min = 64, max = 64) String token,
                        @NotNull @Size(min = 1, max = 32) Set<@NotNull Integer> items) {
    }

    @PostMapping("/prepare")
    @PreAuthorize("isAuthenticated()")
    public Mono<ResultContext<R2dbcArticleChatPassages.TrialPreview>> prepare(@RequestBody @Valid Trial request, Authentication auth, Locale locale) {
        var target = request.target();
        return http.preparePreview(auth, target.scope(), SCOPES, Duration.ofSeconds(15), context ->
                        conversations.find(target.conversationId(), context).flatMap(conversation -> {
                            requireActive(conversation);
                            return passages.trial(target.selection(), request.question().trim(), target.chapter(), target.conversationId(), context);
                        }))
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/apply")
    @PreAuthorize("isAuthenticated()")
    public Mono<ResultContext<ResourceSelection>> apply(@RequestBody @Valid Apply request, Authentication auth, Locale locale) {
        var target = request.target();
        return http.preparePreview(auth, target.scope(), SCOPES, Duration.ofSeconds(15), context ->
                        conversations.find(target.conversationId(), context).flatMap(conversation -> {
                            requireActive(conversation);
                            return passages.apply(target.selection(), request.token(), request.items(), target.conversationId(), context);
                        }))
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale));
    }

    private static void requireActive(Conversation conversation) {
        if (conversation.state() != Conversation.State.ACTIVE) {
            throw new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_ACTIVE);
        }
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<IResult> failure(Exception error, ServerWebExchange exchange, Locale locale) {
        return ConversationExceptionHandler.handleAiFailure(error, exchange, locale);
    }
}
