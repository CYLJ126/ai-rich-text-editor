package com.arte.app.platform.persistence;

import com.arte.app.platform.persistence.mapper.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;

import javax.sql.DataSource;

/** Wires the JDBC queries used by platform transaction comparison tests. */
@TestConfiguration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.platform.persistence", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(PlatformPersistenceProperties.class)
public class PlatformFixtureSqlConfiguration {

    @Bean
    PlatformFixtureSql platformFixtureSql(@Qualifier("appDataSource") DataSource source, PlatformPersistenceProperties properties) {
        return new PlatformFixtureSql(source, properties.queryTimeoutSeconds());
    }

    @Bean
    PlatformModelDraftQueries platformModelDraftQueries(PlatformFixtureSql sql) {
        return new PlatformModelDraftQueries(sql);
    }

    @Bean
    PlatformModelSharingQueries platformModelSharingQueries(PlatformFixtureSql sql) {
        return new PlatformModelSharingQueries(sql);
    }

    @Bean
    PlatformModelPublicationQueries platformModelPublicationQueries(PlatformFixtureSql sql) {
        return new PlatformModelPublicationQueries(sql);
    }

    @Bean
    PlatformModelAclScopeQueries platformModelAclScopeQueries(PlatformFixtureSql sql) {
        return new PlatformModelAclScopeQueries(sql);
    }

    @Bean
    PlatformModelResourceQueries platformModelResourceQueries(PlatformFixtureSql sql) {
        return new PlatformModelResourceQueries(sql);
    }

    @Bean
    PlatformResourceAclQueries platformResourceAclQueries(PlatformFixtureSql sql) {
        return new PlatformResourceAclQueries(sql);
    }

    @Bean
    PlatformPersonalPolicyTemplateQueries platformPersonalPolicyTemplateQueries(PlatformFixtureSql sql) {
        return new PlatformPersonalPolicyTemplateQueries(sql);
    }

    @Bean
    public PlatformAiControlQueries platformAiControlQueries(PlatformFixtureSql sql) {
        return new PlatformAiControlQueries(sql);
    }

    @Bean
    PlatformTenantQueries platformTenantQueries(PlatformFixtureSql sql) {
        return new PlatformTenantQueries(sql);
    }

    @Bean
    PlatformWorkspaceQueries platformWorkspaceQueries(PlatformFixtureSql sql) {
        return new PlatformWorkspaceQueries(sql);
    }

    @Bean
    PlatformTenantMemberQueries platformTenantMemberQueries(PlatformFixtureSql sql) {
        return new PlatformTenantMemberQueries(sql);
    }

    @Bean
    PlatformWorkspaceMemberQueries platformWorkspaceMemberQueries(PlatformFixtureSql sql) {
        return new PlatformWorkspaceMemberQueries(sql);
    }

    @Bean
    PlatformTenantPolicyQueries platformTenantPolicyQueries(PlatformFixtureSql sql) {
        return new PlatformTenantPolicyQueries(sql);
    }

    @Bean
    PlatformWorkspacePolicyQueries platformWorkspacePolicyQueries(PlatformFixtureSql sql) {
        return new PlatformWorkspacePolicyQueries(sql);
    }

    @Bean
    PlatformWorkspacePreferenceQueries platformWorkspacePreferenceQueries(PlatformFixtureSql sql) {
        return new PlatformWorkspacePreferenceQueries(sql);
    }

    @Bean
    PlatformCommandQueries platformCommandQueries(PlatformFixtureSql sql) {
        return new PlatformCommandQueries(sql);
    }

    @Bean
    PlatformOutboxQueries platformOutboxQueries(PlatformFixtureSql sql) {
        return new PlatformOutboxQueries(sql);
    }

    @Bean
    PlatformAuditQueries platformAuditQueries(PlatformFixtureSql sql) {
        return new PlatformAuditQueries(sql);
    }
}
