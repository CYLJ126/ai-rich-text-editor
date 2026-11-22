package com.arte.ainew.web.controller;

import com.arte.ainew.api.conversation.ConversationService;
import com.arte.ainew.application.entry.ChatCommandService;
import com.arte.ainew.pojo.conversation.Conversation;
import com.arte.ainew.pojo.conversation.ConversationExecutionState;
import com.arte.ainew.pojo.conversation.ConversationList;
import com.arte.ainew.pojo.conversation.ConversationPage;
import com.arte.ainew.web.ConversationHttpContext;
import com.arte.ainew.web.ConversationRequestDiagnostics;
import com.arte.ainew.web.request.ConversationRequests;
import com.arte.ainew.web.response.ConversationResponse;
import com.arte.ainew.web.response.ConversationTurnResponse;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.ResultContext;
import org.springframework.web.server.ServerWebExchange;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * 创建会话、会话列表、会话详情、历史轮次
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 21:38 ✾
 **/
@RestController
@RequestMapping("/ai-new/conversation")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public class NewAiConversationController {

    private final ConversationService conversationService;
    private final ConversationHttpContext conversationHttpContext;
    private final boolean publicChatCommands;

    public NewAiConversationController(ConversationService conversationService, ConversationHttpContext conversationHttpContext) {
        this(conversationService, conversationHttpContext, Optional.empty());
    }

    @Autowired
    public NewAiConversationController(ConversationService conversationService, ConversationHttpContext conversationHttpContext,
                                       Optional<ChatCommandService> chatCommands) {
        this.conversationService = conversationService;
        this.conversationHttpContext = conversationHttpContext;
        // 回退时仍有原发送可核对。新发送资格由命令服务独立判定。
        this.publicChatCommands = chatCommands.isPresent();
    }

    @PostMapping("/createDefaultConversation")
    public Mono<ResultContext<ConversationResponse>> createDefaultConversation(Authentication authentication, @Valid @RequestBody ConversationRequests.CreateDefault request,
                                                                               @RequestHeader("Idempotency-Key") String key, Locale locale) {
        return conversationHttpContext.create(authentication, request.scope(), key)
                .flatMap(context -> conversationService.createDefault(request.localDate(), context))
                .map(value -> ResultContext.success(response(value), ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getConversationMetadata")
    public Mono<ResultContext<ConversationList.Item>> getConversationMetadata(Authentication authentication, @Valid @RequestBody ConversationRequests.Find request, Locale locale) {
        return conversationHttpContext.read(authentication, request.scope(), context -> conversationService.metadata(request.conversationId(), context))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/listConversationsCursor")
    public Mono<ResultContext<ConversationList.Page>> listConversationsCursor(Authentication authentication, @Valid @RequestBody ConversationRequests.CursorQuery request, Locale locale) {
        return conversationHttpContext.read(authentication, request.scope(), context -> conversationService.listCursor(
                        new ConversationList.Query(request.pinned(), request.size(), request.cursor(), Boolean.TRUE.equals(request.includeTotal())), context))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/queryConversationWindow")
    public Mono<ResultContext<ConversationList.Window>> queryConversationWindow(Authentication authentication, @Valid @RequestBody ConversationRequests.WindowQuery request, Locale locale) {
        return conversationHttpContext.read(authentication, request.scope(), context -> conversationService.listWindow(
                        new ConversationList.WindowQuery(request.normalSize(), request.anchorConversationId()), context))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/renameConversation")
    public Mono<ResultContext<ConversationList.Receipt>> renameConversation(Authentication authentication, @Valid @RequestBody ConversationRequests.Rename request,
                                                                            @RequestHeader("Idempotency-Key") String key, Locale locale) {
        return conversationHttpContext.create(authentication, request.scope(), key).flatMap(context -> conversationService.changeMetadata(
                        new ConversationList.Command(request.conversationId(), request.expectedMetadataVersion(), request.title(), null, key), context))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/setConversationPinned")
    public Mono<ResultContext<ConversationList.Receipt>> setConversationPinned(Authentication authentication, @Valid @RequestBody ConversationRequests.SetPinned request,
                                                                               @RequestHeader("Idempotency-Key") String key, Locale locale) {
        return conversationHttpContext.create(authentication, request.scope(), key).flatMap(context -> conversationService.changeMetadata(
                        new ConversationList.Command(request.conversationId(), request.expectedMetadataVersion(), null, request.pinned(), key), context))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getMetadataCommandReceipt")
    public Mono<ResultContext<ConversationList.CommandResult>> getMetadataCommandReceipt(Authentication authentication, @Valid @RequestBody ConversationRequests.ReceiptQuery request, Locale locale) {
        return conversationHttpContext.read(authentication, request.scope(), context -> conversationService.metadataReceipt(request.commandId(), context))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/createConversation")
    public Mono<ResultContext<ConversationResponse>> createConversation(Authentication authentication, @Valid @RequestBody ConversationRequests.Create request,
                                                                        @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                                        Locale locale, ServerWebExchange http) {
        return ConversationRequestDiagnostics.capture(http, "createConversation", request.scope(), null, null, null,
                        () -> conversationHttpContext.create(authentication, request.scope(), idempotencyKey))
                .flatMap(context -> conversationService.create(request.title(), request.chatProfile(),
                        request.resources() == null ? List.of() : request.resources(), context))
                .map(conversation -> ResultContext.success(response(conversation), ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/listConversations")
    public Mono<PageView<ConversationResponse>> listConversations(Authentication authentication, @Valid @RequestBody ConversationRequests.ListQuery request, Locale locale, ServerWebExchange http) {
        ConversationRequestDiagnostics.prepare(http, "listConversations", request.getScope(), null, request.getPage(), null);
        return conversationHttpContext.read(authentication, request.getScope(), context ->
                        ConversationRequestDiagnostics.capture(http, "listConversations", request.getScope(), null, request.getPage(), null,
                                () -> Mono.just(context)).flatMap(current -> conversationService.list(request.getPage(), current)))
                .map(page -> pageView(page, this::response, locale));
    }

    @PostMapping("/getConversation")
    public Mono<ResultContext<ConversationResponse>> getConversation(Authentication authentication, @Valid @RequestBody ConversationRequests.Find request, Locale locale, ServerWebExchange http) {
        ConversationRequestDiagnostics.prepare(http, "getConversation", request.scope(), request.conversationId(), null, null);
        return conversationHttpContext.read(authentication, request.scope(), context ->
                        ConversationRequestDiagnostics.capture(http, "getConversation", request.scope(), request.conversationId(), null, null,
                                () -> Mono.just(context)).flatMap(current -> conversationService.find(request.conversationId(), current)))
                .map(conversation -> ResultContext.success(response(conversation), ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getConversationExecutionState")
    public Mono<ResultContext<ConversationExecutionState>> getConversationExecutionState(Authentication authentication,
            @Valid @RequestBody ConversationRequests.Find request, Locale locale) {
        return conversationHttpContext.read(authentication, request.scope(), context ->
                        conversationService.executionState(request.conversationId(), context))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/queryTurnsOfConversation")
    public Mono<PageView<ConversationTurnResponse>> queryTurnsOfConversation(Authentication authentication, @Valid @RequestBody ConversationRequests.TurnsQuery request, Locale locale, ServerWebExchange http) {
        ConversationRequestDiagnostics.prepare(http, "queryTurnsOfConversation", request.getScope(), request.getConversationId(), request.getPage(), request.getExpectedVersion());
        return conversationHttpContext.read(authentication, request.getScope(), context ->
                        ConversationRequestDiagnostics.capture(http, "queryTurnsOfConversation", request.getScope(), request.getConversationId(), request.getPage(), request.getExpectedVersion(),
                                () -> Mono.just(context)).flatMap(current -> conversationService.turns(request.getConversationId(), request.getExpectedVersion(), request.getPage(), current)))
                .map(page -> pageView(page, ConversationTurnResponse::from, locale));
    }

    private ConversationResponse response(Conversation conversation) {
        return ConversationResponse.from(conversation, publicChatCommands);
    }

    private static <T, R> PageView<R> pageView(ConversationPage<T> page, Function<T, R> mapping, Locale locale) {
        var response = new PageView<R>(locale);
        response.setCurrent(page.current());
        response.setSize(page.size());
        response.setTotal(page.total());
        response.setRecords(page.records().stream().map(mapping).toList());
        return response;
    }
}
