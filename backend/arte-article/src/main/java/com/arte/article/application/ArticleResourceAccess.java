package com.arte.article.application;

import com.arte.article.application.access.ArticleResourceStates;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.VerifiedScope;
import com.arte.core.spi.access.DomainAccessConditionProvider;
import com.arte.core.spi.access.ResourceDescriptorProvider;
import com.arte.core.spi.platform.PublicTransactionRunner;

import java.util.Optional;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER;

public final class ArticleResourceAccess implements ResourceDescriptorProvider, DomainAccessConditionProvider {

    private final ArticleJdbcStore store;
    private final PublicTransactionRunner tx;

    public ArticleResourceAccess(ArticleJdbcStore store, PublicTransactionRunner tx) {
        this.store = store;
        this.tx = tx;
    }

    @Override
    public boolean supports(ResourceType type) {
        return ARTICLE.equals(type) || ARTICLE_FOLDER.equals(type);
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
        return evaluate(request, descriptor, false);
    }

    @Override
    public AccessReasonEnum evaluateCurrent(TrustedActor actor, AccessRequest request, ResourceDescriptor descriptor, VerifiedScope scope) {
        tx.requireWritable();
        return evaluate(request, descriptor, true);
    }

    private AccessReasonEnum evaluate(AccessRequest request, ResourceDescriptor descriptor, boolean lock) {
        if (ARTICLE.equals(descriptor.resource().type())) {
            // AC2 owns the allow/deny lists. An installed restrictive mode is never treated as unrestricted.
            var head = store.head(descriptor.resource().tenantId(), descriptor.resource().resourceId(), lock);
            if (head.isEmpty() || !"UNRESTRICTED".equals(head.get().restriction()))
                return AccessReasonEnum.DOMAIN_DENIED;
        }
        return ArticleResourceStates.restrict(descriptor, request.action());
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
        return Optional.empty();
    }

    private static ResourceDescriptor describe(ResourceRef ref, Scope scope, String state, long version, String creator) {
        return new ResourceDescriptor(ref, new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE,
                scope.tenantId(), scope.workspaceId()), state, version, creator);
    }
}
