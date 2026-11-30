package com.arte.app.platform.persistence;

import com.arte.app.platform.fixture.FixtureDatabase;
import com.arte.app.platform.persistence.mapper.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;


/**
 * Wires the R2DBC queries used by platform transaction comparison tests.
 */
@TestConfiguration(proxyBeanMethods = false)
public class PlatformFixtureSqlConfiguration {

    @Bean
    PlatformFixtureSql platformFixtureSql(@Qualifier("platformFixtureDatabase") FixtureDatabase source) {
        return new PlatformFixtureSql(source);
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
