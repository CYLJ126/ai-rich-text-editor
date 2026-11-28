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
    PlatformModelDraftMapper platformModelDraftMapper(PlatformFixtureSql sql) {
        return new PlatformModelDraftMapper(sql);
    }

    @Bean
    PlatformModelSharingMapper platformModelSharingMapper(PlatformFixtureSql sql) {
        return new PlatformModelSharingMapper(sql);
    }

    @Bean
    PlatformModelPublicationMapper platformModelPublicationMapper(PlatformFixtureSql sql) {
        return new PlatformModelPublicationMapper(sql);
    }

    @Bean
    PlatformModelAclScopeMapper platformModelAclScopeMapper(PlatformFixtureSql sql) {
        return new PlatformModelAclScopeMapper(sql);
    }

    @Bean
    PlatformModelResourceMapper platformModelResourceMapper(PlatformFixtureSql sql) {
        return new PlatformModelResourceMapper(sql);
    }

    @Bean
    PlatformResourceAclMapper platformResourceAclMapper(PlatformFixtureSql sql) {
        return new PlatformResourceAclMapper(sql);
    }

    @Bean
    PlatformPersonalPolicyTemplateMapper platformPersonalPolicyTemplateMapper(PlatformFixtureSql sql) {
        return new PlatformPersonalPolicyTemplateMapper(sql);
    }

    @Bean
    public PlatformAiControlMapper platformAiControlMapper(PlatformFixtureSql sql) {
        return new PlatformAiControlMapper(sql);
    }

    @Bean
    PlatformTenantMapper platformTenantMapper(PlatformFixtureSql sql) {
        return new PlatformTenantMapper(sql);
    }

    @Bean
    PlatformWorkspaceMapper platformWorkspaceMapper(PlatformFixtureSql sql) {
        return new PlatformWorkspaceMapper(sql);
    }

    @Bean
    PlatformTenantMemberMapper platformTenantMemberMapper(PlatformFixtureSql sql) {
        return new PlatformTenantMemberMapper(sql);
    }

    @Bean
    PlatformWorkspaceMemberMapper platformWorkspaceMemberMapper(PlatformFixtureSql sql) {
        return new PlatformWorkspaceMemberMapper(sql);
    }

    @Bean
    PlatformTenantPolicyMapper platformTenantPolicyMapper(PlatformFixtureSql sql) {
        return new PlatformTenantPolicyMapper(sql);
    }

    @Bean
    PlatformWorkspacePolicyMapper platformWorkspacePolicyMapper(PlatformFixtureSql sql) {
        return new PlatformWorkspacePolicyMapper(sql);
    }

    @Bean
    PlatformWorkspacePreferenceMapper platformWorkspacePreferenceMapper(PlatformFixtureSql sql) {
        return new PlatformWorkspacePreferenceMapper(sql);
    }

    @Bean
    PlatformCommandMapper platformCommandMapper(PlatformFixtureSql sql) {
        return new PlatformCommandMapper(sql);
    }

    @Bean
    PlatformOutboxMapper platformOutboxMapper(PlatformFixtureSql sql) {
        return new PlatformOutboxMapper(sql);
    }

    @Bean
    PlatformAuditMapper platformAuditMapper(PlatformFixtureSql sql) {
        return new PlatformAuditMapper(sql);
    }
}
