package com.arte.app.platform.ai;

import com.arte.ai.spi.model.ModelResourceStore;
import com.arte.ai.spi.model.ModelSharingStore;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * 模型资源描述的对照测试装配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/30 22:40 ✾
 */
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public class PlatformModelResourceConfiguration {

    @Bean
    ModelResourceAccessAdapter modelResourceAccessAdapter(ModelResourceStore store,
                                                          @Qualifier("platformTransactionRunner") SynchronousTransactionRunner transactions,
                                                          ObjectProvider<ModelSharingStore> sharing) {
        ModelResourceAccessAdapter adapter = new ModelResourceAccessAdapter(store, transactions);
        adapter.sharing(sharing.getIfAvailable());
        return adapter;
    }
}
