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
// AI 服务由自动配置装配，组件扫描注册 AI HTTP 控制器。
@ComponentScan(basePackages = {"com.arte.core", "com.arte.app", "com.arte.ai.web"})
public class AIRichTextEditorApplication {
    public static void main(String[] args) {
        SpringApplication.run(AIRichTextEditorApplication.class, args);
    }
}
