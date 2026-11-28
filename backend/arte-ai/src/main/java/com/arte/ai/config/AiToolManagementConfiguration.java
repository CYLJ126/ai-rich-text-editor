package com.arte.ai.config;

import com.arte.ai.application.tool.binding.ToolBindingService;
import com.arte.ai.application.tool.chat.ToolSetService;
import com.arte.ai.application.tool.discovery.StaticToolDiscovery;
import com.arte.ai.application.tool.management.ToolManagementService;
import com.arte.ai.application.tool.release.StaticToolPublicationValidator;
import com.arte.ai.application.tool.release.ToolReleaseService;
import com.arte.ai.spi.persistence.ToolBindingStore;
import com.arte.ai.spi.persistence.ToolCatalogStore;
import com.arte.ai.spi.persistence.ToolDiscoveryManagementStore;
import com.arte.ai.spi.persistence.ToolReleaseStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import reactor.core.scheduler.Scheduler;

/**
 * 已有内部能力的管理用例装配；不触发 SQL、发现、发布或执行，HTTP 必须另外具备宿主授权端口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 12:52 ✾
 */
@AutoConfiguration(after = AiToolConfiguration.class)
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public class AiToolManagementConfiguration {

    /**
     * S4-01 内部集合准备；不注册聊天入口，不启动编排或执行。
     */
    @Bean
    ToolSetService toolSetService(ToolBindingService bindings, ToolCatalogStore catalog,
                                  @Qualifier("aiToolDiscoveryScheduler") Scheduler scheduler,
                                  AiToolProperties properties) {
        return new ToolSetService(bindings, catalog, scheduler, properties.discovery().sourceTimeout());
    }

    @Bean
    ToolManagementService toolManagementService(ToolCatalogStore catalog, ToolReleaseStore releases, ToolBindingStore bindings,
                                                ToolReleaseService releaseService, ToolBindingService bindingService, StaticToolPublicationValidator validator,
                                                StaticToolDiscovery discovery, ToolDiscoveryManagementStore discoveryStore) {
        return new ToolManagementService(catalog, releases, bindings, releaseService, bindingService, validator, discovery, discoveryStore);
    }
}
