package com.arte.article.infrastructure;

import com.arte.core.spi.platform.PublicTransactionRunner;

import javax.sql.DataSource;
import java.util.Objects;

/**
 * 文章持久化使用 app 注入的同一个物理数据源和平台事务。
 * 后续 Store 通过该上下文取得连接，不走旧路由数据源或创建第二个事务管理器。
 *
 * @param dataSource 文章持久化使用的物理数据源
 * @param transactions 文章服务使用的平台事务运行器
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public record ArticlePersistenceContext(DataSource dataSource, PublicTransactionRunner transactions) {

    public ArticlePersistenceContext {
        Objects.requireNonNull(dataSource);
        Objects.requireNonNull(transactions);
    }
}
