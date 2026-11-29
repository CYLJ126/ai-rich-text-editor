package com.arte.article.application;

import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Revision;
import com.arte.article.contract.ArticleWriting.RevisionSummary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore.RevisionData;
import com.arte.article.infrastructure.ArticleSemanticStore.Work;
import com.arte.article.spi.ArticleEmbeddingPort;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.article.spi.ArticleSemanticIndex.Heading;
import com.arte.article.spi.ArticleSemanticIndex.Passage;
import com.arte.article.spi.ArticleSemanticIndex.SourceRange;
import com.arte.core.pojo.platform.Scope;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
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
        var state = mock(ArticleSemanticProjection.ReactiveState.class);
        var embedding = mock(ArticleEmbeddingPort.class);
        var index = mock(ArticleSemanticIndex.class);
        when(embedding.dimension()).thenReturn(3);
        when(embedding.modelVersion()).thenReturn("test-model");
        // Count ASCII characters individually so this body fits the parser but exceeds the model limit.
        when(embedding.tokenCount(anyString())).thenAnswer(call -> call.<String>getArgument(0).length());
        when(embedding.embed(anyString())).thenReturn(new float[]{1, 0, 0});
        when(state.due(now)).thenReturn(Mono.just(List.of(work)));
        when(state.claim(work, now)).thenReturn(Mono.just(work));
        when(state.renew(work, now)).thenReturn(Mono.just(true));
        var revision = new RevisionData(new Revision(new RevisionSummary(3, "测试", "SAVE", "owner", now, List.of()),
                new Metadata("", null, null), new DocumentInput(SCHEMA_VERSION, canonical)), "digest", body);
        when(state.revision(work)).thenReturn(Mono.just(new ArticleSemanticProjection.WorkRevision(3,
                new ArticleDocumentCodec.Document(canonical, "digest", body, SCHEMA_VERSION))));
        when(state.pendingCleanup(anyString())).thenReturn(Mono.just(List.of()));
        when(index.putReactive(any(), any(), anyLong(), anyLong(), anyLong(), anyList())).thenReturn(Mono.empty());
        when(index.existingReactive(any(), any(), anyList())).thenReturn(Mono.just(java.util.Map.of()));
        when(index.putVectorsReactive(any(), anyList())).thenReturn(Mono.empty());
        var projection = new ArticleSemanticProjection(embedding, index, Clock.fixed(now, ZoneOffset.UTC), state);
        when(state.publish(eq(work), eq(projection.model().key()), eq(now), anyBoolean())).thenReturn(Mono.just(true));
        var chunks = projection.chunks(target, revision);
        var source = chunks.stream().filter(chunk -> chunk.sources().stream().anyMatch(range -> range.nodeId().equals("body")))
                .findFirst().orElseThrow();
        projection.scheduledPoll().block(java.time.Duration.ofSeconds(5));

        org.mockito.ArgumentCaptor<List<Passage>> batches = org.mockito.ArgumentCaptor.captor();
        verify(index).putReactive(eq(projection.model()), eq(target), eq(7L), eq(2L), eq(3L), batches.capture());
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
        var ordering = inOrder(index, state);
        ordering.verify(index).putReactive(eq(projection.model()), eq(target), eq(7L), eq(2L), eq(3L), anyList());
        ordering.verify(state).publish(work, projection.model().key(), now, true);
        ordering.verify(index).putVectorsReactive(eq(projection.model()), anyList());
        ordering.verify(state).publish(work, projection.model().key(), now, false);
    }
}
