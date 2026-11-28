package com.arte.app.platform.identity;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import javax.sql.DataSource;

@TestConfiguration(proxyBeanMethods = false)
public class RbacAccountTestConfiguration {
    @Bean("identityAccountQueries")
    public JdbcTestAccounts accountQueries(@Qualifier("appDataSource") DataSource source) {
        return new JdbcTestAccounts(source);
    }
}
