package com.arte.app.platform.identity;

import com.arte.app.platform.fixture.FixtureDatabase;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;


@TestConfiguration(proxyBeanMethods = false)
public class RbacAccountTestConfiguration {
    @Bean("identityAccountQueries")
    public R2dbcTestAccounts accountQueries(@Qualifier("platformFixtureDatabase") FixtureDatabase source) {
        return new R2dbcTestAccounts(source);
    }
}
