package com.arte.ai.config;

import com.arte.ai.application.gateway.DefaultToolGateway;
import com.arte.ai.application.tool.binding.ToolBindingService;
import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.ai.application.tool.schema.ToolSchemaValidator;
import com.arte.ai.spi.auth.ToolExecutionAccess;
import com.arte.ai.spi.gateway.ToolGateway;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.ai.spi.persistence.ToolApprovalReadStore;
import com.arte.ai.spi.persistence.ToolCatalogStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;

/**
 * 宿主显式提供执行授权端口后才装配本地只读网关；只有管理能力的部署无需伪造允许执行的授权器。
 * 不开启 TOOL 受理或 Worker；后续执行装配必须要求真实 ToolGateway，不能以缺失授权静默放行。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 15:21 ✾
 */
@AutoConfiguration(after = AiToolConfiguration.class)
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled"}, havingValue = "true")
@ConditionalOnBean(ToolExecutionAccess.class)
public class AiToolGatewayConfiguration {

    /**
     * 隔离同步适配入口、Schema 和结果编码；最多四线程、每线程 32 个排队任务，容器关闭时释放。
     */
    @Bean(name = "aiToolInvocationScheduler", destroyMethod = "dispose")
    Scheduler scheduler() {
        return Schedulers.newBoundedElastic(4, 32, "arte-ainew-tool-invoke");
    }

    /**
     * 构造零 SQL／零执行；注册网关不等于对外开放工具，调度容量和耐久受理仍由后续批次实现。
     */
    @Bean("aiToolGateway")
    ToolGateway gateway(ToolBindingService bindings, ToolCatalogStore catalog, StaticToolRegistry registry,
                        ToolExecutionAccess access, ExecutionRecordCodec codec,
                        @Qualifier("aiToolInvocationScheduler") Scheduler scheduler,
                        @Qualifier("aiClock") Clock clock, ObjectProvider<ToolApprovalReadStore> approvals) {
        return new DefaultToolGateway(bindings, catalog, registry, access, new ToolSchemaValidator(), codec, scheduler, clock,
                call -> {
                    var store = approvals.getIfAvailable();
                    return store == null ? reactor.core.publisher.Mono.error(new org.springframework.security.access.AccessDeniedException("Approval store unavailable"))
                            : store.requireApproved(call);
                });
    }
}
