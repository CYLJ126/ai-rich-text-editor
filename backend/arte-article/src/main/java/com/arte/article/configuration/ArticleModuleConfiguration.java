package com.arte.article.configuration;

import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.transport.ArticleCapabilitiesController;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * 供应用启动时启用文章模块的基础装配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@Import({ArticleCapabilitiesController.class, ArticleWritingConfiguration.class, ArticleQiniuConfiguration.class, ArticleImportQiniuConfiguration.class})
public class ArticleModuleConfiguration {

    @Bean("articleContentLimits")
    ArticleContentLimits articleContentLimits() {
        return ArticleContentLimits.defaults();
    }
}
