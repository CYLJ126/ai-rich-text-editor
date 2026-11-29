package com.arte.app.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * 统一文章 MCP 工具和 Spring AI 服务端的启用条件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 03:19 ✾
 */
public class ArticleMcpEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER + 1;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        boolean enabled = "true".equalsIgnoreCase(environment.getProperty("arte.article.mcp.enabled"))
                && "true".equalsIgnoreCase(environment.getProperty("arte.article.writing.enabled"))
                && "true".equalsIgnoreCase(environment.getProperty("arte.ai.enabled"));
        environment.getPropertySources().addFirst(new MapPropertySource("articleMcp",
                Map.of("spring.ai.mcp.server.enabled", enabled)));
    }
}
