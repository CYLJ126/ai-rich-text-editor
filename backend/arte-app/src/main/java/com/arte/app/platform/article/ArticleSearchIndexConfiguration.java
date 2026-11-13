package com.arte.app.platform.article;

import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleSemanticIndex;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.search", name = {"enabled", "elasticsearch.enabled"}, havingValue = "true")
public class ArticleSearchIndexConfiguration {

    @Bean
    ArticleSearchIndex articleSearchIndex(Rest5Client client,
                                          @Value("${arte.article.search.elasticsearch.namespace:local}") String namespace) {
        return new ArticleElasticsearchIndex(client, namespace);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.search.semantic", name = "enabled", havingValue = "true")
    ArticleSemanticIndex articleSemanticIndex(Rest5Client client,
            @Value("${arte.article.search.elasticsearch.namespace:local}") String namespace) {
        return new ArticleElasticsearchSemanticIndex(client, namespace);
    }
}
