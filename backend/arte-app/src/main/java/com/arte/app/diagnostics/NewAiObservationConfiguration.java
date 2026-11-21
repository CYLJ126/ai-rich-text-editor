package com.arte.app.diagnostics;

import com.arte.core.diagnostics.ObservedScheduler;
import com.arte.core.diagnostics.RequestObservation;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import reactor.core.scheduler.Scheduler;

/**
 * 新 AI HTTP 请求诊断配置，统一接入请求、数据库和调度器指标。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/14 09:41 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.observability.ai-http", name = "enabled", havingValue = "true", matchIfMissing = true)
public class NewAiObservationConfiguration {

    @PostConstruct
    void install() {
        RequestObservation.installReactorPropagation();
    }

    @PreDestroy
    void remove() {
        RequestObservation.removeReactorPropagation();
    }

    /**
     * 注册新 AI 请求观察过滤器，在认证前开始计时，覆盖异步及错误派发。
     */
    @Bean
    FilterRegistrationBean<NewAiHttpObservationFilter> newAiHttpObservationFilter() {
        var registration = new FilterRegistrationBean<>(new NewAiHttpObservationFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        registration.setAsyncSupported(true);
        registration.setDispatcherTypes(jakarta.servlet.DispatcherType.REQUEST, jakarta.servlet.DispatcherType.ASYNC, jakarta.servlet.DispatcherType.ERROR);
        registration.addUrlPatterns("/ai-new/*");
        return registration;
    }

    /**
     * 为 AI 调度器接入排队指标与 trace 传播。
     */
    @Bean
    static BeanPostProcessor newAiObservationInfrastructure() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(@NonNull Object bean, @NonNull String name) {
                if (bean instanceof Scheduler scheduler && "newAiPersistenceScheduler".equals(name))
                    return new ObservedScheduler(scheduler, name);
                return bean;
            }
        };
    }
}
