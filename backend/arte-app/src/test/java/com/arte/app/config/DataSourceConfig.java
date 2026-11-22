package com.arte.app.config;

import com.alibaba.druid.pool.DruidDataSource;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.support.JdbcTransactionManager;

import javax.sql.DataSource;

/**
 * 数据源配置
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/2/25 20:53 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
public class DataSourceConfig {

    @Bean(destroyMethod = "close")
    @ConfigurationProperties("spring.datasource.druid.app")
    public DruidDataSource appDataSource() {
        return new DruidDataSource();
    }

    @Bean
    @Primary
    JdbcTransactionManager transactionManager(DataSource appDataSource) {
        return new JdbcTransactionManager(appDataSource);
    }
}
