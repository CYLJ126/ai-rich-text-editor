package com.arte.app.platform.ai;

import com.arte.ai.config.AiProperties;
import com.arte.ai.spi.model.ModelSharingStore;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.mapper.PlatformModelResourceQueries;
import com.arte.app.platform.persistence.mapper.PlatformModelSharingQueries;
import com.arte.app.service.platform.ModelSharingStoreServiceImpl;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.core.env.Environment;

/**
 * 显式开启租户模型共享；不开启时不读取新表、不改变旧个人模型。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/01 19:25 ✾
 */
@TestConfiguration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.ai-model-sharing", name = "enabled", havingValue = "true")
public class PlatformModelSharingConfiguration {

    @Bean
    ModelSharingStore modelSharingStore(PlatformModelResourceQueries resources, PlatformModelSharingQueries mapper,
                                        @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx, PlatformJson json,
                                        AiProperties properties, Environment environment) {
        if (!environment.getProperty("arte.ai-model-publication.enabled", Boolean.class, false)) {
            throw new IllegalStateException("Tenant models require DATABASE and enabled model publication");
        }
        return new ModelSharingStoreServiceImpl(resources, mapper, tx, json);
    }

}
