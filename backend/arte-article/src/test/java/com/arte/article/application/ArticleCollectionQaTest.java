package com.arte.article.application;

import com.arte.article.contract.ArticleAi.CollectionInput;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.*;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.collection.ResourceCollectionService.MemberPage;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ResourceVersionRef;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ArticleCollectionQaTest {

    @Test
    void fixesMemberAndRevisionVersionsAndSkipsMembersDeniedEgress() {
        var actor = mock(TrustedActor.class);
        var scope = new Scope("tenant", "space");
        var collection = new ResourceRef("tenant", COLLECTION, "collection");
        var allowed = new ResourceRef("tenant", ARTICLE, "visible");
        var denied = new ResourceRef("tenant", ARTICLE, "restricted");
        var target = new Target(scope, "visible");
        var collections = mock(ArticleCollectionService.class);
        var articles = mock(ArticleJdbcStore.class);
        var authorization = mock(AuthorizationService.class);
        when(collections.listMembersInReadSnapshot(actor, scope, collection, new PageQuery(1, 100)))
                .thenReturn(new MemberPage(7, new PageResult<>(1, 100, 2, List.of(denied, allowed))));
        assertEquals(ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                ArticleCollectionQa.select(actor, scope, new CollectionInput("collection", 6), collections, articles, authorization)).code());
        verifyNoInteractions(articles);

        var egressAllowed = mock(AccessDecision.class);
        when(egressAllowed.allowed()).thenReturn(true);
        when(authorization.batchCheck(eq(actor), anyList())).thenReturn(List.of(mock(AccessDecision.class), egressAllowed));
        when(articles.head("tenant", "visible", false)).thenReturn(Optional.of(new ArticleJdbcStore.Head(
                new Summary(scope, "visible", "文章", "alice", "alice", 5, 3, null, null), "ACTIVE", "alice", "UNRESTRICTED")));
        String digest = "a".repeat(64);
        when(articles.revision(target, 3)).thenReturn(Optional.of(new ArticleJdbcStore.RevisionData(
                new Revision(new RevisionSummary(3, "文章", "SAVE", "alice", null, List.of()), new Metadata(null, null, null),
                        new DocumentInput("article-tiptap-v1", "{}")), digest, "正文")));
        assertEquals(List.of(new ResourceVersionRef("article", "visible", "3", null, "@collection:collection:7", digest)),
                ArticleCollectionQa.select(actor, scope, new CollectionInput("collection", 7), collections, articles, authorization));
    }
}
