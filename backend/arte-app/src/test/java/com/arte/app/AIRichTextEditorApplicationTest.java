package com.arte.app;

import com.alibaba.druid.pool.DruidDataSource;
import com.arte.app.config.DataSourceConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AIRichTextEditorApplicationTest {

    @Test
    void configuresOnlyTheAppDataSource() {
        new ApplicationContextRunner()
                .withUserConfiguration(DataSourceConfig.class, TestProperties.class)
                .withPropertyValues("spring.datasource.druid.app.url=jdbc:h2:mem:single-app-source")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(1, context.getBeansOfType(DataSource.class).size());
                    var app = context.getBean("appDataSource", DruidDataSource.class);
                    assertEquals("jdbc:h2:mem:single-app-source", app.getUrl());
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(DataSourceProperties.class)
    static class TestProperties {
    }
}
