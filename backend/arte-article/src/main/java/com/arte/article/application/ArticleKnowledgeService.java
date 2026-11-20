package com.arte.article.application;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.article.contract.*;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleContracts.Save;
import com.arte.article.contract.ArticleContracts.SaveReason;
import com.arte.article.contract.ArticleContracts.SyncDraft;
import com.arte.article.contract.ArticleEditPlan.Applied;
import com.arte.article.contract.ArticleEditPlan.Preview;
import com.arte.article.contract.ArticleOrganization.CollectionView;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 查询文章资料并预览和应用用户确认的正文修改。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:59 ✾
 */
public final class ArticleKnowledgeService {

    private final ArticleJdbcStore articles;
    private final ArticleAiContextAdapter sources;
    private final ArticleWritingService writing;
    private final ArticleDocumentCodec codec;
    private final AuthorizationService authorization;
    private final WorkspaceWriteGuard guard;
    private final JdbcTransactionRunner tx;
    private final DefaultCommandExecutor commands;
    private final ObjectProvider<ArticleSearchService> search;
    private final ObjectProvider<ArticleCollectionService> collections;

    public ArticleKnowledgeService(ArticleJdbcStore articles, ArticleAiContextAdapter sources, ArticleWritingService writing,
                                   ArticleDocumentCodec codec, AuthorizationService authorization, WorkspaceWriteGuard guard, JdbcTransactionRunner tx,
                                   DefaultCommandExecutor commands, ObjectProvider<ArticleSearchService> search,
                                   ObjectProvider<ArticleCollectionService> collections) {
        this.articles = articles;
        this.sources = sources;
        this.writing = writing;
        this.codec = codec;
        this.authorization = authorization;
        this.guard = guard;
        this.tx = tx;
        this.commands = commands;
        this.search = search;
        this.collections = collections;
    }

    /**
     * 文章资料查询命中的固定修订或段落。
     *
     * @param title     文章标题或目标副本标题
     * @param reference 本次引用的固定文章资料
     * @param excerpt   命中位置附近的正文片段
     */
    public record SearchHit(String title, ResourceVersionRef reference, String excerpt) {
    }

    /**
     * 本次资料查询的命中列表和扫描状态。
     *
     * @param items       本页或本次操作包含的条目
     * @param nextCursor  存在下一页时使用的游标
     * @param scanLimited 是否因候选扫描上限而未读取完整结果
     */
    public record SearchResults(List<SearchHit> items, String nextCursor, boolean scanLimited) {
    }

    public SearchResults search(TrustedActor actor, Scope scope, String keyword, String cursor, int limit) {
        if (limit < 1 || limit > 20) {
            throw new IllegalArgumentException("Search limit must be 1..20");
        }
        ArticleSearchService service = search.getIfAvailable();
        if (service == null) {
            throw new ArticleFailure(CAPABILITY_NOT_READY);
        }
        ArticleSearch.Results result = service.query(actor, new ArticleSearch.Query(List.of(scope), keyword, cursor, limit, ArticleSearch.Mode.SQL, null, null));
        return tx.readOnly(() -> {
            List<SearchHit> hits = new ArrayList<>();
            for (ArticleSearch.Match match : result.items()) {
                ArticleWriting.Summary article = match.article();
                Target target = new Target(scope, article.articleId());
                if (!authorization.check(actor, ArticleAiService.read(target)).allowed()) {
                    continue;
                }
                articles.revision(target, article.revisionNo()).ifPresent(revision -> hits.add(new SearchHit(
                        revision.view().summary().title(), new ResourceVersionRef(ARTICLE.value(), target.articleId(),
                        Long.toString(article.revisionNo()), null, null, revision.digest()), match.excerpt())));
            }
            return new SearchResults(List.copyOf(hits), result.nextCursor(), result.scanLimited());
        });
    }

    public PageResult<CollectionView> collections(
            TrustedActor actor, Scope scope, long page, int size) {
        if (size < 1 || size > 20) {
            throw new IllegalArgumentException("Collection page size must be 1..20");
        }
        ArticleCollectionService service = collections.getIfAvailable();
        if (service == null) {
            throw new ArticleFailure(CAPABILITY_NOT_READY);
        }
        return service.list(actor, scope, new PageQuery(page, size));
    }

    public ArticleAiContextAdapter.Excerpt source(TrustedActor actor, Scope scope, ResourceVersionRef reference) {
        return sources.preview(actor, scope, reference);
    }

    public Preview preview(TrustedActor actor, ArticleEditPlan plan) {
        return tx.readOnly(() -> {
            authorization.require(actor, ArticleAiService.read(plan.target()));
            return preview(actor, plan, false);
        });
    }

    public Preview preview(ExecutionContext context, ArticleEditPlan plan) {
        if (!ArticleAiContextAdapter.scope(context).equals(plan.target().scope())) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return preview(sources.actor(context), plan);
    }

    private Preview preview(TrustedActor actor, ArticleEditPlan plan, boolean current) {
        String base = ArticleAiService.base(articles, actor, plan.target(), plan.base(), current);
        return previewPlan(codec, plan, base);
    }

    /** 在已核验的固定正文上生成原编辑计划的预览摘要。 */
    public static Preview previewPlan(ArticleDocumentCodec codec, ArticleEditPlan plan, String base) {
        if (!ContentDigests.sha256(base).equals(plan.baseDigest())) {
            throw new ArticleFailure(STALE_ANCHOR);
        }
        String intent = CanonicalJson.digest(plan);
        ArticleDocumentCodec.Document validated = codec.validate(ArticleTreeEditor.apply(base, plan, intent));
        return new Preview(ContentDigests.key(intent, validated.digest()), validated.digest(),
                plan.operations().stream().map(ArticleEditPlan.Edit::nodeId).distinct().toList(),
                new DocumentInput(plan.schemaVersion(), validated.json()));
    }

    public CommandReceipt<Applied> apply(TrustedActor actor, ArticleEditPlan plan, String confirmed, CommandMeta meta) {
        if (confirmed == null || !confirmed.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Confirmation digest required");
        }
        Target target = plan.target();
        AccessRequest read = ArticleAiService.read(target);
        AccessRequest edit = new AccessRequest(target.scope(), read.resource(), ARTICLE_EDIT, "article-edit-plan");
        return tx.required(() -> guard.inCurrentTransaction(actor, List.of(read, edit), () ->
                commands.execute(actor, meta, new CommandScope(target.scope().tenantId(), target.scope().workspaceId()),
                        ArticleEditPlan.COMMAND, ArticleEditPlan.RECEIPT, Applied.class,
                        List.of(CanonicalJson.digest(plan), confirmed), () -> {
                        },
                        existing -> authorization.requireInCurrentTransaction(actor, read), operation -> {
                            Preview candidate = preview(actor, plan, true);
                            if (!candidate.confirmationDigest().equals(confirmed)) {
                                throw new ArticleFailure(SOURCE_CHANGED);
                            }
                            Applied value = save(actor, plan, candidate, new CommandMeta(
                                    ContentDigests.key("article-edit-plan-write", operation), meta.traceId()));
                            return new DefaultCommandExecutor.Result<>(value,
                                    value.draftRevision() == null ? value.articleVersion() : value.draftRevision());
                        })));
    }

    private Applied save(TrustedActor actor, ArticleEditPlan plan, Preview candidate, CommandMeta meta) {
        Target target = plan.target();
        ArticleAi.Base base = plan.base();
        if (base.draftId() != null) {
            ArticleWriting.DraftReceipt draft = writing.syncDraft(actor, new SyncDraft(meta, target.scope(), target.articleId(), base.draftId(), plan.editorInstance(),
                    base.draftRevision(), base.articleVersion(), base.revisionNo(), candidate.candidate())).value();
            return new Applied(target, draft.baseArticleVersion(), draft.baseRevision(), draft.draftId(), draft.draftRevision(), candidate.candidateDigest());
        }
        String title = articles.head(target.scope().tenantId(), target.articleId(), true)
                .filter(head -> head.view().scope().equals(target.scope())).orElseThrow(() -> new ArticleFailure(NOT_FOUND)).view().title();
        ArticleContracts.SaveReceipt saved = writing.save(actor, new Save(meta, target.scope(), target.articleId(), base.articleVersion(), SaveReason.MANUAL_SAVE,
                title, candidate.candidate())).value();
        return new Applied(target, saved.articleVersion(), saved.revisionNo(), null, null, saved.contentDigest());
    }
}
