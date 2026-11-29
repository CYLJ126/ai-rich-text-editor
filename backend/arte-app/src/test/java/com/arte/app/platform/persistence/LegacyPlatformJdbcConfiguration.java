package com.arte.app.platform.persistence;

import com.arte.app.platform.identity.RbacToolPermissionFixture;
import com.arte.app.platform.identity.RbacToolPermissionReader;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import javax.sql.DataSource;

/**
 * 平台 JDBC 事务和 Mapper 的对照测试装配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 21:26 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(PlatformFixtureSqlConfiguration.class)
class LegacyPlatformJdbcConfiguration {
    @Bean
    RbacToolPermissionReader.Factory fixtureToolPermissions() {
        return RbacToolPermissionFixture::reader;
    }

    @Bean
    JdbcPublicTransactionRunner platformTransactionRunner(
            @Qualifier("appDataSource") DataSource s) {
        // Deliberately no second default transaction-manager bean; physical app transactions join
        // by
        // datasource.
        return new JdbcPublicTransactionRunner(
                s, new DataSourceTransactionManager(s), 15);
    }

    @Bean(destroyMethod = "dispose")
    Scheduler platformPersistenceScheduler() {
        return Schedulers.newBoundedElastic(
                8, 128, "platform-persistence", 60, true);
    }

    @Bean
    PlatformPersistenceExecutor platformPersistenceExecutor(
            @Qualifier("platformPersistenceScheduler") Scheduler s, JdbcPublicTransactionRunner t) {
        return new PlatformPersistenceExecutor(s, t);
    }
}
