package com.arte.article.transport;

import com.arte.article.application.ArticleAiAdoptionService;
import com.arte.article.application.ArticleAiService;
import com.arte.article.contract.ArticleAi.*;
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
 * 文章 AI 场景入口
 * <p>
 * 执行详情、事件和停止复用 ainew 公开接口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
@RestController
@RequestMapping(HTTP_PREFIX + "/ai")
@PreAuthorize("isAuthenticated()")
public class ArticleAiController {

    private final ArticleAiService service;
    private final ArticleAiAdoptionService adoption;
    private final ArticleActorResolver actors;

    public ArticleAiController(ArticleAiService service, ArticleAiAdoptionService adoption, ArticleActorResolver actors) {
        this.service = service;
        this.adoption = adoption;
        this.actors = actors;
    }

    @PostMapping("/conversations/create")
    public Mono<ResultContext<ConversationLink>> create(Authentication auth, @RequestBody CreateConversation body,
                                                        @RequestHeader("Idempotency-Key") String key) {
        return service.createConversation(actors.currentActor(), auth, body, key).map(ResultContext::success);
    }

    @PostMapping("/conversations/list")
    public Mono<ResultContext<java.util.List<ConversationLink>>> list(Authentication auth, @RequestBody Target target) {
        return service.conversations(actors.currentActor(), auth, target).map(ResultContext::success);
    }

    @PostMapping("/conversations/origin")
    public Mono<ResultContext<Origin>> origin(Authentication auth, @RequestBody ConversationQuery body) {
        return service.origin(actors.currentActor(), auth, body.scope(), body.conversationId())
                .map(Origin::new).defaultIfEmpty(new Origin(null)).map(ResultContext::success);
    }

    @PostMapping("/submit")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<ResultContext<Operation>> submit(Authentication auth, @RequestBody Submit body,
                                                 @RequestHeader("Idempotency-Key") String key) {
        return service.submit(actors.currentActor(), auth, body, key).map(ResultContext::success);
    }

    @PostMapping("/operations")
    public Mono<ResultContext<java.util.List<Operation>>> operations(@RequestBody Target target) {
        return service.recent(actors.currentActor(), target).map(ResultContext::success);
    }

    @PostMapping("/receipt")
    public Mono<ResultContext<Operation>> receipt(Authentication auth, @RequestBody ReceiptQuery body) {
        return service.lookup(actors.currentActor(), auth, body.target(), body.key()).map(ResultContext::success);
    }

    @PostMapping("/resume")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<ResultContext<Operation>> resume(Authentication auth, @RequestBody ReceiptQuery body) {
        return service.resume(actors.currentActor(), auth, body.target(), body.key()).map(ResultContext::success);
    }

    @PostMapping("/repeat")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<ResultContext<Operation>> repeat(Authentication auth, @RequestBody ProposalQuery body,
                                                 @RequestHeader("Idempotency-Key") String key) {
        return service.repeat(actors.currentActor(), auth, body.target(), body.invocationId(), key).map(ResultContext::success);
    }

    @PostMapping("/proposal")
    public Mono<ResultContext<ArticleAiService.Proposal>> proposal(Authentication auth, @RequestBody ProposalQuery body) {
        return service.proposal(actors.currentActor(), auth, body.target(), body.invocationId()).map(ResultContext::success);
    }

    @PostMapping("/adopt")
    public Mono<ResultContext<com.arte.core.pojo.platform.CommandReceipt<Adopted>>> adopt(Authentication auth, @RequestBody Apply body,
                                                                                          @RequestHeader("Idempotency-Key") String key) {
        return adoption.adopt(actors.currentActor(), auth, body, new CommandMeta(key, java.util.UUID.randomUUID().toString())).map(ResultContext::success);
    }

    @PostMapping("/adoptionReceipt")
    public Mono<ResultContext<com.arte.core.pojo.platform.CommandReceipt<Adopted>>> adoptionReceipt(@RequestBody ReceiptQuery body) {
        return adoption.receipt(actors.currentActor(), body.target(), body.key()).map(ResultContext::success);
    }

    @PostMapping("/sections/get")
    public Mono<ResultContext<SectionView>> section(@RequestBody SectionQuery body) {
        return adoption.section(actors.currentActor(), body.target(), body.base(), body.headingId())
                .map(value -> ResultContext.success(new SectionView(value.orElse(null))));
    }

    @PostMapping("/sections/save")
    public Mono<ResultContext<com.arte.core.pojo.platform.CommandReceipt<SectionSummary>>> saveSection(@RequestBody SaveSection body,
                                                                                                       @RequestHeader("Idempotency-Key") String key) {
        return adoption.saveSection(actors.currentActor(), body, new CommandMeta(key, java.util.UUID.randomUUID().toString())).map(ResultContext::success);
    }

    public record SectionQuery(Target target, Base base, String headingId) {
    }

    public record SectionView(SectionSummary section) {
    }

    public record ConversationQuery(Scope scope, String conversationId) {
    }

    public record Origin(ConversationLink link) {
    }

    public record ReceiptQuery(Target target, String key) {
    }

    public record ProposalQuery(Target target, String invocationId) {
    }
}
