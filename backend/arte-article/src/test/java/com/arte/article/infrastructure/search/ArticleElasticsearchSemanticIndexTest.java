package com.arte.article.infrastructure.search;

import co.elastic.clients.json.jackson.Jackson3JsonpMapper;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.article.contract.ArticleSearch.Filters;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleSearchIndex.Facets;
import com.arte.article.spi.ArticleSearchIndex.Projection;
import com.arte.article.spi.ArticleSearchIndex.Text;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.article.spi.ArticleSemanticIndex.*;
import com.arte.core.pojo.platform.Scope;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.config.Configurator;
import org.junit.jupiter.api.Test;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ArticleElasticsearchSemanticIndexTest {
    @Test
    void expandsQuestionsOnlyWhenMultipleBilingualConceptsArePresent() {
        var json = JsonMapper.builder().build();
        var single = json.valueToTree(ArticleElasticsearchSemanticIndex.questionTextQuery("这张卡有什么要求"));
        assertEquals("2<-85%", single.at("/match/content/minimum_should_match").asString());
        assertEquals("or", single.at("/match/content/operator").asString());
        assertTrue(single.path("dis_max").isMissingNode());

        var multiple = json.valueToTree(ArticleElasticsearchSemanticIndex.questionTextQuery("补办回执能证明新卡激活吗"));
        var expansions = multiple.at("/dis_max/queries/1/bool/should");
        assertEquals(2, expansions.path(0).at("/bool/minimum_should_match").asInt());
        assertEquals("card activation", expansions.path(1).at("/match_phrase/content/query").asString());
        assertEquals("standard", expansions.path(1).at("/match_phrase/content/analyzer").asString());
    }

    @Test
    void writesVectorsAndFiltersByScopeAndVersion() throws Exception {
        String port = System.getProperty("article.search.test.es.port");
        assumeTrue(port != null, "requires a local Elasticsearch node");
        var builder = Rest5Client.builder(new HttpHost("http", "127.0.0.1", Integer.parseInt(port)));
        String profile = System.getProperty("article.search.test.es.credentials-profile");
        if (profile != null) {
            Properties values = new Properties();
            try (var reader = Files.newBufferedReader(Path.of(profile))) {
                values.load(reader);
            }
            String credentials = values.getProperty("elasticsearch.username") + ":" + values.getProperty("elasticsearch.password");
            builder.setDefaultHeaders(new BasicHeader[]{new BasicHeader("Authorization",
                    "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)))});
        }

        String namespace = "semantic-test-" + UUID.randomUUID().toString().substring(0, 8);
        Model model = new Model("a".repeat(64), 3);
        String name = "arte-article-chunks-" + ArticleSemanticIndex.SCHEMA_VERSION + "-" + namespace + "-" + model.key();
        String metadataName = "arte-article-private-v2-" + namespace + "-initial";
        String httpLogger = "org.apache.hc.client5.http";
        Level previousLevel = LogManager.getLogger(httpLogger).getLevel();
        Configurator.setLevel(httpLogger, Level.INFO);
        try (Rest5Client client = builder.build()) {
            var reactive = new ReactiveElasticsearchClient(new Rest5ClientTransport(client, new Jackson3JsonpMapper()));
            var index = new ArticleElasticsearchSemanticIndex(reactive, namespace);
            Target article = new Target(new Scope("tenant", "space"), "doc");
            Target other = new Target(new Scope("tenant", "other"), "other");
            try {
                var metadata = new ArticleElasticsearchIndex(reactive, namespace);
                Instant created = Instant.parse("2026-11-12T00:00:00Z");
                Instant updated = Instant.parse("2026-11-13T00:00:00Z");
                var facets = new Facets("作者", "folder-1", 0, List.of("tag-1"), List.of("协作"), updated, created);
                List<Text> items = List.of(new Text("文章共享权限", "", "撤销分享流程"));
                metadata.put("initial", new Projection(article.scope(), Kind.PRIVATE, "title-only", 1, 1, items, facets));
                client.performRequest(new Request("POST", "/" + metadataName + "/_refresh"));
                assertEquals("title-only", metadata.searchTitles(List.of(article.scope()), "共享 权限", List.of(), 10)
                        .getFirst().target().articleId());
                assertEquals("title-only", metadata.searchTitles(List.of(article.scope()), "分享 流程", List.of(), 10)
                        .getFirst().target().articleId());
                assertTrue(metadata.searchTitles(List.of(article.scope()), "分享 流程", List.of(), 10, null, true).isEmpty());
                assertEquals("title-only", metadata.searchTitles(List.of(article.scope()), "共享 权限", List.of(), 10, null, true)
                        .getFirst().target().articleId());
                assertTrue(metadata.searchTitles(List.of(other.scope()), "共享 权限", List.of(), 10).isEmpty());
                var filters = new Filters("作者", "folder-1", 0, 0, List.of("tag-1"), List.of("协作"), updated, updated, created, created);
                assertEquals("title-only", metadata.searchTitles(List.of(article.scope()), "共享 权限", List.of(), 10, filters)
                        .getFirst().target().articleId());
                var moved = new Facets("作者", "folder-2", 0, List.of("tag-2"), List.of("设计"), updated, created);
                var secondMetadataWriter = new ArticleElasticsearchIndex(reactive, namespace);
                secondMetadataWriter.put("initial", new Projection(article.scope(), Kind.PRIVATE, "title-only", 2, 1, items, moved));
                metadata.put("initial", new Projection(article.scope(), Kind.PRIVATE, "title-only", 1, 1, items, facets));
                client.performRequest(new Request("POST", "/" + metadataName + "/_refresh"));
                assertTrue(metadata.searchTitles(List.of(article.scope()), "共享 权限", List.of(), 10, filters).isEmpty());
                Model textOnly = new Model("b".repeat(64), 0);
                index.put(textOnly, article, 1, 1, 1, List.of(passage("text-only", "c0", "text")));
                assertEquals("c0", index.fullText(textOnly, List.of(article.scope()), "共享 权限", List.of(), 10)
                        .getFirst().chunkId());
                assertTrue(index.existing(model, article, List.of("same")).isEmpty());
                assertThrows(IllegalStateException.class,
                        () -> index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0}, List.of(), 10));
                index.put(model, article, 1, 1, 1, List.of(passage("one", "c1", "same")));
                assertEquals("c1", index.fullText(model, List.of(article.scope()), "共享 权限", List.of(), 10).getFirst().chunkId());
                assertTrue(index.fullText(model, List.of(article.scope()), "共享 权限", List.of(), 10, List.of(other.articleId())).isEmpty());
                assertEquals("c1", index.fullText(model, List.of(article.scope()), "共享 权限", List.of(), 10, List.of(article.articleId()))
                        .getFirst().chunkId());
                assertTrue(index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0}, List.of(), 10).isEmpty());
                index.putVectors(model, List.of(vector("one")));
                assertTrue(index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0}, List.of(), 10,
                        false, List.of(other.articleId())).isEmpty());
                assertEquals("c1", index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0}, List.of(), 10,
                        false, List.of(article.articleId())).getFirst().chunkId());
                var response = client.performRequest(new Request("GET", "/" + name + "/_doc/one"));
                assertEquals(200, response.getStatusCode());
                try (var content = response.getEntity().getContent()) {
                    var source = JsonMapper.builder().build().readTree(content).path("_source");
                    assertEquals("撤销文章共享权限", source.path("content").asString());
                    assertEquals(7, source.path("chunk_ordinal").asInt(-1));
                    assertEquals("TEXT", source.path("chunk_type").asString());
                    assertEquals("heading-1", source.at("/heading_path/0/node_id").asString());
                    assertEquals("章节", source.at("/heading_path/0/title").asString());
                    assertEquals("paragraph-1", source.at("/source_ranges/0/node_id").asString());
                    assertEquals(3, source.at("/source_ranges/0/source_start").asInt(-1));
                    assertEquals(2, source.at("/source_ranges/0/text_end").asInt(-1));
                }
                var secondWriter = new ArticleElasticsearchSemanticIndex(reactive, namespace);
                secondWriter.put(model, other, 1, 1, 1, List.of(passage("two", "c2", "other")));
                secondWriter.putVectors(model, List.of(vector("two")));
                assertArrayEquals(new float[]{1, 0, 0}, index.existing(model, article, List.of("same")).get("same"));
                var hits = index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0}, List.of(), 10);
                assertEquals(1, hits.size());
                assertEquals(article, hits.getFirst().target());
                assertEquals("c1", hits.getFirst().chunkId());
                assertTrue(index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0},
                        List.of(ArticleSemanticIndex.articleKey("doc", 1, 1)), 10).isEmpty());
                index.put(model, article, 2, 1, 2, List.of(passage("three", "c1", "same")));
                index.put(model, article, 2, 2, 2, List.of(passage("four", "c1", "same")));
                index.putVectors(model, List.of(vector("three"), vector("four")));
                var fixed = new ArticleSemanticIndex.PassageScope(article, 2, 2, 2);
                var fixedText = index.articleKeywords(model, fixed, "撤销文章共享权限", 10).block(Duration.ofSeconds(5));
                var fixedVectors = index.articleVectors(model, fixed, new float[]{1, 0, 0}, 10).block(Duration.ofSeconds(5));
                assertEquals(1, fixedText.size());
                assertEquals(1, fixedVectors.size());
                assertTrue(fixed.contains(fixedText.getFirst()));
                assertTrue(fixed.contains(fixedVectors.getFirst()));
                var selected = new PassageScope(article, 2, 2, 2, Set.of("c1"));
                var excluded = new PassageScope(article, 2, 2, 2, Set.of("other-chapter"));
                assertEquals(fixedText, index.articleKeywords(model, selected, "撤销文章共享权限", 10).block(Duration.ofSeconds(5)));
                assertEquals(fixedVectors, index.articleVectors(model, selected, new float[]{1, 0, 0}, 10).block(Duration.ofSeconds(5)));
                assertTrue(index.articleKeywords(model, excluded, "撤销文章共享权限", 10).block(Duration.ofSeconds(5)).isEmpty());
                assertTrue(index.articleVectors(model, excluded, new float[]{1, 0, 0}, 10).block(Duration.ofSeconds(5)).isEmpty());
                index.prune(model, article, 2, 2);
                hits = index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0}, List.of(), 10);
                assertEquals(1, hits.size());
                assertEquals(2, hits.getFirst().version());
                assertEquals(2, hits.getFirst().fence());
            } finally {
                Request cleanup = new Request("DELETE", "/" + name + "," + metadataName + ","
                        + "arte-article-chunks-" + ArticleSemanticIndex.SCHEMA_VERSION + "-" + namespace + "-" + "b".repeat(64));
                cleanup.addParameter("ignore_unavailable", "true");
                client.performRequest(cleanup);
            }
        } finally {
            Configurator.setLevel(httpLogger, previousLevel);
        }
    }

    private static Passage passage(String id, String chunkId, String digest) {
        return new Passage(id, chunkId, 7, "TEXT", List.of(new Heading("heading-1", 2, "章节")),
                List.of(new SourceRange("paragraph-1", null, 3, 5, 0, 2)), 0, 2, digest, "撤销文章共享权限");
    }

    private static Vector vector(String id) {
        return new Vector(id, new float[]{1, 0, 0});
    }
}
