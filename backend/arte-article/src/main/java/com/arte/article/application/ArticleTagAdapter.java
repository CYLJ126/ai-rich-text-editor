package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch.TagSelection;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleDocumentStore;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.tag.ResourceTags;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import com.arte.core.spi.tag.ResourceTagAdapter;

import java.time.Clock;
import java.util.List;
import java.util.Optional;

import static com.arte.article.contract.ArticleErrorCode.CAPABILITY_NOT_READY;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.WORKSPACE;

/**
 * 将公共标签绑定变更接入文章版本和检索投影，正文修订由写作服务维护。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
public final class ArticleTagAdapter implements ResourceTagAdapter {

    private final ArticleResourceAccess descriptors;
    private final ArticleDocumentStore articles;
    private final SynchronousTransactionRunner transactions;
    private final Clock clock;

    public ArticleTagAdapter(ArticleResourceAccess descriptors, ArticleDocumentStore articles,
                             SynchronousTransactionRunner transactions, Clock clock) {
        this.descriptors = descriptors;
        this.articles = articles;
        this.transactions = transactions;
        this.clock = clock;
    }

    public static void appendFilterIdentity(List<String> fields, TagSelection selection) {
        if (selection != null) fields.addAll(List.of("public-tag", selection.scope().tenantId(),
                selection.scope().workspaceId(), selection.tagId()));
    }

    static void requireFilter(ArticleDocumentStore articles, AuthorizationService authorization,
                              TrustedActor actor, TagSelection selection) {
        if (selection == null) return;
        if (!articles.publicTags()) throw new ArticleFailure(CAPABILITY_NOT_READY);
        var scope = selection.scope();
        authorization.require(actor, new AccessRequest(scope,
                new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId()), WORKSPACE_READ, "article-tag-filter"));
        if (!articles.tagExists(selection)) throw new ArticleFailure(NOT_FOUND);
    }

    @Override
    public ResourceType resourceType() {
        return ARTICLE;
    }

    @Override
    public Action readAction() {
        return ARTICLE_READ;
    }

    @Override
    public Action editAction() {
        return ARTICLE_EDIT;
    }

    @Override
    public Optional<ResourceDescriptor> describe(ResourceRef resource, boolean current) {
        return current ? descriptors.findCurrent(resource) : descriptors.find(resource);
    }

    @Override
    public long bindingsChanged(TrustedActor actor, ResourceTags.Target target, long expectedResourceVersion, String operationId) {
        transactions.requireWritable();
        var article = new Target(target.scope(), target.resource().resourceId());
        ArticleOrganizationCommands.expect(articles.advanceTagVersion(article, expectedResourceVersion));
        long next = Math.incrementExact(expectedResourceVersion);
        articles.refreshSearchMetadata(article, next, clock.instant());
        return next;
    }
}
