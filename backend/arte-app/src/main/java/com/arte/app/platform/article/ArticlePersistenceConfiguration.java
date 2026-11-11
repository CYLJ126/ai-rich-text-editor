package com.arte.app.platform.article;

import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

/**
 * 文章和 core ACL 显式共用平台事务；装配不运行 DDL，也不启用尚未实现的写入。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public class ArticlePersistenceConfiguration {

    @Bean("articlePersistenceContext")
    ArticlePersistenceContext articlePersistenceContext(
            @Qualifier("appDataSource") DataSource source,
            @Qualifier("platformTransactionRunner") PublicTransactionRunner transactions) {
        return new ArticlePersistenceContext(source, transactions);
    }
}
