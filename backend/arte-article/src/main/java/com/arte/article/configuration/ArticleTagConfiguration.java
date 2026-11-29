package com.arte.article.configuration;

import org.springframework.core.env.Environment;

/**
 * 文章公共标签与字典投影的启用条件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
public final class ArticleTagConfiguration {

    private ArticleTagConfiguration() {}

    public static boolean enabled(Environment environment) {
        return environment.getProperty("arte.article.organization.enabled", Boolean.class, false);
    }
}
