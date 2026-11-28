package com.arte.app.platform.ai;

import com.arte.ai.config.AiHttpProperties;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.infrastructure.http.HttpModelConnectionValidator;
import com.arte.ai.spi.model.ModelConnectionValidator;
import com.arte.ai.spi.model.ModelCredentialCipher;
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
@EnableConfigurationProperties({ModelManagementProperties.class, AiHttpProperties.class})
public class PlatformModelDraftConfiguration {

    @Bean
    ModelCredentialCipher modelCredentialCipher(ModelManagementProperties properties) {
        return new Sm4ModelCredentialCipher(properties);
    }

    @Bean
    @ConditionalOnMissingBean(ModelConnectionValidator.class)
    ModelConnectionValidator modelConnectionValidator(AiHttpProperties properties,
                                                      ObjectProvider<R2dbcModelValidationService> validations,
                                                      @Qualifier("aiModelEgressPolicy") ObjectProvider<HttpEgressPolicy> egress) {
        int capacity = Math.min(8, properties.model().connectionsPerPool());
        var validation = validations.getIfAvailable();
        return validation == null ? new HttpModelConnectionValidator(capacity, egress.getIfAvailable(() -> new HttpEgressPolicy(List::of)))
                : new HttpModelConnectionValidator(capacity, validation::networkOrigins);
    }
}
