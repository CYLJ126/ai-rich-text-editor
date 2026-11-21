package com.arte.app.platform.ai;

import com.arte.ainew.spi.model.ModelResourceStore;
import com.arte.ainew.spi.model.ModelSharingStore;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * 模型资源描述的 JDBC 对照装配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/30 22:40 ✾
 */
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
