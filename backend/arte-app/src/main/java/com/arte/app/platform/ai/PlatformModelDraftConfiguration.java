package com.arte.app.platform.ai;

import com.arte.ainew.config.NewAiHttpProperties;
import com.arte.ainew.infrastructure.http.HttpEgressPolicy;
import com.arte.ainew.infrastructure.http.HttpModelConnectionValidator;
import com.arte.ainew.spi.auth.AiControlConfigurationSource;
import com.arte.ainew.spi.model.ModelConnectionTemplates;
import com.arte.ainew.spi.model.ModelConnectionValidator;
import com.arte.ainew.spi.model.ModelCredentialCipher;
import com.arte.ainew.spi.model.ModelDraftStore;
import com.arte.ainew.spi.model.ReviewedModelPlanSource;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.mapper.PlatformModelDraftMapper;
import com.arte.app.platform.persistence.mapper.PlatformModelResourceMapper;
import com.arte.app.service.platform.ModelDraftStoreServiceImpl;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.spi.workspace.PolicyStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte", name = {"ai-new-model-management.enabled", "ai-new.enabled", "platform.identity.enabled", "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
@EnableConfigurationProperties({ModelManagementProperties.class, NewAiHttpProperties.class})
public class PlatformModelDraftConfiguration {

    @Bean
    @ConditionalOnMissingBean(R2dbcModelAclOperations.class)
    ModelDraftStore modelDraftStore(PlatformModelDraftMapper mapper, PlatformModelResourceMapper resources,
                                    @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx, PlatformJson json) {
        return new ModelDraftStoreServiceImpl(resources, mapper, tx, json);
    }

    @Bean
    ModelCredentialCipher modelCredentialCipher(ModelManagementProperties properties) {
        return new Sm4ModelCredentialCipher(properties);
    }

    @Bean
    @ConditionalOnMissingBean(R2dbcModelAclOperations.class)
    ModelConnectionTemplates modelConnectionTemplates(AiControlConfigurationSource source, PolicyStore policies,
                                                      @Qualifier("newAiModelEgressPolicy") ObjectProvider<HttpEgressPolicy> egress) {
        return new ReviewedModelConnectionTemplates(source::definitions, policies,
                egress.getIfAvailable(() -> new HttpEgressPolicy(List::of)));
    }

    @Bean
    @ConditionalOnMissingBean(ModelConnectionValidator.class)
    ModelConnectionValidator modelConnectionValidator(NewAiHttpProperties properties,
                                                      ObjectProvider<R2dbcModelValidationService> validations,
                                                      @Qualifier("newAiModelEgressPolicy") ObjectProvider<HttpEgressPolicy> egress) {
        int capacity = Math.min(8, properties.model().connectionsPerPool());
        var validation = validations.getIfAvailable();
        return validation == null ? new HttpModelConnectionValidator(capacity, egress.getIfAvailable(() -> new HttpEgressPolicy(List::of)))
                : new HttpModelConnectionValidator(capacity, validation::networkOrigins);
    }

    @Bean
    @ConditionalOnMissingBean(R2dbcModelAclOperations.class)
    ReviewedModelPlanSource reviewedModelPlans(ObjectProvider<DatabaseAiControlService> control) {
        return () -> control.getObject().reviewedModelCatalog();
    }
}
