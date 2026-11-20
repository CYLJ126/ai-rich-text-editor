package com.arte.article.transport;

import com.arte.article.application.ArticleGovernanceService;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleGovernance.*;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleWritingSettingsCommands;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.UUID;
import java.util.function.Function;

/**
 * 知识治理入口，身份由当前可信会话提供。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 17:50 ✾
 */
@RestController
@RequestMapping(ArticleContracts.HTTP_PREFIX + "/governance")
@PreAuthorize("isAuthenticated()")
public class ArticleGovernanceController {

    private final ArticleGovernanceService governance;
    private final ArticleActorResolver actors;
    private final JdbcTransactionRunner transactions;
    private final ArticleWritingSettingsCommands settings;

    public ArticleGovernanceController(ArticleGovernanceService governance, ArticleActorResolver actors, JdbcTransactionRunner transactions,
                                       ArticleWritingSettingsCommands settings) {
        this.governance = governance;
        this.actors = actors;
        this.transactions = transactions;
        this.settings = settings;
    }

    /**
     * 列出当前空间可用的文章模板。
     */
    @PostMapping("/templates/list")
    public Mono<ResultContext<?>> templates(Authentication authentication, @RequestBody Scope scope) {
        return settings.templates(authentication, scope).map(ResultContext::success);
    }

    /**
     * 将固定文章修订登记为模板。
     */
    @PostMapping("/templates/create")
    public Mono<ResultContext<?>> createTemplate(Authentication authentication, @RequestBody CreateTemplate input,
                                                   @RequestHeader("Idempotency-Key") String key) {
        return settings.registerTemplate(authentication, meta(key), input).map(ResultContext::success);
    }

    /**
     * 停用指定版本的文章模板。
     */
    @PostMapping("/templates/disable")
    public Mono<ResultContext<?>> disableTemplate(Authentication authentication, @RequestBody DisableTemplate input,
                                                    @RequestHeader("Idempotency-Key") String key) {
        return settings.disableTemplate(authentication, meta(key), input).map(ResultContext::success);
    }

    /** 按固定模板修订创建私有文章。 */
    @PostMapping("/templates/use")
    public Mono<ResultContext<?>> useTemplate(Authentication authentication, @RequestBody UseTemplate input,
                                                @RequestHeader("Idempotency-Key") String key) {
        return settings.useTemplate(authentication, meta(key), input).map(ResultContext::success);
    }

    /** 查询文章的引用和可见反链。 */
    @PostMapping("/references/list")
    public Mono<ResultContext<Links>> references(Authentication authentication, @RequestBody Target target) {
        return settings.links(authentication, target).map(ResultContext::success);
    }

    /** 建立固定文章引用。 */
    @PostMapping("/references/create")
    public Mono<ResultContext<?>> reference(Authentication authentication, @RequestBody CreateLink input,
                                             @RequestHeader("Idempotency-Key") String key) {
        return settings.link(authentication, meta(key), input).map(ResultContext::success);
    }

    /** 移除指定的文章引用。 */
    @PostMapping("/references/delete")
    public Mono<ResultContext<?>> unlink(Authentication authentication, @RequestBody LinkId input,
                                          @RequestHeader("Idempotency-Key") String key) {
        return settings.unlink(authentication, meta(key), input.target(), input.id()).map(ResultContext::success);
    }

    /** 列出当前文章的审阅记录。 */
    @PostMapping("/reviews/list")
    public Mono<ResultContext<?>> reviews(Authentication authentication, @RequestBody Target target) {
        return settings.reviews(authentication, target).map(ResultContext::success);
    }

    /** 分页查找有资格的审阅人。 */
    @PostMapping("/reviews/reviewers")
    public Mono<ResultContext<?>> reviewers(Authentication authentication, @RequestBody Reviewers input) {
        return settings.reviewers(authentication, input.target(), input.page()).map(ResultContext::success);
    }

    /** 为固定文章修订发起审阅。 */
    @PostMapping("/reviews/create")
    public Mono<ResultContext<?>> requestReview(Authentication authentication, @RequestBody RequestReview input,
                                                  @RequestHeader("Idempotency-Key") String key) {
        return settings.requestReview(authentication, meta(key), input).map(ResultContext::success);
    }

    /** 提交审阅意见或变更审阅状态。 */
    @PostMapping("/reviews/update")
    public ResultContext<?> updateReview(@RequestBody UpdateReview input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.updateReview(actor, input, meta(key)));
    }

    /** 读取文章的维护计划。 */
    @PostMapping("/maintenance/get")
    public Mono<ResultContext<MaintenanceView>> maintenance(Authentication authentication, @RequestBody Target target) {
        return settings.maintenance(authentication, target).map(ResultContext::success).defaultIfEmpty(ResultContext.success(null));
    }

    /** 更新维护计划或确认验证修订。 */
    @PostMapping("/maintenance/save")
    public Mono<ResultContext<?>> maintain(Authentication authentication, @RequestBody ChangeMaintenance input,
                                            @RequestHeader("Idempotency-Key") String key) {
        return settings.maintain(authentication, meta(key), input).map(ResultContext::success);
    }

    /** 查询当前用户的站内通知。 */
    @PostMapping("/inbox/list")
    public Mono<ResultContext<?>> inbox(Authentication authentication, @RequestBody Scope scope) {
        return settings.inbox(authentication, scope).map(ResultContext::success);
    }

    /** 将指定通知标记为已读。 */
    @PostMapping("/inbox/read")
    public Mono<ResultContext<Boolean>> readNotice(Authentication authentication, @RequestBody MarkRead input) {
        return settings.markNoticeRead(authentication, input).thenReturn(ResultContext.success(true));
    }

    /** 提交对文章的访问申请。 */
    @PostMapping("/access/request")
    public Mono<ResultContext<Boolean>> requestAccess(Authentication authentication, @RequestBody AccessApplication input) {
        return settings.requestAccess(authentication, input).thenReturn(ResultContext.success(true));
    }

    /** 读取本人写作偏好和空间术语。 */
    @PostMapping("/writing/get")
    public Mono<ResultContext<?>> settings(Authentication authentication, @RequestBody Scope scope) {
        return settings.settings(authentication, scope).map(ResultContext::success);
    }

    /** 保存本人写作偏好。 */
    @PostMapping("/writing/profile")
    public Mono<ResultContext<?>> profile(Authentication authentication, @RequestBody ChangeProfile input, @RequestHeader("Idempotency-Key") String key) {
        return settings.saveProfile(authentication, input, meta(key)).map(ResultContext::success);
    }

    /** 更新空间术语及发布审阅规则。 */
    @PostMapping("/writing/terms")
    public Mono<ResultContext<?>> terms(Authentication authentication, @RequestBody ChangeTerms input, @RequestHeader("Idempotency-Key") String key) {
        return settings.saveTerms(authentication, input, meta(key)).map(ResultContext::success);
    }

    private <T> ResultContext<T> write(Function<TrustedActor, T> operation) {
        return ResultContext.success(transactions.required(() -> operation.apply(actors.currentActorInTransaction())));
    }

    private static CommandMeta meta(String key) {
        return new CommandMeta(key, UUID.randomUUID().toString());
    }

    /**
     * 定位一条待删除文章引用的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param id 当前记录的标识
     */
    public record LinkId(Target target, String id) {
    }

    /**
     * 查询文章审阅候选人的分页条件。
     *
     * @param target 本次操作的目标文章或资源
     * @param page 页码、页大小等分页条件
     */
    public record Reviewers(Target target, long page) {
    }
}
