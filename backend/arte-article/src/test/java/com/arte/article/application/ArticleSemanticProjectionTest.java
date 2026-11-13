package com.arte.article.application;

import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.*;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticleJdbcStore.Head;
import com.arte.article.infrastructure.ArticleJdbcStore.RevisionData;
import com.arte.article.infrastructure.ArticleSemanticStore;
import com.arte.article.infrastructure.ArticleSemanticStore.Work;
import com.arte.article.spi.ArticleEmbeddingPort;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.article.spi.ArticleSemanticIndex.Heading;
import com.arte.article.spi.ArticleSemanticIndex.Passage;
import com.arte.article.spi.ArticleSemanticIndex.SourceRange;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.workspace.WorkspaceStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
import static com.arte.core.enums.workspace.WorkspaceStateEnum.ACTIVE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class ArticleSemanticProjectionTest {
    @Test
    void projectsHeadingsAndClipsSourceRangesToTokenizerSubchunks() {
        String body = "abcdefghij".repeat(60);
        String canonical = """
                {"type":"doc","content":[
                  {"type":"heading","attrs":{"nodeId":"h1","level":1},"content":[{"type":"text","text":"第一章"}]},
                  {"type":"heading","attrs":{"nodeId":"h2","level":2},"content":[{"type":"text","text":"第一节"}]},
                  {"type":"paragraph","attrs":{"nodeId":"body"},"content":[{"type":"text","text":"%s"}]}
                ]}
                """.formatted(body);
        Instant now = Instant.parse("2026-11-13T00:00:00Z");
        Target target = new Target(new Scope("tenant", "space"), "doc");
        Work work = new Work(target, 7, 2, 1);
        var articles = mock(ArticleJdbcStore.class);
        var store = mock(ArticleSemanticStore.class);
        var embedding = mock(ArticleEmbeddingPort.class);
        var index = mock(ArticleSemanticIndex.class);
        var workspaces = mock(WorkspaceStore.class);
        var tx = mock(PublicTransactionRunner.class);
        when(tx.readOnly(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
        when(tx.required(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
        when(embedding.dimension()).thenReturn(3);
        when(embedding.modelVersion()).thenReturn("test-model");
        // Count ASCII characters individually so this body fits the parser but exceeds the model limit.
        when(embedding.tokenCount(anyString())).thenAnswer(call -> call.<String>getArgument(0).length());
        when(embedding.embed(anyString())).thenReturn(new float[]{1, 0, 0});
        when(store.due(now)).thenReturn(List.of(work));
        when(store.claim(work, now)).thenReturn(Optional.of(work));
        when(store.renew(work, now)).thenReturn(true);
        when(workspaces.find(target.scope())).thenReturn(Optional.of(
                new Workspace(target.scope(), "文章空间", "", ACTIVE, "owner", 1, 1, now, now)));
        when(articles.head("tenant", "doc", false)).thenReturn(Optional.of(new Head(
                new Summary(target.scope(), "doc", "测试", "作者", "owner", 7, 3, now, null),
                "ACTIVE", "owner", "UNRESTRICTED")));
        var revision = new RevisionData(new Revision(new RevisionSummary(3, "测试", "SAVE", "owner", now, List.of()),
                new Metadata("", null, null), new DocumentInput(SCHEMA_VERSION, canonical)), "digest", body);
        when(articles.revision(target, 3)).thenReturn(Optional.of(revision));

        var projection = new ArticleSemanticProjection(embedding, index, store, articles, workspaces, tx, Clock.fixed(now, ZoneOffset.UTC));
        when(store.publishText(work, projection.model().key(), now)).thenReturn(true);
        var chunks = projection.chunks(target, revision);
        var source = chunks.stream().filter(chunk -> chunk.sources().stream().anyMatch(range -> range.nodeId().equals("body")))
                .findFirst().orElseThrow();
        projection.poll();

        org.mockito.ArgumentCaptor<List<Passage>> batches = org.mockito.ArgumentCaptor.captor();
        verify(index).put(eq(projection.model()), eq(target), eq(7L), eq(2L), eq(3L), batches.capture());
        List<Passage> passages = batches.getValue();
        List<Passage> split = passages.stream().filter(passage -> passage.chunkId().equals(source.id())).toList();
        assertEquals(2, split.size());
        Passage first = split.getFirst();
        Passage second = split.getLast();
        assertEquals(source.ordinal(), second.chunkOrdinal());
        assertEquals("TEXT", second.chunkType());
        assertEquals(List.of(new Heading("h1", 1, "第一章"), new Heading("h2", 2, "第一节")), second.headingPath());
        assertEquals(first.to(), second.from());
        assertEquals(source.text().length(), second.to());
        int start = source.sources().getLast().textStart();
        assertEquals(List.of(new SourceRange("body", null, second.from() - start, body.length(),
                0, second.to() - second.from())), second.sourceRanges());
        assertTrue(second.content().endsWith(source.text().substring(second.from(), second.to())));
        var ordering = inOrder(index, store);
        ordering.verify(index).put(eq(projection.model()), eq(target), eq(7L), eq(2L), eq(3L), anyList());
        ordering.verify(store).publishText(work, projection.model().key(), now);
        ordering.verify(index).putVectors(eq(projection.model()), anyList());
        ordering.verify(store).publish(work, projection.model().key(), now);
    }
}
