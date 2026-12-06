package com.arte.article.application;

import com.arte.article.application.ArticleReadData.RevisionData;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch;
import com.arte.article.contract.ArticleSearch.Filters;
import com.arte.article.contract.ArticleSearch.Mode;
import com.arte.article.contract.ArticleSearch.Query;
import com.arte.article.contract.ArticleWriting.*;
import com.arte.article.infrastructure.ArticleDocumentStore;
import com.arte.article.infrastructure.ArticleDocumentStore.Head;
import com.arte.article.infrastructure.ArticleSemanticStore;
import com.arte.article.infrastructure.ArticleSemanticStore.Applied;
import com.arte.article.spi.ArticleEmbeddingPort;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.article.spi.ArticleSemanticIndex.Hit;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.platform.AuthorizationVersions;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleOrganization.FeedView.ALL;
import static com.arte.core.enums.platform.PrincipalKindEnum.USER;
import static com.arte.core.enums.platform.PrincipalStatusEnum.ACTIVE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ArticleSemanticSearchTest {

    private static final Scope SCOPE = new Scope("tenant", "space");
    private static final Instant NOW = Instant.parse("2026-11-13T00:00:00Z");
    private static final TrustedActor ACTOR = new TrustedActor(new Principal("reader", USER, ACTIVE), NOW);
    private static final String KEYWORD = "怎么收回别人看文档的权限";
    private static final String DOCUMENT = """
            {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"paragraph"},
            "content":[{"type":"text","text":"撤销文章共享"}]}]}
            """;

    @Test
    void modelSourceUsesTheRankedChunkInItsOriginalWorkspaceAndRevision() {
        var summary = head("ranked-article").view();
        var target = new Target(SCOPE, summary.articleId());
        String digest = ContentDigests.sha256(DOCUMENT);
        var document = new ArticleDocumentCodec.Document(DOCUMENT, digest, "撤销文章共享");
        var chunk = new TiptapJsonParser().parse(target, document).getFirst();
        var match = new ArticleSearch.Match(summary, "search preview", "paragraph",
                new ArticleSearch.RankedPassage(chunk.id(), 2, chunk.text().length()));

        var source = ArticleAiContextAdapter.searchPassage(match, DOCUMENT, digest);
        assertEquals(SCOPE, ArticleAiContextAdapter.searchScope(source));
        assertEquals("2", source.version());
        assertEquals("文章共享", ArticleAiContextAdapter.fixedText(source, DOCUMENT));
        var expanded = ArticleAiContextAdapter.pinSearchPassage(match, DOCUMENT, digest, true);
        assertEquals("文章共享", expanded.evidence());
        assertEquals("撤销文章共享", expanded.input());
        assertEquals(expanded.input(), ArticleAiContextAdapter.fixedText(expanded.reference(), DOCUMENT));
        assertThrows(AccessDeniedException.class, () -> ArticleAiContextAdapter.fixedText(expanded.reference(), DOCUMENT + " "));
        assertThrows(AccessDeniedException.class, () -> ArticleAiContextAdapter.fixedText(source, DOCUMENT + " "));
        var otherScope = new ResourceVersionRef(source.resourceType(), source.resourceId(), source.version(), null,
                source.rangeRef().replace(":space:", ":other-space:"), digest);
        assertThrows(AccessDeniedException.class, () -> ArticleAiContextAdapter.fixedText(otherScope, DOCUMENT));
    }

    @Test
    void passageFusionKeepsSeparateChunksAndOffsetsFromTheSameRevision() {
        var article = new Target(SCOPE, "article");
        var intro = new Hit(article, 4, 2, 2, "intro", 0, 10, 12);
        var evidence = new Hit(article, 4, 2, 2, "body", 0, 10, 9);
        var later = new Hit(article, 4, 2, 2, "body", 10, 20, .9);
        var evidenceVector = new Hit(article, 4, 2, 2, "body", 0, 10, .8);

        assertEquals(List.of(intro, evidence, later), ArticleSemanticSearchService.rankPassages(
                List.of(intro, evidence, evidence), List.of(later, evidenceVector)));
    }

    @Test
    void weakAgreementCannotDisplaceStrongSingleBranchEvidence() {
        var article = new Target(SCOPE, "article");
        var lexicalFirst = new Hit(article, 4, 2, 2, "lexical-first", 0, 10, 12);
        var lexicalSecond = new Hit(article, 4, 2, 2, "lexical-second", 0, 10, 10);
        var lexicalThird = new Hit(article, 4, 2, 2, "lexical-third", 0, 10, 9);
        var shared = new Hit(article, 4, 2, 2, "shared", 0, 10, 8);
        var semanticFirst = new Hit(article, 4, 2, 2, "semantic-first", 0, 10, .9);
        var semanticSecond = new Hit(article, 4, 2, 2, "semantic-second", 0, 10, .8);
        var semanticThird = new Hit(article, 4, 2, 2, "semantic-third", 0, 10, .7);
        var sharedVector = new Hit(article, 4, 2, 2, "shared", 0, 10, .6);

        var ranked = ArticleSemanticSearchService.rankPassages(List.of(lexicalFirst, lexicalSecond, lexicalThird, shared),
                List.of(semanticFirst, semanticSecond, semanticThird, sharedVector));
        assertTrue(ranked.indexOf(semanticFirst) < ranked.indexOf(shared));
    }

    @Test
    void passageFusionPromotesFullerEvidenceFromTheLexicallyRelevantArticleVersion() {
        var article = new Target(SCOPE, "article");
        var other = new Target(SCOPE, "other");
        var title = new Hit(article, 4, 2, 2, "title", 0, 10, 12);
        var evidence = new Hit(article, 4, 2, 2, "evidence", 0, 160, .8);
        var semanticDecoy = new Hit(other, 4, 2, 2, "decoy", 0, 160, .9);
        var oldVersion = new Hit(article, 3, 2, 1, "old", 0, 160, .85);

        assertEquals(List.of(evidence, title, semanticDecoy, oldVersion),
                ArticleSemanticSearchService.rankPassages(List.of(title), List.of(semanticDecoy, oldVersion, evidence)));
    }

    @Test
    void articleBonusCannotCrowdOutAnIndependentlyCompetitiveVectorPassage() {
        var dominant = new Target(SCOPE, "article");
        var independent = new Target(SCOPE, "independent");
        var lexical = List.of(new Hit(dominant, 4, 2, 2, "one", 0, 160, 12),
                new Hit(dominant, 4, 2, 2, "two", 0, 160, 11),
                new Hit(dominant, 4, 2, 2, "three", 0, 160, 10),
                new Hit(dominant, 4, 2, 2, "four", 0, 160, 9),
                new Hit(dominant, 4, 2, 2, "five", 0, 160, 8));
        var evidence = new Hit(independent, 4, 2, 2, "evidence", 0, 160, .8);
        var weaker = new Hit(independent, 4, 2, 2, "weaker", 0, 160, .7);

        var ranked = ArticleSemanticSearchService.rankPassages(lexical, List.of(lexical.getFirst(), evidence, weaker));

        assertEquals(lexical.subList(0, 4), ranked.subList(0, 4));
        assertEquals(evidence, ranked.get(4));
        assertEquals(lexical.getLast(), ranked.get(5));
        assertEquals(weaker, ranked.getLast());
    }

    @Test
    void shortPassageCanUseAdjacentTextWithinItsOwnSection() {
        String canonical = """
                {"type":"doc","content":[
                {"type":"heading","attrs":{"nodeId":"first","level":1},"content":[{"type":"text","text":"复核规则"}]},
                {"type":"paragraph","attrs":{"nodeId":"applicability"},"content":[{"type":"text","text":"只适用协作环境。"}]},
                {"type":"horizontalRule","attrs":{"nodeId":"divider"}},
                {"type":"paragraph","attrs":{"nodeId":"window"},"content":[{"type":"text","text":"窗口为24小时。"}]},
                {"type":"heading","attrs":{"nodeId":"second","level":1},"content":[{"type":"text","text":"其他环境"}]},
                {"type":"paragraph","attrs":{"nodeId":"other"},"content":[{"type":"text","text":"窗口为48小时。"}]}]}
                """;
        var summary = head("ranked-article").view();
        String digest = ContentDigests.sha256(canonical);
        var chunks = new TiptapJsonParser().parse(new Target(SCOPE, summary.articleId()),
                new ArticleDocumentCodec.Document(canonical, digest, ""));
        var anchor = chunks.get(1);
        var match = new ArticleSearch.Match(summary, "", "window",
                new ArticleSearch.RankedPassage(anchor.id(), 0, anchor.text().length()));

        var expanded = ArticleAiContextAdapter.pinSearchPassage(match, canonical, digest, true);
        assertEquals("窗口为24小时。", expanded.evidence());
        assertEquals("复核规则\n只适用协作环境。\n窗口为24小时。", expanded.input());
        assertEquals(expanded.input(), ArticleAiContextAdapter.fixedText(expanded.reference(), canonical));
    }

    @Test
    void semanticRequestsNeverFallBackToDatabaseKeywordSearch() {
        ArticleDocumentStore articles = mock(ArticleDocumentStore.class);
        ArticleSemanticStore store = mock(ArticleSemanticStore.class);
        ArticleSemanticIndex index = mock(ArticleSemanticIndex.class);
        ArticleEmbeddingPort embedding = mock(ArticleEmbeddingPort.class);
        AuthorizationService authorization = mock(AuthorizationService.class);
        SynchronousTransactionRunner tx = mock(SynchronousTransactionRunner.class);
        when(tx.readOnly(any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(0)).get());
        when(embedding.dimension()).thenReturn(3);
        when(embedding.modelVersion()).thenReturn("test-model");
        when(embedding.embed(endsWith(KEYWORD))).thenReturn(new float[]{1, 0, 0});
        var projection = new ArticleSemanticProjection(embedding, index, Clock.systemUTC(), mock(ArticleSemanticProjection.ReactiveState.class));
        var semantic = new ArticleSemanticSearchService(projection, index, store, articles, authorization, tx, null);
        var service = new ArticleSearchService(articles, null, null, null, authorization, tx, null, null, semantic);
        var unconfigured = new ArticleSearchService(articles, null, null, null, authorization, tx, null);
        Query query = new Query(List.of(SCOPE), KEYWORD, null, 10, Mode.SEMANTIC, ALL, null);

        when(index.nearest(eq(projection.model()), eq(List.of(SCOPE)), any(float[].class), anyCollection(), anyInt()))
                .thenReturn(List.of()).thenThrow(new IllegalStateException("ES unavailable"));
        var empty = service.query(ACTOR, query);
        assertEquals(Mode.SEMANTIC, empty.mode());
        assertTrue(empty.items().isEmpty());
        assertNull(empty.nextCursor());
        assertEquals(INDEX_NOT_READY, assertThrows(ArticleFailure.class, () -> service.query(ACTOR, query)).code());
        assertEquals(INDEX_NOT_READY, assertThrows(ArticleFailure.class, () -> unconfigured.query(ACTOR, query)).code());
        assertThrows(IllegalArgumentException.class,
                () -> service.query(ACTOR, new Query(List.of(SCOPE), KEYWORD, "k.old-cursor", 10, Mode.SEMANTIC, ALL, null)));
        verifyNoInteractions(articles, store, authorization);
    }

    @Test
    void reactiveIndexTransportErrorsUseTheIndexUnavailableContract() {
        ArticleSemanticIndex chunks = mock(ArticleSemanticIndex.class);
        ArticleSearchIndex titles = mock(ArticleSearchIndex.class);
        ArticleSemanticProjection projection = new ArticleSemanticProjection(null, chunks, Clock.systemUTC(),
                mock(ArticleSemanticProjection.ReactiveState.class));
        ArticleSemanticSearchService service = new ArticleSemanticSearchService(projection, chunks, titles, null);
        ArticleSemanticSearchService.IndexedFacts facts = mock(ArticleSemanticSearchService.IndexedFacts.class);
        when(facts.validateFilters()).thenReturn(Mono.empty());
        when(chunks.fullTextReactive(eq(projection.model()), eq(List.of(SCOPE)), eq(KEYWORD), anyCollection(), anyInt(), isNull()))
                .thenReturn(Mono.error(new IOException("chunk index returned HTTP 503")));
        when(titles.searchTitlesReactive(eq(List.of(SCOPE)), eq(KEYWORD), anyCollection(), anyInt(), isNull(), eq(true)))
                .thenReturn(Mono.error(new IOException("title index returned HTTP 503")));

        Query fullText = new Query(List.of(SCOPE), KEYWORD, null, 10, Mode.INDEXED, ALL, null);
        Query titleOnly = new Query(List.of(SCOPE), KEYWORD, null, 10, Mode.INDEXED, ALL, null, null, true);
        assertEquals(INDEX_NOT_READY, assertThrows(ArticleFailure.class,
                () -> service.queryIndexed("reader", fullText, facts).block(Duration.ofSeconds(2))).code());
        assertEquals(INDEX_NOT_READY, assertThrows(ArticleFailure.class,
                () -> service.queryIndexed("reader", titleOnly, facts).block(Duration.ofSeconds(2))).code());
        verify(facts, never()).verify(anySet(), anyString(), any());
    }

    @Test
    void returnsSemanticMatchOnceAndRechecksPermissionsOnNextPage() {
        ArticleDocumentStore articles = mock(ArticleDocumentStore.class);
        ArticleSemanticStore store = mock(ArticleSemanticStore.class);
        ArticleSemanticIndex index = mock(ArticleSemanticIndex.class);
        ArticleEmbeddingPort embedding = mock(ArticleEmbeddingPort.class);
        AuthorizationService authorization = mock(AuthorizationService.class);
        SynchronousTransactionRunner tx = mock(SynchronousTransactionRunner.class);
        when(tx.readOnly(any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(0)).get());
        when(embedding.dimension()).thenReturn(3);
        when(embedding.modelVersion()).thenReturn("test-model");
        when(embedding.embed(endsWith(KEYWORD))).thenReturn(new float[]{1, 0, 0});
        var projection = new ArticleSemanticProjection(embedding, index, Clock.systemUTC(), mock(ArticleSemanticProjection.ReactiveState.class));
        var service = new ArticleSemanticSearchService(projection, index, store, articles, authorization, tx, null);
        RevisionData revision = new RevisionData(new Revision(new RevisionSummary(2, "共享说明", "SAVE", "owner", NOW,
                List.of()), new Metadata("", null, null), new DocumentInput(SCHEMA_VERSION, DOCUMENT)), "digest", "撤销文章共享");
        Target first = new Target(SCOPE, "first");
        Target second = new Target(SCOPE, "second");
        Target hidden = new Target(SCOPE, "hidden");
        when(articles.revision(first, 2)).thenReturn(Optional.of(revision));
        when(articles.revision(second, 2)).thenReturn(Optional.of(revision));
        String firstChunk = projection.chunks(first, revision).getFirst().id();
        String secondChunk = projection.chunks(second, revision).getFirst().id();
        when(index.nearest(eq(projection.model()), eq(List.of(SCOPE)), any(float[].class), anyCollection(), anyInt())).thenReturn(List.of(
                new Hit(first, 3, 1, 1, firstChunk, 0, 6, .99),
                new Hit(hidden, 4, 1, 2, "hidden-chunk", 0, 6, .98),
                new Hit(first, 4, 1, 2, firstChunk, 0, 2, .97),
                new Hit(first, 4, 2, 2, firstChunk, 0, 6, .95),
                new Hit(first, 4, 2, 2, firstChunk, 0, 5, .90),
                new Hit(second, 4, 1, 2, secondChunk, 0, 6, .80)));
        when(store.applied(eq(projection.model().key()), anyList())).thenReturn(Map.of("first", new Applied(4, 2), "second", new Applied(4, 1), "hidden", new Applied(4, 1)));
        when(articles.semanticCandidates(eq(List.of(SCOPE)), anyList(), eq(ALL), eq("reader"), isNull(), isNull(), isNull()))
                .thenAnswer(call -> ((List<String>) call.getArgument(1)).stream().map(ArticleSemanticSearchTest::head).toList());

        AtomicBoolean revoke = new AtomicBoolean();
        when(authorization.batchCheck(eq(ACTOR), anyList())).thenAnswer(call ->
                ((List<AccessRequest>) call.getArgument(1)).stream()
                        .map(request -> allowed(!request.resource().resourceId().equals("hidden")
                                && !(revoke.get() && request.resource().resourceId().equals("second")))).toList());
        var firstPage = service.query(ACTOR, new Query(List.of(SCOPE), KEYWORD, null, 1, Mode.SEMANTIC, ALL, null));
        assertEquals(Mode.SEMANTIC, firstPage.mode());
        assertEquals("first", firstPage.items().getFirst().article().articleId());
        assertEquals("撤销文章共享", firstPage.items().getFirst().excerpt());
        assertEquals("paragraph", firstPage.items().getFirst().nodeId());
        assertNotNull(firstPage.nextCursor());
        var nextQuery = new Query(List.of(SCOPE), KEYWORD, firstPage.nextCursor(), 1, Mode.SEMANTIC, ALL, null);
        assertEquals("second", service.query(ACTOR, nextQuery).items().getFirst().article().articleId());
        revoke.set(true);
        assertTrue(service.query(ACTOR, nextQuery).items().isEmpty());
        verify(articles, never()).keywordMatches(anyList(), anyString());
        verify(articles, never()).revision(eq(hidden), anyLong());
    }

    @Test
    void fusesFullTextAndVectorRanksAfterVersionAndPermissionChecks() {
        ArticleDocumentStore articles = mock(ArticleDocumentStore.class);
        ArticleSemanticStore store = mock(ArticleSemanticStore.class);
        ArticleSemanticIndex index = mock(ArticleSemanticIndex.class);
        ArticleEmbeddingPort embedding = mock(ArticleEmbeddingPort.class);
        AuthorizationService authorization = mock(AuthorizationService.class);
        SynchronousTransactionRunner tx = mock(SynchronousTransactionRunner.class);
        when(tx.readOnly(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
        when(embedding.dimension()).thenReturn(3);
        when(embedding.modelVersion()).thenReturn("test-model");
        when(embedding.embed(endsWith(KEYWORD))).thenReturn(new float[]{1, 0, 0});
        var projection = new ArticleSemanticProjection(embedding, index, Clock.systemUTC(), mock(ArticleSemanticProjection.ReactiveState.class));
        var search = new ArticleSemanticSearchService(projection, index, store, articles, authorization, tx, null);
        var service = new ArticleSearchService(articles, null, null, null, authorization, tx, null, null, search);
        RevisionData revision = new RevisionData(new Revision(new RevisionSummary(2, "共享说明", "SAVE", "owner", NOW,
                List.of()), new Metadata("", null, null), new DocumentInput(SCHEMA_VERSION, DOCUMENT)), "digest", "撤销文章共享");
        Target both = new Target(SCOPE, "both");
        Target text = new Target(SCOPE, "text");
        Target hidden = new Target(SCOPE, "hidden");
        when(articles.revision(both, 2)).thenReturn(Optional.of(revision));
        when(articles.revision(text, 2)).thenReturn(Optional.of(revision));
        when(articles.semanticCandidates(eq(List.of(SCOPE)), anyList(), eq(ALL), eq("reader"), isNull(), nullable(Filters.class), isNull()))
                .thenAnswer(call -> call.<List<String>>getArgument(1).stream().map(ArticleSemanticSearchTest::head).toList());
        when(authorization.batchCheck(eq(ACTOR), anyList())).thenAnswer(call -> call.<List<AccessRequest>>getArgument(1)
                .stream().map(request -> allowed(!request.resource().resourceId().equals("hidden"))).toList());
        when(store.applied(eq(projection.model().key()), anyList())).thenReturn(
                Map.of("both", new Applied(4, 2), "text", new Applied(4, 2), "hidden", new Applied(4, 2)));
        Hit bothHit = new Hit(both, 4, 2, 2, projection.chunks(both, revision).getFirst().id(), 0, 6, .95);
        Hit textHit = new Hit(text, 4, 2, 2, projection.chunks(text, revision).getFirst().id(), 0, 6, 10);
        Hit hiddenHit = new Hit(hidden, 4, 2, 2, "hidden-chunk", 0, 6, 11);
        when(index.fullText(eq(projection.model()), eq(List.of(SCOPE)), eq(KEYWORD), anyCollection(), anyInt()))
                .thenReturn(List.of(hiddenHit, textHit, bothHit));
        when(index.nearest(eq(projection.model()), eq(List.of(SCOPE)), any(float[].class), anyCollection(), anyInt(), eq(true)))
                .thenReturn(List.of(bothHit));

        var lexical = service.query(ACTOR, new Query(List.of(SCOPE), KEYWORD, null, 10, Mode.INDEXED, ALL, null));
        assertEquals(List.of("text", "both"), lexical.items().stream().map(item -> item.article().articleId()).toList());
        verify(embedding, never()).embed(anyString());
        var hybrid = service.query(ACTOR, new Query(List.of(SCOPE), KEYWORD, null, 10, Mode.HYBRID, ALL, null));
        assertEquals(List.of("both", "text"), hybrid.items().stream().map(item -> item.article().articleId()).toList());
        var filters = new Filters("作者", null, null, null, null, null, NOW, null, null, null);
        when(articles.filteredCandidates(eq(List.of(SCOPE)), isNull(), anyInt(), eq(ALL), eq("reader"), isNull(), eq(filters), isNull()))
                .thenReturn(List.of(new ArticleDocumentStore.FeedRow(head("both"), NOW), new ArticleDocumentStore.FeedRow(head("hidden"), NOW)));
        when(index.fullText(eq(projection.model()), eq(List.of(SCOPE)), eq(KEYWORD), anyCollection(), anyInt(), eq(List.of("both"))))
                .thenReturn(List.of(bothHit));
        when(index.nearest(eq(projection.model()), eq(List.of(SCOPE)), any(float[].class), anyCollection(), anyInt(),
                eq(true), eq(List.of("both")))).thenReturn(List.of(bothHit));
        when(articles.matchesFacets(both, revision, filters)).thenReturn(true);
        var filtered = service.query(ACTOR, new Query(List.of(SCOPE), KEYWORD, null, 10, Mode.HYBRID, ALL, null, filters));
        assertEquals(List.of("both"), filtered.items().stream().map(item -> item.article().articleId()).toList());
        verify(index).fullText(eq(projection.model()), eq(List.of(SCOPE)), eq(KEYWORD), anyCollection(), anyInt(), eq(List.of("both")));
        verify(index).nearest(eq(projection.model()), eq(List.of(SCOPE)), any(float[].class), anyCollection(), anyInt(),
                eq(true), eq(List.of("both")));
        verify(articles, never()).keywordMatches(anyList(), anyString());
        verify(articles, never()).revision(eq(hidden), anyLong());
    }

    @Test
    void titleOnlyIndexedSearchUsesOnlyTheTitleIndex() {
        ArticleDocumentStore articles = mock(ArticleDocumentStore.class);
        AuthorizationService authorization = mock(AuthorizationService.class);
        ArticleSemanticIndex chunks = mock(ArticleSemanticIndex.class);
        ArticleSearchIndex metadata = mock(ArticleSearchIndex.class);
        ArticleEmbeddingPort embedding = mock(ArticleEmbeddingPort.class);
        SynchronousTransactionRunner tx = mock(SynchronousTransactionRunner.class);
        when(tx.readOnly(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
        when(embedding.dimension()).thenReturn(3);
        when(embedding.modelVersion()).thenReturn("test-model");
        var projection = new ArticleSemanticProjection(embedding, chunks, Clock.systemUTC(), mock(ArticleSemanticProjection.ReactiveState.class));
        var semantic = new ArticleSemanticSearchService(projection, chunks, null, null, null, tx, null, metadata, null);
        var service = new ArticleSearchService(articles, null, null, null, authorization, tx, metadata, null, semantic);
        var filters = new Filters("作者", "folder-1", 0, 100, null, null, null, null, null, null);
        when(articles.catalogScope("folder-1")).thenReturn(Optional.of(SCOPE));
        when(authorization.check(eq(ACTOR), any(AccessRequest.class))).thenReturn(allowed(true));

        var results = service.query(ACTOR, new Query(List.of(SCOPE), KEYWORD, null, 10, Mode.INDEXED, ALL, null, filters, true));

        assertTrue(results.items().isEmpty());
        verify(metadata).searchTitles(eq(List.of(SCOPE)), eq(KEYWORD), anyCollection(), anyInt(), eq(filters), eq(true));
        verifyNoInteractions(chunks);
        verify(embedding, never()).embed(anyString());
    }

    @Test
    void metadataOnlySearchUsesCurrentDataAndReadPermissionsWithoutAKeyword() {
        ArticleDocumentStore articles = mock(ArticleDocumentStore.class);
        AuthorizationService authorization = mock(AuthorizationService.class);
        SynchronousTransactionRunner tx = mock(SynchronousTransactionRunner.class);
        when(tx.readOnly(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
        var service = new ArticleSearchService(articles, null, null, null, authorization, tx, null);
        var filters = new Filters("作者", "folder-1", 0, 100, null, null, null, null, null, null);
        var revision = new RevisionData(new Revision(new RevisionSummary(2, "共享说明", "SAVE", "owner", NOW,
                List.of()), new Metadata("文章摘要", null, null), new DocumentInput(SCHEMA_VERSION, DOCUMENT)), "digest", "撤销文章共享");
        when(articles.catalogScope("folder-1")).thenReturn(Optional.of(SCOPE));
        when(authorization.check(eq(ACTOR), any(AccessRequest.class))).thenReturn(allowed(false), allowed(true));
        when(articles.filteredCandidates(eq(List.of(SCOPE)), isNull(), anyInt(), eq(ALL), eq("reader"), isNull(), eq(filters), isNull())).thenReturn(
                List.of(new ArticleDocumentStore.FeedRow(head("hidden"), NOW), new ArticleDocumentStore.FeedRow(head("wrong-folder"), NOW),
                        new ArticleDocumentStore.FeedRow(head("matching"), NOW)));
        when(authorization.batchCheck(eq(ACTOR), anyList())).thenReturn(List.of(allowed(false), allowed(true), allowed(true)));
        when(articles.revision(any(Target.class), eq(2L))).thenReturn(Optional.of(revision));
        when(articles.matchesFacets(new Target(SCOPE, "matching"), revision, filters)).thenReturn(true);

        var query = new Query(List.of(SCOPE), "", null, 10, Mode.INDEXED, ALL, null, filters);
        assertEquals(NOT_FOUND, assertThrows(ArticleFailure.class, () -> service.query(ACTOR, query)).code());
        verify(articles, never()).filteredCandidates(anyList(), any(), anyInt(), any(), anyString(), any(), any(), any());
        var results = service.query(ACTOR, query);

        assertEquals(Mode.SQL, results.mode());
        assertEquals(List.of("matching"), results.items().stream().map(item -> item.article().articleId()).toList());
        assertEquals("文章摘要", results.items().getFirst().excerpt());
        verify(articles, never()).revision(eq(new Target(SCOPE, "hidden")), anyLong());
        verify(articles, never()).keywordMatches(anyList(), anyString());
    }

    private static Head head(String id) {
        return new Head(new Summary(SCOPE, id, "共享说明", "作者", "owner", 4, 2, NOW, null),
                "ACTIVE", "owner", "UNRESTRICTED");
    }

    private static AccessDecision allowed(boolean allowed) {
        return new AccessDecision(allowed, allowed ? AccessReasonEnum.ALLOWED : AccessReasonEnum.POLICY_DENIED,
                allowed ? new AuthorizationVersions(0, null, 0, 0, null, null, null, null) : null, NOW);
    }
}
