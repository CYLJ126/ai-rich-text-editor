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
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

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

    /**
     * 在同一响应式事务复核来源并写入自动化私有草稿。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:26 ✾
     */
    public interface ReactiveWrite {
        Mono<CommandReceipt<DraftReceipt>> saveAutomationDraft(TrustedActor actor, Authentication authentication,
                                                               Target target, long baseVersion, String runId,
                                                               ResourceVersionRef source, Automation.Output output,
                                                               ExecutionContext context);
    }

    private final ArticleWritingService writing;
    private final ArticleAiContextAdapter sources;
    private final ArticleJdbcStore articles;
    private final WorkspaceWriteGuard guard;
    private final JdbcTransactionRunner transactions;
    private final ReactiveWrite reactiveWrite;

    public ArticleAutomationDrafts(ReactiveWrite reactiveWrite) {
        this(null, null, null, null, null, java.util.Objects.requireNonNull(reactiveWrite));
    }

    public ArticleAutomationDrafts(ArticleWritingService writing, ArticleAiContextAdapter sources, ArticleJdbcStore articles,
                                   WorkspaceWriteGuard guard, JdbcTransactionRunner transactions) {
        this(writing, sources, articles, guard, transactions, null);
    }

    public ArticleAutomationDrafts(ArticleWritingService writing, ArticleAiContextAdapter sources, ArticleJdbcStore articles,
                                   WorkspaceWriteGuard guard, JdbcTransactionRunner transactions, ReactiveWrite reactiveWrite) {
        this.writing = writing;
        this.sources = sources;
        this.articles = articles;
        this.guard = guard;
        this.transactions = transactions;
        this.reactiveWrite = reactiveWrite;
    }

    public Mono<CommandReceipt<DraftReceipt>> saveReactive(TrustedActor actor, Authentication authentication, Target target,
                                                           long baseVersion, Automation.Run run, Automation.Output output,
                                                           String confirmation, ExecutionContext context, Scheduler scheduler) {
        if (reactiveWrite == null) {
            return Mono.fromSupplier(() -> save(actor, target, baseVersion, run, output, confirmation, context)).subscribeOn(scheduler);
        }
        return Mono.defer(() -> {
            var source = requireOutput(target, run, output, confirmation);
            return reactiveWrite.saveAutomationDraft(actor, authentication, target, baseVersion, run.id(), source, output, context);
        });
    }

    public CommandReceipt<DraftReceipt> save(TrustedActor actor, Target target, long baseVersion, Automation.Run run,
                                             Automation.Output output, String confirmation, ExecutionContext context) {
        var source = requireOutput(target, run, output, confirmation);
        long revision = Long.parseLong(source.version());
        ResourceRef ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        List<AccessRequest> gates = List.of(new AccessRequest(target.scope(), ref, ARTICLE_READ, "article-automation"),
                new AccessRequest(target.scope(), ref, ARTICLE_EDIT, "article-automation"),
                new AccessRequest(target.scope(), ref, ARTICLE_EXPORT, "article-automation"));
        return transactions.required(() -> guard.inCurrentTransaction(actor, gates, () -> {
            sources.requireInCurrentTransaction(List.of(source), ResourceContextAdapter.Purpose.REPLAY, context);
            String canonical = articles.revision(target, revision).orElseThrow(() -> new ArticleFailure(NOT_FOUND))
                    .view().document().canonicalJson();
            return writing.createDraft(actor, draftCommand(run.id(), output, baseVersion), target, run.id(),
                    baseVersion, revision, draftDocument(canonical, run.id(), output));
        }));
    }

    private static ResourceVersionRef requireOutput(Target target, Automation.Run run, Automation.Output output, String confirmation) {
        var source = run.intent().target();
        if (!output.digest().equals(confirmation) || run.state() != Automation.State.COMPLETED
                || !ARTICLE.value().equals(source.resourceType()) || !source.resourceId().equals(target.articleId())) {
            throw new ArticleFailure(SOURCE_CHANGED);
        }
        if (run.intent().sources().stream().anyMatch(ref -> !ref.equals(source))
                || output.sources().stream().anyMatch(ref -> !ref.equals(source))) {
            throw new ArticleFailure(PROPAGATION_DENIED);
        }
        return source;
    }

    public static CommandMeta draftCommand(String runId, Automation.Output output, long baseVersion) {
        String key = ContentDigests.key("automation-private-draft", runId, output.digest(), Long.toString(baseVersion));
        return new CommandMeta(key, UUID.randomUUID().toString());
    }

    public static DocumentInput draftDocument(String canonical, String runId, Automation.Output output) {
        AtomicInteger index = new AtomicInteger();
        return ArticleAiDocument.appendWithNodeIds(canonical, output.text(),
                () -> ContentDigests.key("automation-node", runId, output.digest(), Integer.toString(index.incrementAndGet())));
    }
}
