package com.arte.article.infrastructure;

import com.arte.core.spi.platform.SynchronousTransactionRunner;

import java.util.Objects;

/**
 * Shares a SQL session and transaction boundary across the synchronous article stores.
 */
public record ArticlePersistenceContext(ArticleSql sql, SynchronousTransactionRunner transactions) {
    public ArticlePersistenceContext {
        Objects.requireNonNull(sql);
        Objects.requireNonNull(transactions);
    }
}
