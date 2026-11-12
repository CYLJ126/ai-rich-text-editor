package com.arte.article.transport;

import com.arte.article.application.ArticleGovernanceService;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleGovernance.*;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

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
    private final PublicTransactionRunner transactions;

    public ArticleGovernanceController(ArticleGovernanceService governance, ArticleActorResolver actors, PublicTransactionRunner transactions) {
        this.governance = governance;
        this.actors = actors;
        this.transactions = transactions;
    }

    @PostMapping("/templates/list")
    public ResultContext<?> templates(@RequestBody Scope scope) {
        return ResultContext.success(governance.templates(actors.currentActor(), scope));
    }

    @PostMapping("/templates/create")
    public ResultContext<?> createTemplate(@RequestBody CreateTemplate input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.registerTemplate(actor, input, meta(key)));
    }

    @PostMapping("/templates/disable")
    public ResultContext<?> disableTemplate(@RequestBody DisableTemplate input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.disableTemplate(actor, input, meta(key)));
    }

    @PostMapping("/templates/use")
    public ResultContext<?> useTemplate(@RequestBody UseTemplate input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.useTemplate(actor, input, meta(key)));
    }

    @PostMapping("/references/list")
    public ResultContext<?> references(@RequestBody Target target) {
        return ResultContext.success(governance.links(actors.currentActor(), target));
    }

    @PostMapping("/references/create")
    public ResultContext<?> reference(@RequestBody CreateLink input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.link(actor, input, meta(key)));
    }

    @PostMapping("/references/delete")
    public ResultContext<?> unlink(@RequestBody LinkId input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.unlink(actor, input.target(), input.id(), meta(key)));
    }

    @PostMapping("/reviews/list")
    public ResultContext<?> reviews(@RequestBody Target target) {
        return ResultContext.success(governance.reviews(actors.currentActor(), target));
    }

    @PostMapping("/reviews/reviewers")
    public ResultContext<?> reviewers(@RequestBody Reviewers input) {
        return ResultContext.success(governance.reviewers(actors.currentActor(), input.target(), input.page()));
    }

    @PostMapping("/reviews/create")
    public ResultContext<?> requestReview(@RequestBody RequestReview input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.requestReview(actor, input, meta(key)));
    }

    @PostMapping("/reviews/update")
    public ResultContext<?> updateReview(@RequestBody UpdateReview input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.updateReview(actor, input, meta(key)));
    }

    @PostMapping("/maintenance/get")
    public ResultContext<?> maintenance(@RequestBody Target target) {
        return ResultContext.success(governance.maintenance(actors.currentActor(), target));
    }

    @PostMapping("/maintenance/save")
    public ResultContext<?> maintain(@RequestBody ChangeMaintenance input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.maintain(actor, input, meta(key)));
    }

    @PostMapping("/inbox/list")
    public ResultContext<?> inbox(@RequestBody Scope scope) {
        return write(actor -> governance.inbox(actor, scope));
    }

    @PostMapping("/inbox/read")
    public ResultContext<?> readNotice(@RequestBody MarkRead input) {
        return write(actor -> {
            governance.readNotice(actor, input);
            return true;
        });
    }

    @PostMapping("/access/request")
    public ResultContext<?> requestAccess(@RequestBody AccessApplication input) {
        return write(actor -> {
            governance.requestAccess(actor, input);
            return true;
        });
    }

    @PostMapping("/writing/get")
    public ResultContext<?> settings(@RequestBody Scope scope) {
        return ResultContext.success(governance.settings(actors.currentActor(), scope));
    }

    @PostMapping("/writing/profile")
    public ResultContext<?> profile(@RequestBody ChangeProfile input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.saveProfile(actor, input, meta(key)));
    }

    @PostMapping("/writing/terms")
    public ResultContext<?> terms(@RequestBody ChangeTerms input, @RequestHeader("Idempotency-Key") String key) {
        return write(actor -> governance.saveTerms(actor, input, meta(key)));
    }

    private <T> ResultContext<T> write(Function<TrustedActor, T> operation) {
        return ResultContext.success(transactions.required(() -> operation.apply(actors.currentActorInTransaction())));
    }

    private static CommandMeta meta(String key) {
        return new CommandMeta(key, UUID.randomUUID().toString());
    }

    public record LinkId(Target target, String id) {
    }

    public record Reviewers(Target target, long page) {
    }
}
