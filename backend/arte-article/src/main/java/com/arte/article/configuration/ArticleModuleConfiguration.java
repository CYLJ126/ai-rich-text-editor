package com.arte.article.configuration;

import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.transport.ArticleCapabilitiesController;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * app 显式导入的 library 配置
 * <p>
 * 不扩大组件或 Mapper 扫描，不创建另一套事务管理器。
 * 基础写作按显式开关装配。ES、向量和 AI 按各自批次开放。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@Import({ArticleCapabilitiesController.class, ArticleWritingConfiguration.class})
public class ArticleModuleConfiguration {

    @Bean("articleContentLimits")
    ArticleContentLimits articleContentLimits() {
        return ArticleContentLimits.defaults();
    }
}
