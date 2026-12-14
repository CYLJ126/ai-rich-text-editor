package com.arte.article.transport;

import com.arte.ai.application.entry.ChatCommandService;
import com.arte.ai.pojo.conversation.ConversationList;
import com.arte.ai.spi.auth.ToolManagementAccess;
import com.arte.article.application.ArticleAiAdoptionService;
import com.arte.article.application.ArticleAiService;
import com.arte.article.contract.ArticleAi.*;
import com.arte.article.contract.ArticleChatDirectory;
import com.arte.article.contract.ArticleChatProposal;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;

/**
 * 提供文章 AI 会话、调用、提案和采纳接口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
@RestController
@RequestMapping(HTTP_PREFIX + "/ai")
public class ArticleAiController {

    private final ArticleAiService service;
    private final ArticleAiAdoptionService adoption;
    private final ArticleActorResolver actors;
    private final ChatCommandService publicChat;
    private final ToolManagementAccess tools;
    private final com.arte.article.spi.ArticleAiImageTransfer images;

    public ArticleAiController(ArticleAiService service, ArticleAiAdoptionService adoption, ArticleActorResolver actors,
                               ChatCommandService publicChat, ToolManagementAccess tools, com.arte.article.spi.ArticleAiImageTransfer images) {
        this.service = service;
        this.adoption = adoption;
        this.actors = actors;
        this.publicChat = publicChat;
        this.tools = tools;
        this.images = images;
    }

    public boolean sharedChatAvailable() {
        return publicChat.sendsEnabled();
    }

    /** 按文章和当前主体打开固定生图会话，首次打开只登记会话。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/images/session")
    public Mono<ResultContext<ConversationLink>> imageSession(Authentication auth, @RequestBody Target target) {
        return actors.resolve(auth).flatMap(actor -> service.openImageSession(actor, auth, target, publicChat))
                .map(ResultContext::success);
    }

    /** 保存可被当前文章引用的附件，正文只通过独立的编辑保存命令变更。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/images/attachment")
    public Mono<ResultContext<com.arte.article.contract.ArticleCollaboration.Attachment>> imageAttachment(
            Authentication auth, @RequestBody ImageAttachment body) {
        if (images == null) {
            return Mono.error(new com.arte.article.contract.ArticleFailure(com.arte.article.contract.ArticleErrorCode.CAPABILITY_NOT_READY));
        }
        return actors.resolve(auth).flatMap(actor ->
                        images.transfer(auth, actor, body.target(), body.conversationId(), body.invocationId()))
                .map(ResultContext::success);
    }

    /**
     * 由服务端按文章、生图会话和执行标识解析固定图片结果。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 16:30 ✾
     */
    public record ImageAttachment(Target target, String conversationId, String invocationId) {
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/conversations/public-create")
    public Mono<ResultContext<ConversationLink>> createPublic(Authentication auth, @RequestBody ArticleChatDirectory.Create body,
                                                              @RequestHeader("Idempotency-Key") String key) {
        return actors.resolve(auth)
                .flatMap(actor -> service.createPublicConversation(actor, auth, body, key, publicChat,
                        tools == null ? null : tools.capture(auth)))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/conversations/window")
    public Mono<ResultContext<ConversationList.Window>> window(Authentication auth, @RequestBody ArticleChatDirectory.Window body) {
        return actors.resolve(auth)
                .flatMap(actor -> service.publicWindow(actor, auth, body))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/conversations/page")
    public Mono<ResultContext<ConversationList.Page>> page(Authentication auth, @RequestBody ArticleChatDirectory.Page body) {
        return actors.resolve(auth)
                .flatMap(actor -> service.publicPage(actor, auth, body))
                .map(ResultContext::success);
    }

    /**
     * 在文章中创建 AI 会话。
     */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/conversations/create")
    public Mono<ResultContext<ConversationLink>> create(Authentication auth, @RequestBody CreateConversation body,
                                                        @RequestHeader("Idempotency-Key") String key) {
        return actors.resolve(auth)
                .flatMap(actor -> service.createConversation(actor, auth, body, key))
                .map(ResultContext::success);
    }

    /**
     * 列出与当前文章关联的会话。
     */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/conversations/list")
    public Mono<ResultContext<java.util.List<ConversationLink>>> list(Authentication auth, @RequestBody Target target) {
        return actors.resolve(auth)
                .flatMap(actor -> service.conversations(actor, auth, target))
                .map(ResultContext::success);
    }

    /** 查找 AI 会话关联的文章。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/conversations/origin")
    public Mono<ResultContext<Origin>> origin(Authentication auth, @RequestBody ConversationQuery body) {
        return actors.resolve(auth)
                .flatMap(actor -> service.origin(actor, auth, body.scope(), body.conversationId()))
                .map(Origin::new).defaultIfEmpty(new Origin(null)).map(ResultContext::success);
    }

    /** 提交文章 AI 调用并返回受理状态。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/tasks")
    public Mono<ResultContext<java.util.List<TaskAvailability>>> tasks(Authentication auth, @RequestBody Target target) {
        return actors.resolve(auth)
                .flatMap(actor -> service.tasks(actor, auth, target))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/templateTrialSource")
    public Mono<ResultContext<ArticleAiService.TrialSourceView>> templateSource(
            Authentication auth, @RequestBody ArticleAiService.TemplateSourceRequest body,
            org.springframework.http.server.reactive.ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        return actors.resolve(auth)
                .flatMap(actor -> service.templateTrialSource(actor, auth, body))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/prepareTemplateTrial")
    public Mono<ResultContext<com.arte.ai.api.entry.ActionTemplateTrial.Comparison>> prepareTemplateTrial(
            Authentication auth, @RequestBody ArticleAiService.PrepareTemplateTrial body,
            org.springframework.http.server.reactive.ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        return actors.resolve(auth)
                .flatMap(actor -> service.prepareTemplateTrial(actor, auth, body))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/prepare")
    public Mono<ResultContext<TaskPreview>> prepare(Authentication auth, @RequestBody Submit body) {
        return actors.resolve(auth)
                .flatMap(actor -> service.prepareTask(actor, auth, body))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/submit")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<ResultContext<Operation>> submit(Authentication auth, @RequestBody Submit body,
                                                 @RequestHeader("Idempotency-Key") String key) {
        return actors.resolve(auth)
                .flatMap(actor -> service.submit(actor, auth, body, key))
                .map(ResultContext::success);
    }

    /** 列出文章最近的 AI 操作。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/operations")
    public Mono<ResultContext<java.util.List<Operation>>> operations(Authentication auth, @RequestBody Target target) {
        return actors.resolve(auth)
                .flatMap(actor -> service.recent(actor, target))
                .map(ResultContext::success);
    }

    /** 按原操作键查询调用回执。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/receipt")
    public Mono<ResultContext<Operation>> receipt(Authentication auth, @RequestBody ReceiptQuery body) {
        return actors.resolve(auth)
                .flatMap(actor -> service.lookup(actor, auth, body.target(), body.key()))
                .map(ResultContext::success);
    }

    /** 恢复原操作并核对当前执行状态。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/resume")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<ResultContext<Operation>> resume(Authentication auth, @RequestBody ReceiptQuery body) {
        return actors.resolve(auth)
                .flatMap(actor -> service.resume(actor, auth, body.target(), body.key()))
                .map(ResultContext::success);
    }

    /** 基于一次已有调用发起新的生成。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/repeatPrepare")
    public Mono<ResultContext<TaskPreview>> prepareRepeat(Authentication auth, @RequestBody ProposalQuery body) {
        return actors.resolve(auth)
                .flatMap(actor -> service.prepareRepeat(actor, auth, body.target(), body.invocationId()))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/repeat")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<ResultContext<Operation>> repeat(Authentication auth, @RequestBody ProposalQuery body,
                                                 @RequestHeader("Idempotency-Key") String key) {
        return actors.resolve(auth)
                .flatMap(actor -> service.repeat(actor, auth, body.target(), body.invocationId(), key))
                .map(ResultContext::success);
    }

    /** 读取可预览的 AI 提案。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/proposal")
    public Mono<ResultContext<ArticleAiService.Proposal>> proposal(Authentication auth, @RequestBody ProposalQuery body) {
        return actors.resolve(auth)
                .flatMap(actor -> service.proposal(actor, auth, body.target(), body.invocationId()))
                .map(ResultContext::success);
    }

    /** 提交用户确认的提案和保存位置。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/adopt")
    public Mono<ResultContext<com.arte.core.pojo.platform.CommandReceipt<Adopted>>> adopt(Authentication auth, @RequestBody Apply body,
                                                                                          @RequestHeader("Idempotency-Key") String key) {
        return actors.resolve(auth)
                .flatMap(actor -> adoption.adopt(actor, auth, body,
                        new CommandMeta(key, java.util.UUID.randomUUID().toString())))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/undoContinuation")
    public Mono<ResultContext<com.arte.core.pojo.platform.CommandReceipt<Adopted>>> undo(Authentication auth, @RequestBody Undo body) {
        return actors.resolve(auth)
                .flatMap(actor -> adoption.undo(actor, auth, body))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/chat-proposal/availability")
    public Mono<ResultContext<ArticleChatProposal.Availability>> chatAvailability(Authentication auth, @RequestBody ArticleChatProposal.Locate body) {
        return actors.resolve(auth)
                .flatMap(actor -> adoption.chatAvailability(actor, auth, body))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/chat-proposal/prepare")
    public Mono<ResultContext<ArticleChatProposal.Preview>> prepareChat(Authentication auth, @RequestBody ArticleChatProposal.Prepare body) {
        return actors.resolve(auth)
                .flatMap(actor -> adoption.prepareChat(actor, auth, body))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/chat-proposal/adopt")
    public Mono<ResultContext<com.arte.core.pojo.platform.CommandReceipt<Adopted>>> adoptChat(Authentication auth,
                                                                                              @RequestBody ArticleChatProposal.Confirm body, @RequestHeader("Idempotency-Key") String key) {
        return actors.resolve(auth)
                .flatMap(actor -> adoption.adoptChat(actor, auth, body,
                        new CommandMeta(key, java.util.UUID.randomUUID().toString()), publicChat))
                .map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/chat-proposal/copied-history")
    public Mono<ResultContext<ArticleChatProposal.HistoryPage>> copiedChatHistory(Authentication auth, @RequestBody ArticleChatProposal.HistoryQuery body) {
        return actors.resolve(auth).flatMap(actor -> adoption.copiedHistory(actor, auth, body)).map(ResultContext::success);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/chat-proposal/receipt")
    public Mono<ResultContext<com.arte.core.pojo.platform.CommandReceipt<Adopted>>> chatReceipt(Authentication auth, @RequestBody ReceiptQuery body) {
        return actors.resolve(auth)
                .flatMap(actor -> adoption.chatReceipt(actor, body.target(), body.key()))
                .map(ResultContext::success);
    }

    /** 核对原采纳操作的回执。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/adoptionReceipt")
    public Mono<ResultContext<com.arte.core.pojo.platform.CommandReceipt<Adopted>>> adoptionReceipt(Authentication auth, @RequestBody ReceiptQuery body) {
        return actors.resolve(auth)
                .flatMap(actor -> adoption.receipt(actor, body.target(), body.key()))
                .map(ResultContext::success);
    }

    /** 读取指定章节已保存的摘要。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sections/get")
    public Mono<ResultContext<SectionView>> section(Authentication auth, @RequestBody SectionQuery body) {
        return actors.resolve(auth)
                .flatMap(actor -> adoption.section(actor, body.target(), body.base(), body.headingId()))
                .map(value -> ResultContext.success(new SectionView(value.orElse(null))));
    }

    /** 保存基于固定正文版本的章节摘要。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sections/save")
    public Mono<ResultContext<com.arte.core.pojo.platform.CommandReceipt<SectionSummary>>> saveSection(Authentication auth, @RequestBody SaveSection body,
                                                                                                       @RequestHeader("Idempotency-Key") String key) {
        return actors.resolve(auth)
                .flatMap(actor -> adoption.saveSection(actor, body,
                        new CommandMeta(key, java.util.UUID.randomUUID().toString())))
                .map(ResultContext::success);
    }

    /**
     * 读取固定章节摘要的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param base 发起操作时固定的修订或草稿基准
     * @param headingId 章节标题节点标识
     */
    public record SectionQuery(Target target, Base base, String headingId) {
    }

    /**
     * 当前可见的章节摘要。
     *
     * @param section 当前读取或保存的文章章节摘要
     */
    public record SectionView(SectionSummary section) {
    }

    /**
     * 按空间和会话查找文章来源的请求。
     *
     * @param scope 所属租户和工作空间
     * @param conversationId AI 会话标识
     */
    public record ConversationQuery(Scope scope, String conversationId) {
    }

    /**
     * AI 会话对应的文章来源。
     *
     * @param link 当前空间允许的分享链接约束
     */
    public record Origin(ConversationLink link) {
    }

    /**
     * 按原操作键查找文章 AI 回执的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param key 定位记录或恢复原操作所用的键
     */
    public record ReceiptQuery(Target target, String key) {
    }

    /**
     * 按调用标识查看 AI 提案的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param invocationId AI 调用标识
     */
    public record ProposalQuery(Target target, String invocationId) {
    }
}
