package com.arte.ai.web.controller;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.entry.ChatCommandService;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.entry.ChatCommands.*;
import com.arte.ai.spi.auth.ToolManagementAccess;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.request.ConversationRequests;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.ResultContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import io.r2dbc.spi.R2dbcException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 会话命令控制器
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 19:12 ✾
 */
@RestController
@RequestMapping("/ai/chat/commands")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public class AiChatCommandController {
    private static final Set<String> READ = Set.of(AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.READ);
    private static final Set<String> SEND = Set.of(AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.READ, AdmissionAuthorization.INVOKE);
    private final ChatCommandService commands;
    private final com.arte.ai.api.entry.ChatResultEvidenceService results;
    private final AiHttpContext contexts;
    private final ObjectProvider<ToolManagementAccess> toolAccess;
    private final Duration controlTimeout;
    private final Duration maximumTimeout;

    public AiChatCommandController(ChatCommandService commands, AiHttpContext contexts,
                                      ObjectProvider<ToolManagementAccess> toolAccess, AiProperties properties) {
        this(commands, contexts, toolAccess, properties, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AiChatCommandController(ChatCommandService commands, AiHttpContext contexts,
                                      ObjectProvider<ToolManagementAccess> toolAccess, AiProperties properties,
                                      com.arte.ai.api.entry.ChatResultEvidenceService results) {
        this.commands = commands;
        this.results = results;
        this.contexts = contexts;
        this.toolAccess = toolAccess;
        this.maximumTimeout = properties.limits().maximumTimeout();
        this.controlTimeout = shorter(Duration.ofSeconds(15), maximumTimeout);
    }

    public record Query(@Valid @NotNull ConversationRequests.Scope scope, @NotNull String conversationId,
                        String operationKey) {
    }

    public record Edit(@Valid @NotNull ConversationRequests.Scope scope, @NotNull String conversationId,
                       @NotNull ApplyDefaults defaults) {
    }

    public record Draft(@Valid @NotNull ConversationRequests.Scope scope, @NotNull Intent intent) {
    }

    public record Send(@Valid @NotNull ConversationRequests.Scope scope, @NotNull Intent intent,
                       @NotNull String confirmation, Confirmation mode) {
        public Send {
            if (mode == null) mode = Confirmation.ONCE;
        }
    }

    public record Revoke(@Valid @NotNull ConversationRequests.Scope scope, @NotNull String conversationId,
                         long version) {
    }

    @PostMapping("/defaults/get")
    public Mono<ResultContext<Defaults>> defaults(Authentication authentication, @Valid @RequestBody Query request, Locale locale) {
        return contexts.read(authentication, request.scope(), READ, controlTimeout, false, current -> commands.defaults(request.conversationId(), current))
                .map(value -> success(value, locale));
    }

    @PostMapping("/defaults/apply")
    public Mono<ResultContext<Defaults>> apply(@Valid @RequestBody Edit request, @RequestHeader("Idempotency-Key") String key,
                                               Authentication authentication, Locale locale) {
        var session = capture(authentication);
        var write = contexts.prepare(authentication, request.scope(), READ, controlTimeout, null, key,
                current -> commands.applyDefaults(request.conversationId(), key, request.defaults(), session, current));
        return contexts.read(authentication, request.scope(), READ, controlTimeout, false,
                        current -> commands.appliedDefaults(request.conversationId(), key, request.defaults(), current))
                .switchIfEmpty(write).map(value -> success(value, locale));
    }

    @PostMapping("/confirmation/get")
    public Mono<ResultContext<ConfirmedScope>> confirmation(Authentication authentication, @Valid @RequestBody Query request, Locale locale) {
        return contexts.read(authentication, request.scope(), READ, controlTimeout, false,
                        current -> commands.confirmedScope(request.conversationId(), current))
                .map(value -> success(value, locale)).defaultIfEmpty(success(null, locale));
    }

    @PostMapping("/confirmation/revoke")
    public Mono<ResultContext<Boolean>> revoke(Authentication authentication, @Valid @RequestBody Revoke request, Locale locale) {
        return contexts.prepare(authentication, request.scope(), READ, controlTimeout, null, null,
                        current -> commands.revokeScope(request.conversationId(), request.version(), current))
                .map(value -> success(value, locale));
    }

    @PostMapping("/preflight")
    public Mono<ResultContext<Preview>> preflight(@Valid @RequestBody Draft request, Authentication authentication, Locale locale) {
        var session = capture(authentication);
        return contexts.preparePreview(authentication, request.scope(), SEND, controlTimeout,
                        current -> commands.preflight(request.intent(), session, current))
                .map(value -> success(value, locale));
    }

    @PostMapping("/send")
    public Mono<ResultContext<Status>> send(@Valid @RequestBody Send request, @RequestHeader("Idempotency-Key") String key,
                                            Authentication authentication, Locale locale) {
        var session = capture(authentication);
        Duration timeout = request.intent().imageGeneration() ? maximumTimeout
                : shorter(Duration.ofSeconds(request.intent().timeoutSeconds()), maximumTimeout);
        var write = contexts.prepare(authentication, request.scope(), SEND, timeout, null, key,
                current -> commands.send(request.intent(), request.confirmation(), request.mode(), key, session, current));
        return contexts.read(authentication, request.scope(), READ, controlTimeout, false,
                        current -> commands.existing(request.intent(), request.confirmation(), request.mode(), key, current))
                .filter(value -> value.state() != State.PENDING)
                .switchIfEmpty(write).retryWhen(mysqlDeadlock()).map(value -> success(value, locale));
    }

    @PostMapping("/status")
    public Mono<ResultContext<Status>> status(Authentication authentication, @Valid @RequestBody Query request, Locale locale) {
        return contexts.read(authentication, request.scope(), READ, controlTimeout, false,
                        current -> commands.status(request.conversationId(), request.operationKey(), current))
                .map(value -> success(value, locale)).defaultIfEmpty(success(null, locale));
    }

    public record CandidateQuery(@Valid @NotNull ConversationRequests.Scope scope,
                                 @NotNull com.arte.ai.api.entry.ChatResultEvidenceService.Query candidate) {
    }

    @PostMapping("/result-evidence")
    public Mono<ResultContext<com.arte.ai.api.entry.ChatResultEvidenceService.Evidence>> resultEvidence(Authentication authentication,
            @Valid @RequestBody CandidateQuery request, Locale locale) {
        return contexts.read(authentication, request.scope(), READ, controlTimeout, false,
                        current -> results.find(request.candidate(), current))
                .map(value -> success(value, locale));
    }

    @PostMapping("/recent")
    public Mono<ResultContext<List<Status>>> recent(Authentication authentication, @Valid @RequestBody Query request, Locale locale) {
        return contexts.read(authentication, request.scope(), READ, controlTimeout, false,
                        current -> commands.recent(request.conversationId(), current))
                .map(value -> success(value, locale));
    }

    public record TurnQuery(@NotNull ConversationRequests.Scope scope, @NotNull String conversationId,
                            @NotNull String turnId) {
    }

    @PostMapping("/turn-articles")
    public Mono<ResultContext<ChatCommandService.TurnArticles>> turnArticles(Authentication authentication,
                                                                             @Valid @RequestBody TurnQuery request, Locale locale) {
        return contexts.read(authentication, request.scope(), READ, controlTimeout, false,
                        current -> commands.turnArticles(request.conversationId(), request.turnId(), current))
                .map(value -> success(value, locale));
    }

    @PostMapping("/continue")
    public Mono<ResultContext<Status>> resume(@Valid @RequestBody Query request, @RequestHeader("Idempotency-Key") String key,
                                              Authentication authentication, Locale locale) {
        var session = capture(authentication);
        var write = contexts.prepare(authentication, request.scope(), SEND, maximumTimeout, null, key,
                current -> commands.continueSend(request.conversationId(), key, session, current));
        return contexts.read(authentication, request.scope(), READ, controlTimeout, false, current -> commands.status(request.conversationId(), key, current))
                .filter(value -> value.state() != State.PENDING)
                .switchIfEmpty(write).retryWhen(mysqlDeadlock()).map(value -> success(value, locale));
    }

    @PostMapping("/reconcile")
    public Mono<ResultContext<Status>> reconcile(Authentication authentication, @Valid @RequestBody Query request, @RequestHeader("Idempotency-Key") String key, Locale locale) {
        return close(authentication, request, key, false, locale);
    }

    @PostMapping("/withdraw")
    public Mono<ResultContext<Status>> withdraw(Authentication authentication, @Valid @RequestBody Query request, @RequestHeader("Idempotency-Key") String key, Locale locale) {
        return close(authentication, request, key, true, locale);
    }

    private Mono<ResultContext<Status>> close(Authentication authentication, Query request, String key, boolean withdraw, Locale locale) {
        return contexts.prepare(authentication, request.scope(), READ, controlTimeout, null, key,
                        current -> commands.close(request.conversationId(), key, withdraw, current))
                .map(value -> success(value, locale)).defaultIfEmpty(success(null, locale));
    }

    private ToolManagementAccess.Session capture(Authentication authentication) {
        var access = toolAccess.getIfAvailable();
        return access == null ? null : access.capture(authentication);
    }

    private static Duration shorter(Duration first, Duration second) {
        return first.compareTo(second) <= 0 ? first : second;
    }

    private static Retry mysqlDeadlock() {
        // 只重试数据库已明确回滚的死锁。重读同一操作键后沿用原登记或已受理回执。
        return Retry.backoff(2, Duration.ofMillis(40)).maxBackoff(Duration.ofMillis(160))
                .filter(error -> org.springframework.core.NestedExceptionUtils.getMostSpecificCause(error) instanceof R2dbcException sql
                        && "40001".equals(sql.getSqlState()) && sql.getErrorCode() == 1213)
                .onRetryExhaustedThrow((spec, signal) -> signal.failure());
    }

    private static <T> ResultContext<T> success(T value, Locale locale) {
        return ResultContext.success(value, ResultCodeEnum.SUCCESS, locale);
    }
}
