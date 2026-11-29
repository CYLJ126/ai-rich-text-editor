package com.arte.app.platform.ai;

import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.ai.spi.persistence.ExecutionReadStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public class PlatformModelPublicationConfiguration {

    @Bean
    @ConditionalOnBean(R2dbcModelPublicationCommands.class)
    ModelPublicationCredentialResolver modelPublicationCredentialResolver(ExecutionReadStore executions,
                                                                          ModelCredentialCipher cipher,
                                                                          R2dbcGenerationDispatchAuthorization authority,
                                                                          PublicTransactionRunner transactions,
                                                                          @Qualifier("platformWorkspaceClock") Clock clock) {
        return new ModelPublicationCredentialResolver(executions, cipher, authority, transactions, clock);
    }
}
