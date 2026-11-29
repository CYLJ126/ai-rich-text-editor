package com.arte.article.configuration;

import com.arte.article.infrastructure.search.ArticleElasticsearchIndex;
import com.arte.article.infrastructure.search.ArticleElasticsearchSemanticIndex;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleSemanticIndex;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;

/**
 * 文章搜索索引配置
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 20:26 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.article.search.elasticsearch.enabled"}, havingValue = "true")
public class ArticleSearchIndexConfiguration {

    @Bean
    ArticleSearchIndex articleSearchIndex(ReactiveElasticsearchClient client,
                                          @Value("${arte.article.search.elasticsearch.namespace:local}") String namespace) {
        return new ArticleElasticsearchIndex(client, namespace);
    }

    @Bean
    ArticleSemanticIndex articleSemanticIndex(ReactiveElasticsearchClient client,
                                              @Value("${arte.article.search.elasticsearch.namespace:local}") String namespace) {
        return new ArticleElasticsearchSemanticIndex(client, namespace);
    }
}
