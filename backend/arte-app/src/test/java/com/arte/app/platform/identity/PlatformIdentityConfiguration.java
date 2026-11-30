package com.arte.app.platform.identity;

import com.arte.app.platform.fixture.FixtureDatabase;
import com.arte.app.platform.fixture.FixtureTransactionManager;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;

/**
 * 同步身份映射测试装配
 * <p>
 * 不执行 DDL、不替换现有登录或 AI 默认授权 Bean。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 13:35 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
public class PlatformIdentityConfiguration {

    @Bean
    R2dbcPrincipalIdentityFixture principalIdentityStore(@Qualifier("platformFixtureDatabase") FixtureDatabase dataSource, RbacAccountReader accounts) {
        return new R2dbcPrincipalIdentityFixture(dataSource, accounts);
    }

    @Bean
    RbacIdentityProvider platformIdentityProvider(@Qualifier("platformFixtureDatabase") FixtureDatabase dataSource, RbacAccountReader accounts,
                                                  R2dbcPrincipalIdentityFixture identities) {
        // 不注册第二个默认事务管理器，避免改变旧 @Transactional 的选取行为。
        var template = new TransactionTemplate(new FixtureTransactionManager(dataSource));
        return new RbacIdentityProvider(accounts, identities, template, Clock.systemUTC());
    }

}
