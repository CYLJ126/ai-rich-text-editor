package com.arte.article.transport;

import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleKnowledgeService;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.ResourceVersionRef;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.UUID;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;

/**
 * 文章来源和显式确认的树修改入口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:59 ✾
 */
@RestController
@RequestMapping(HTTP_PREFIX + "/knowledge")
@PreAuthorize("isAuthenticated()")
public class ArticleKnowledgeController {

    private final ArticleKnowledgeService knowledge;
    private final ArticleActorResolver actors;
    private final ArticleRevisionCommands revisions;

    public ArticleKnowledgeController(ArticleKnowledgeService knowledge, ArticleActorResolver actors, ArticleRevisionCommands revisions) {
        this.knowledge = knowledge;
        this.actors = actors;
        this.revisions = revisions;
    }

    /**
     * 读取经授权的固定文章资料。
     */
    @PostMapping("/source")
    public ResultContext<ArticleAiContextAdapter.Excerpt> source(@RequestBody Source query) {
        return ResultContext.success(knowledge.source(actors.currentActor(), query.scope(), query.reference()));
    }

    /**
     * 预览编辑计划对正文的影响。
     */
    @PostMapping("/edit/preview")
    public Mono<ResultContext<ArticleEditPlan.Preview>> preview(Authentication authentication, @RequestBody ArticleEditPlan plan) {
        return revisions.previewEditPlan(authentication, plan).map(ResultContext::success);
    }

    /** 应用用户确认的正文修改。 */
    @PostMapping("/edit/apply")
    public Mono<ResultContext<CommandReceipt<ArticleEditPlan.Applied>>> apply(Authentication authentication,
            @RequestBody ConfirmedEdit input, @RequestHeader("Idempotency-Key") String key) {
        CommandMeta meta = new CommandMeta(key, UUID.randomUUID().toString());
        return revisions.applyEditPlan(authentication, meta, input.plan(), input.confirmationDigest()).map(ResultContext::success);
    }

    /**
     * 读取固定文章片段的请求。
     *
     * @param scope 所属租户和工作空间
     * @param reference 本次引用的固定文章资料
     */
    public record Source(Scope scope, ResourceVersionRef reference) {
    }

    /**
     * 提交用户已确认的编辑计划。
     *
     * @param plan 已固定的编辑、调用或维护计划
     * @param confirmationDigest 用户确认的预览内容摘要
     */
    public record ConfirmedEdit(ArticleEditPlan plan, String confirmationDigest) {
    }
}
