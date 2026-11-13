package com.arte.app.platform.article;

import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.article.spi.ArticleSemanticIndex.Model;
import com.arte.article.spi.ArticleSemanticIndex.Passage;
import com.arte.core.pojo.platform.Scope;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.config.Configurator;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ArticleElasticsearchSemanticIndexTest {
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
        String httpLogger = "org.apache.hc.client5.http";
        Level previousLevel = LogManager.getLogger(httpLogger).getLevel();
        Configurator.setLevel(httpLogger, Level.INFO);
        try (Rest5Client client = builder.build()) {
            var index = new ArticleElasticsearchSemanticIndex(client, namespace);
            Target article = new Target(new Scope("tenant", "space"), "doc");
            Target other = new Target(new Scope("tenant", "other"), "other");
            try {
                assertTrue(index.existing(model, article, List.of("same")).isEmpty());
                assertThrows(IllegalStateException.class,
                        () -> index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0}, List.of(), 10));
                index.put(model, article, 1, 1, 1, List.of(new Passage("one", "c1", 0, 2, "same", new float[]{1, 0, 0})));
                var secondWriter = new ArticleElasticsearchSemanticIndex(client, namespace);
                secondWriter.put(model, other, 1, 1, 1, List.of(new Passage("two", "c2", 0, 2, "other", new float[]{1, 0, 0})));
                assertArrayEquals(new float[]{1, 0, 0}, index.existing(model, article, List.of("same")).get("same"));
                var hits = index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0}, List.of(), 10);
                assertEquals(1, hits.size());
                assertEquals(article, hits.getFirst().target());
                assertEquals("c1", hits.getFirst().chunkId());
                assertTrue(index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0},
                        List.of(ArticleSemanticIndex.articleKey("doc", 1, 1)), 10).isEmpty());
                index.put(model, article, 2, 1, 2, List.of(new Passage("three", "c1", 0, 2, "same", new float[]{1, 0, 0})));
                index.put(model, article, 2, 2, 2, List.of(new Passage("four", "c1", 0, 2, "same", new float[]{1, 0, 0})));
                index.prune(model, article, 2, 2);
                hits = index.nearest(model, List.of(article.scope()), new float[]{1, 0, 0}, List.of(), 10);
                assertEquals(1, hits.size());
                assertEquals(2, hits.getFirst().version());
                assertEquals(2, hits.getFirst().fence());
            } finally {
                Request cleanup = new Request("DELETE", "/arte-article-semantic-v1-" + namespace + "-" + model.key());
                cleanup.addParameter("ignore_unavailable", "true");
                client.performRequest(cleanup);
            }
        } finally {
            Configurator.setLevel(httpLogger, previousLevel);
        }
    }
}
