package com.arte.article.application;

import com.arte.article.application.access.ArticleResourceStates;
import com.arte.article.contract.ArticleOrganization.ShareMode;
import com.arte.article.contract.ArticleOrganization.ShareRule;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAttachmentStore;
import com.arte.article.infrastructure.ArticleDocumentStore;
import com.arte.article.infrastructure.ArticleOrganizationStore;
import com.arte.article.infrastructure.ArticleSharingStore;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.VerifiedScope;
import com.arte.core.spi.access.DomainAccessConditionProvider;
import com.arte.core.spi.access.ResourceDescriptorProvider;
import com.arte.core.spi.platform.SynchronousTransactionRunner;

import java.time.Clock;
import java.util.Optional;

import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 向平台权限服务提供文章、目录和集合的访问事实。
 */
public final class ArticleResourceAccess implements ResourceDescriptorProvider, DomainAccessConditionProvider {

    private final ArticleDocumentStore store;
    private final SynchronousTransactionRunner tx;
    private final ArticleOrganizationStore organization;
    private final ArticleSharingStore sharing;
    private final Clock clock;
    private final ArticleAttachmentStore attachments;

    public ArticleResourceAccess(ArticleDocumentStore store, SynchronousTransactionRunner tx) {
        this(store, tx, null, null, Clock.systemUTC());
    }

    public ArticleResourceAccess(ArticleDocumentStore store, SynchronousTransactionRunner tx,
                                 ArticleOrganizationStore organization, ArticleSharingStore sharing, Clock clock) {
        this(store, tx, organization, sharing, clock, null);
    }

    public ArticleResourceAccess(ArticleDocumentStore store, SynchronousTransactionRunner tx,
                                 ArticleOrganizationStore organization, ArticleSharingStore sharing, Clock clock,
                                 ArticleAttachmentStore attachments) {
        this.attachments = attachments;
        this.store = store;
        this.tx = tx;
        this.organization = organization;
        this.sharing = sharing;
        this.clock = clock;
    }

    @Override
    public boolean supports(ResourceType type) {
        return ARTICLE.equals(type) || ARTICLE_FOLDER.equals(type) || organization != null && COLLECTION.equals(type)
                || attachments != null && ARTICLE_ATTACHMENT.equals(type);
    }

    @Override
    public boolean supports(ResourceType type, Action action) {
        return supports(type);
    }

    @Override
    public Optional<ResourceDescriptor> find(ResourceRef resource) {
        return descriptor(resource, false);
    }

    @Override
    public Optional<ResourceDescriptor> findCurrent(ResourceRef resource) {
        tx.requireWritable();
        return descriptor(resource, true);
    }

    @Override
    public AccessReasonEnum evaluate(TrustedActor actor, AccessRequest request, ResourceDescriptor descriptor, VerifiedScope scope) {
        return evaluate(actor, request, descriptor, false);
    }

    @Override
    public AccessReasonEnum evaluateCurrent(TrustedActor actor, AccessRequest request, ResourceDescriptor descriptor, VerifiedScope scope) {
        tx.requireWritable();
        return evaluate(actor, request, descriptor, true);
    }

    private AccessReasonEnum evaluate(TrustedActor actor, AccessRequest request, ResourceDescriptor descriptor, boolean lock) {
        if (ARTICLE.equals(descriptor.resource().type())) {
            Optional<ArticleDocumentStore.Head> head = store.head(descriptor.resource().tenantId(), descriptor.resource().resourceId(), lock);
            if (head.isEmpty()) {
                return AccessReasonEnum.DOMAIN_DENIED;
            }
            if (!"UNRESTRICTED".equals(head.get().restriction())) {
                if (organization == null) {
                    return AccessReasonEnum.DOMAIN_DENIED;
                }
                Target target = new Target(head.get().view().scope(), descriptor.resource().resourceId());
                boolean listed = organization.restrictedSubject(target, actor.principal().subjectId(), lock);
                boolean allowed = switch (head.get().restriction()) {
                    case "ALLOW_LIST" -> listed;
                    case "DENY_LIST" -> !listed;
                    default -> false;
                };
                if (!allowed) {
                    return AccessReasonEnum.DOMAIN_DENIED;
                }
            }
        }
        return ArticleResourceStates.restrict(descriptor, request.action());
    }

    @Override
    public boolean allowsContainerGrant(AccessRequest request, ResourceGrant grant, VerifiedScope verified, boolean current) {
        if (sharing == null || !ARTICLE.equals(grant.resource().type())) {
            return false;
        }
        Scope scope = request.scope().requireWorkspace();
        Optional<ShareRule> found = sharing.rule(scope, grant.sourceOperationId(), current);
        if (found.isEmpty()) {
            return false;
        }
        ShareRule rule = found.get();
        String articleId = request.resource().resourceId();
        if (rule.mode() == ShareMode.REVOKED || rule.expiresAt() != null && !clock.instant().isBefore(rule.expiresAt())
                || ArticleSharingStore.excluded(rule, articleId, verified.principal().subjectId())) {
            return false;
        }
        return sharing.source(scope, rule.id(), grant.id(), current)
                .filter(source -> source.enabled() && source.articleId().equals(articleId))
                .map(source -> rule.mode() == ShareMode.FIXED || ArticleSharingStore.relation(organization,
                        rule.container(), articleId, current).filter(generation -> generation == source.generation()).isPresent())
                .orElse(false);
    }

    private Optional<ResourceDescriptor> descriptor(ResourceRef ref, boolean lock) {
        if (ARTICLE.equals(ref.type())) {
            return store.head(ref.tenantId(), ref.resourceId(), lock)
                    .map(head -> describe(ref, head.view().scope(), head.state(), head.view().articleVersion(), head.createdBy()));
        }
        if (ARTICLE_FOLDER.equals(ref.type())) {
            return store.folder(ref.tenantId(), ref.resourceId(), lock)
                    .map(folder -> describe(ref, folder.scope(), folder.state(), folder.version(), folder.createdBy()));
        }
        if (attachments != null && ARTICLE_ATTACHMENT.equals(ref.type())) {
            return attachments.get(ref.tenantId(), ref.resourceId(), lock)
                    .map(row -> describe(ref, row.view().scope(), row.view().state(), row.view().version(), row.owner()));
        }
        if (organization != null && COLLECTION.equals(ref.type())) {
            return organization.collection(ref.tenantId(), ref.resourceId(), lock)
                    .map(row -> describe(ref, row.view().scope(), row.state(), row.view().version(), row.creator()));
        }
        return Optional.empty();
    }

    private static ResourceDescriptor describe(ResourceRef ref, Scope scope, String state, long version, String creator) {
        return new ResourceDescriptor(ref, new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE,
                scope.tenantId(), scope.workspaceId()), state, version, creator);
    }
}
