package com.arte.article.configuration;

import com.arte.article.spi.ArticleWritingSettingsCommands;
import com.arte.article.transport.ArticleGovernanceController;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 装配文章治理 HTTP 入口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 17:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.governance", name = "enabled", havingValue = "true")
class ArticleGovernanceConfiguration {

    @Bean
    ArticleGovernanceController articleGovernanceController(ArticleWritingSettingsCommands settings) {
        return new ArticleGovernanceController(settings);
    }
}
