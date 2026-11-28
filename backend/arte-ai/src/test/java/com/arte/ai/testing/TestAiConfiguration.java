package com.arte.ai.testing;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.spi.auth.AiControlConfigurationSource;
import com.arte.ai.spi.auth.ExecutionAuthorizationResolver;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.util.List;

/**
 * 测试数据与部署参数的组合；仅在测试中提供内存受信来源。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/7 11:25 ✾
 */
public record TestAiConfiguration(boolean enabled, String dataSourceBean, String releaseRef,
                                  AiProperties.Persistence persistence, AiProperties.Limits limits,
                                  List<ControlConfiguration.Grant> grants, List<CapabilityDescriptor> capabilities,
                                  List<ResolvedBinding> bindings, List<ConnectionDefinition> connections,
                                  List<ControlConfiguration.Rate> rates, List<ControlConfiguration.Budget> budgets) {
    public TestAiConfiguration {
        dataSourceBean = dataSourceBean == null ? "appDataSource" : dataSourceBean;
        persistence = persistence == null ? new AiProperties.Persistence(4, 256) : persistence;
        limits = limits == null ? AiProperties.defaultLimits() : limits;
        grants = grants == null ? List.of() : List.copyOf(grants);
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        bindings = bindings == null ? List.of() : List.copyOf(bindings);
        connections = connections == null ? List.of() : List.copyOf(connections);
        rates = rates == null ? List.of() : List.copyOf(rates);
        budgets = budgets == null ? List.of() : List.copyOf(budgets);
    }

    public static com.arte.ai.config.AiExecutionProperties.DispatchLimits noDispatchLimit() {
        return new com.arte.ai.config.AiExecutionProperties.DispatchLimits(false, 0, 0, 0, 0, 0, 0, 0, 0, null);
    }

    public AiProperties deployment() {
        return new AiProperties(enabled, dataSourceBean, releaseRef, persistence, limits);
    }

    public ControlConfiguration snapshot() {
        return new ControlConfiguration(enabled, releaseRef == null ? "test-release" : releaseRef, limits,
                grants, capabilities, bindings, connections, rates, budgets);
    }

    private static final java.util.Map<TestAiConfiguration, AiControlConfigurationSource> SOURCES = new java.util.IdentityHashMap<>();
    private static final java.util.Map<TestAiConfiguration, ExecutionAuthorizationResolver> CHECKS = new java.util.IdentityHashMap<>();

    public synchronized AiControlConfigurationSource source(ExecutionAuthorizationResolver resolver) {
        synchronized (SOURCES) {
            CHECKS.put(this, resolver);
            return source();
        }
    }

    public AiControlConfigurationSource source() {
        synchronized (SOURCES) {
            return SOURCES.computeIfAbsent(this, ignored -> createSource());
        }
    }

    private AiControlConfigurationSource createSource() {
        return new AiControlConfigurationSource() {
            public ControlConfiguration configuration(ExecutionContext context) {
                return configurationReactive(context, Schedulers.immediate()).block();
            }

            @Override
            public Mono<ControlConfiguration> configurationReactive(ExecutionContext context, Scheduler legacyScheduler) {
                return Mono.defer(() -> {
                    ExecutionAuthorizationResolver check;
                    synchronized (SOURCES) {
                        check = CHECKS.get(TestAiConfiguration.this);
                    }
                    if (check == null) check = new TestAuthorizationResolver(TestAiConfiguration.this);
                    var original = context.authorization();
                    return check.resolve(original.principal().subjectName(), original.tenantId(), original.workspaceId(), original.scopes())
                            .filter(original::equals)
                            .switchIfEmpty(Mono.error(() ->
                                    new AccessDeniedException("Test source authorization changed")))
                            .map(current -> snapshot());
                });
            }

            @Override
            public Mono<PreparedConfiguration> prepareConfigurationReactive(ExecutionContext context, Scheduler legacyScheduler) {
                return configurationReactive(context, legacyScheduler).map(configuration -> new PreparedConfiguration(configuration, null));
            }

            @Override
            public Mono<PreparedConfiguration> revalidateReactive(ExecutionContext context, PreparedConfiguration prepared,
                                                                                        Scheduler legacyScheduler) {
                return prepareConfigurationReactive(context, legacyScheduler);
            }

            public ControlConfiguration configurationInCurrentTransaction(ExecutionContext context) {
                return configuration(context);
            }

            public ControlConfiguration definitions() {
                return snapshot();
            }

            public ControlConfiguration.Grant grant(ExecutionContext context) {
                configuration(context);
                return matchingGrant(context);
            }

            @Override
            public Mono<ControlConfiguration.Grant> grantReactive(ExecutionContext context, Scheduler legacyScheduler) {
                return configurationReactive(context, legacyScheduler).map(configuration -> matchingGrant(context));
            }

            private ControlConfiguration.Grant matchingGrant(ExecutionContext context) {
                return grants.stream().filter(g -> g.subjectName().equals(context.authorization().principal().subjectName())
                        && g.tenantId().equals(context.authorization().tenantId()) && g.workspaceId().equals(context.authorization().workspaceId())).findFirst().orElseThrow();
            }
        };
    }
}
