package com.arte.app.platform.ai;

import com.arte.ainew.config.NewAiGenerationProperties;
import com.arte.ainew.infrastructure.http.EnvironmentCredentialResolver;
import com.arte.ainew.spi.model.ModelCredentialCipher;
import com.arte.ainew.spi.persistence.ExecutionReadStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * 资源发布及执行接线
 * <p>
 * 必须显式开启准备服务和 DATABASE 控制面，不替换唯一配置来源。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/31 20:55 ✾
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(NewAiGenerationProperties.class)
@ConditionalOnProperty(prefix = "arte.ai-new-model-publication", name = "enabled", havingValue = "true")
public class PlatformModelPublicationConfiguration {

    @Bean
    @ConditionalOnBean(R2dbcModelPublicationCommands.class)
    ModelPublicationCredentialResolver modelPublicationCredentialResolver(NewAiGenerationProperties generation, ExecutionReadStore executions,
                                                                          ModelCredentialCipher cipher,
                                                                          ObjectProvider<R2dbcGenerationDispatchAuthorization> authority,
                                                                          PublicTransactionRunner transactions,
                                                                          @Qualifier("platformWorkspaceClock") Clock clock) {
        return new ModelPublicationCredentialResolver(new EnvironmentCredentialResolver(generation.secrets()), () -> executions,
                cipher, authority.getIfAvailable(), transactions, clock);
    }
}
