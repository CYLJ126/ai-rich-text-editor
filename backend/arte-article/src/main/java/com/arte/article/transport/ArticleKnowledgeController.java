package com.arte.article.transport;

import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleKnowledgeService;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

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
    private final PublicTransactionRunner transactions;

    public ArticleKnowledgeController(ArticleKnowledgeService knowledge, ArticleActorResolver actors, PublicTransactionRunner transactions) {
        this.knowledge = knowledge;
        this.actors = actors;
        this.transactions = transactions;
    }

    @PostMapping("/source")
    public ResultContext<ArticleAiContextAdapter.Excerpt> source(@RequestBody Source query) {
        return ResultContext.success(knowledge.source(actors.currentActor(), query.scope(), query.reference()));
    }

    @PostMapping("/edit/preview")
    public ResultContext<ArticleEditPlan.Preview> preview(@RequestBody ArticleEditPlan plan) {
        return ResultContext.success(knowledge.preview(actors.currentActor(), plan));
    }

    @PostMapping("/edit/apply")
    public ResultContext<CommandReceipt<ArticleEditPlan.Applied>> apply(@RequestBody ConfirmedEdit input,
                                                                        @RequestHeader("Idempotency-Key") String key) {
        CommandMeta meta = new CommandMeta(key, UUID.randomUUID().toString());
        return ResultContext.success(transactions.required(() ->
                knowledge.apply(actors.currentActorInTransaction(), input.plan(), input.confirmationDigest(), meta)));
    }

    public record Source(Scope scope, ResourceVersionRef reference) {
    }

    public record ConfirmedEdit(ArticleEditPlan plan, String confirmationDigest) {
    }
}
