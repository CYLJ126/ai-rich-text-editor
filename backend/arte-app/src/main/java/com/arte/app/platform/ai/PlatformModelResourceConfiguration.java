package com.arte.app.platform.ai;

import com.arte.ainew.spi.model.ModelResourceStore;
import com.arte.ainew.spi.model.ModelSharingStore;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 内部管理闭环装配；领域提供者只依赖原始 Store，避免与公共授权图形成依赖环。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/30 22:40 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "platform.identity.enabled", "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
public class PlatformModelResourceConfiguration {

    @Bean
    ModelResourceAccessAdapter modelResourceAccessAdapter(ModelResourceStore store,
                                                          @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions,
                                                          ObjectProvider<ModelSharingStore> sharing) {
        ModelResourceAccessAdapter adapter = new ModelResourceAccessAdapter(store, transactions);
        adapter.sharing(sharing.getIfAvailable());
        return adapter;
    }
}
