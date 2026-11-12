package com.arte.article.application;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.pojo.automation.Automation;
import com.arte.ainew.spi.adapter.ResourceContextAdapter;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 用户确认后用现有私有分支命令保存自动化输出。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 18:20 ✾
 */
public final class ArticleAutomationDrafts {

    private final ArticleWritingService writing;
    private final ArticleAiContextAdapter sources;
    private final ArticleJdbcStore articles;
    private final WorkspaceWriteGuard guard;
    private final PublicTransactionRunner transactions;

    public ArticleAutomationDrafts(ArticleWritingService writing, ArticleAiContextAdapter sources, ArticleJdbcStore articles,
                                   WorkspaceWriteGuard guard, PublicTransactionRunner transactions) {
        this.writing = writing;
        this.sources = sources;
        this.articles = articles;
        this.guard = guard;
        this.transactions = transactions;
    }

    public CommandReceipt<DraftReceipt> save(TrustedActor actor, Target target, long baseVersion, Automation.Run run,
                                             Automation.Output output, String confirmation, ExecutionContext context) {
        if (!confirmation.equals(output.digest()) || run.state() != Automation.State.COMPLETED
                || !run.intent().target().resourceId().equals(target.articleId())) {
            throw new ArticleFailure(SOURCE_CHANGED);
        }
        if (run.intent().sources().stream().anyMatch(ref -> !ref.equals(run.intent().target()))
                || output.sources().stream().anyMatch(ref -> !ref.equals(run.intent().target()))) {
            throw new ArticleFailure(PROPAGATION_DENIED);
        }
        long revision = Long.parseLong(run.intent().target().version());
        ResourceRef ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        List<AccessRequest> gates = List.of(new AccessRequest(target.scope(), ref, ARTICLE_READ, "article-automation"),
                new AccessRequest(target.scope(), ref, ARTICLE_EDIT, "article-automation"),
                new AccessRequest(target.scope(), ref, ARTICLE_EXPORT, "article-automation"));
        return transactions.required(() -> guard.inCurrentTransaction(actor, gates, () -> {
            sources.requireInCurrentTransaction(List.of(run.intent().target()), ResourceContextAdapter.Purpose.REPLAY, context);
            String canonical = articles.revision(target, revision).orElseThrow(() -> new ArticleFailure(NOT_FOUND))
                    .view().document().canonicalJson();
            AtomicInteger index = new AtomicInteger();
            DocumentInput document = ArticleAiDocument.appendWithNodeIds(canonical, output.text(),
                    () -> ContentDigests.key("automation-node", run.id(), output.digest(), Integer.toString(index.incrementAndGet())));
            String key = ContentDigests.key("automation-private-draft", run.id(), output.digest(), Long.toString(baseVersion));
            return writing.createDraft(actor, new CommandMeta(key, UUID.randomUUID().toString()), target, run.id(),
                    baseVersion, revision, document);
        }));
    }
}
