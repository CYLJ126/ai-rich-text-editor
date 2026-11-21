package com.arte.app.platform.ai;

import com.arte.ainew.infrastructure.http.HttpEgressPolicy;
import com.arte.ainew.spi.auth.AiControlConfigurationSource;
import com.arte.ainew.spi.model.ModelConnectionTemplates;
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
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;

import java.util.List;

/**
 * JDBC 模型草稿的对照测试装配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 22:07 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(PlatformModelDraftConfiguration.class)
@ConditionalOnProperty(prefix = "arte", name = {"ai-new-model-management.enabled", "ai-new.enabled", "platform.identity.enabled", "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
public class LegacyModelDraftConfiguration {

    @Bean
    ModelDraftStore modelDraftStore(PlatformModelDraftMapper mapper, PlatformModelResourceMapper resources,
                                    @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx, PlatformJson json) {
        return new ModelDraftStoreServiceImpl(resources, mapper, tx, json);
    }

    @Bean
    ModelConnectionTemplates modelConnectionTemplates(AiControlConfigurationSource source, PolicyStore policies,
                                                      @Qualifier("newAiModelEgressPolicy") ObjectProvider<HttpEgressPolicy> egress) {
        return new ReviewedModelConnectionTemplates(source::definitions, policies,
                egress.getIfAvailable(() -> new HttpEgressPolicy(List::of)));
    }

    @Bean
    ReviewedModelPlanSource reviewedModelPlans(ObjectProvider<DatabaseAiControlService> control) {
        return () -> control.getObject().reviewedModelCatalog();
    }
}
