package com.arte.app;

import com.arte.article.configuration.ArticleModuleConfiguration;
import com.arte.core.cache.CacheAutoConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchClientAutoConfiguration;
import org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchRestClientAutoConfiguration;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;


/**
 * App 启动类
 *
 * @author zhangsc
 */
@EnableScheduling
@SpringBootApplication(exclude = {ElasticsearchClientAutoConfiguration.class, ElasticsearchRestClientAutoConfiguration.class},
        excludeName = "org.springframework.boot.elasticsearch.autoconfigure.health.ElasticsearchRestHealthContributorAutoConfiguration")
@Import({CacheAutoConfiguration.class, ArticleModuleConfiguration.class})
// 新 AI 服务由自动配置装配；HTTP 入口位于独立的 ainew.web 包，需要显式扫描。
@ComponentScan(basePackages = {"com.arte.core", "com.arte.app", "com.arte.ainew.web"})
public class AIRichTextEditorApplication {
    public static void main(String[] args) {
        SpringApplication.run(AIRichTextEditorApplication.class, args);
    }
}
