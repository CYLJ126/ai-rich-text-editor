package com.arte.article.application;

import com.arte.article.contract.ArticleAi.CollectionInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.collection.ResourceCollectionService;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ResourceVersionRef;

import java.util.ArrayList;
import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.SOURCE_UNAVAILABLE;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EGRESS;
import static com.arte.core.constant.platform.PlatformActions.COLLECTION_AI_USE;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;

/**
 * 按固定的集合成员版本为 AI 问答选择资料。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:59 ✾
 */
final class ArticleCollectionQa {

    static final String PREFIX = "@collection:";
    private static final int LIMIT = 8;

    private ArticleCollectionQa() {
    }

    static List<ResourceVersionRef> select(TrustedActor actor, Scope scope, CollectionInput input,
                                           ArticleCollectionService collections, ArticleJdbcStore articles,
                                           AuthorizationService authorization) {
        ResourceRef ref = new ResourceRef(scope.tenantId(), COLLECTION, input.collectionId());
        authorization.require(actor, new AccessRequest(scope, ref, COLLECTION_AI_USE, "article-collection-qa"));
        ResourceCollectionService.MemberPage page = collections.listMembersInReadSnapshot(actor, scope, ref, new PageQuery(1, 100));
        if (page.membershipVersion() != input.membershipVersion()) {
            throw new ArticleFailure(VERSION_CONFLICT);
        }
        List<ResourceRef> members = page.members().records();
        if (members.isEmpty()) {
            throw new ArticleFailure(SOURCE_UNAVAILABLE);
        }
        List<AccessDecision> decisions = authorization.batchCheck(actor, members.stream()
                .map(member -> new AccessRequest(scope, member, ARTICLE_EGRESS, "article-collection-qa")).toList());
        List<ResourceVersionRef> selected = new ArrayList<>();
        String range = PREFIX + input.collectionId() + ":" + input.membershipVersion();
        for (int index = 0; index < members.size() && selected.size() < LIMIT; index++) {
            if (!decisions.get(index).allowed()) {
                continue;
            }
            ResourceRef member = members.get(index);
            Target target = new Target(scope, member.resourceId());
            articles.head(scope.tenantId(), member.resourceId(), false).filter(head -> scope.equals(head.view().scope()))
                    .flatMap(head -> articles.revision(target, head.view().revisionNo()))
                    .ifPresent(revision -> selected.add(new ResourceVersionRef(ARTICLE.value(), member.resourceId(),
                            Long.toString(revision.view().summary().revisionNo()), null, range, revision.digest())));
        }
        if (selected.isEmpty()) {
            throw new ArticleFailure(SOURCE_UNAVAILABLE);
        }
        return List.copyOf(selected);
    }

    static CollectionInput qualifier(String range) {
        if (range == null || !range.startsWith(PREFIX)) {
            return null;
        }
        String[] parts = range.substring(PREFIX.length()).split(":", -1);
        if (parts.length != 2) {
            throw new IllegalArgumentException("Invalid collection qualification");
        }
        long version = Long.parseLong(parts[1]);
        if (!parts[1].equals(Long.toString(version))) {
            throw new IllegalArgumentException("Invalid collection member version");
        }
        return new CollectionInput(parts[0], version);
    }
}
