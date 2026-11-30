package com.arte.app.platform.persistence;

import com.arte.app.platform.fixture.FixtureDatabase;
import com.arte.app.platform.fixture.FixtureTransactionManager;
import com.arte.app.platform.identity.RbacToolPermissionFixture;
import com.arte.app.platform.identity.RbacToolPermissionReader;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;


/**
 * 平台同步事务和 SQL 映射的测试装配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 21:26 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(PlatformFixtureSqlConfiguration.class)
class LegacyPlatformFixtureConfiguration {
    @Bean
    RbacToolPermissionReader.Factory fixtureToolPermissions() {
        return RbacToolPermissionFixture::reader;
    }

    @Bean
    FixtureTransactionRunner platformTransactionRunner(
            @Qualifier("platformFixtureDatabase") FixtureDatabase s) {
        // Deliberately no second default transaction-manager bean; physical app transactions join
        // by
        // datasource.
        return new FixtureTransactionRunner(
                s, new FixtureTransactionManager(s), 15);
    }

    @Bean(destroyMethod = "dispose")
    Scheduler platformPersistenceScheduler() {
        return Schedulers.newBoundedElastic(
                8, 128, "platform-persistence", 60, true);
    }

    @Bean
    PlatformPersistenceExecutor platformPersistenceExecutor(
            @Qualifier("platformPersistenceScheduler") Scheduler s, FixtureTransactionRunner t) {
        return new PlatformPersistenceExecutor(s, t);
    }
}
