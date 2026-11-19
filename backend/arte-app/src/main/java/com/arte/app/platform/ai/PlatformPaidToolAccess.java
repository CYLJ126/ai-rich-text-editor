package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.discovery.StaticToolRegistry;
import com.arte.ainew.common.execution.ExecutionAuthorization;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.pojo.budget.BudgetDefinition;
import com.arte.ainew.pojo.control.PublishedAiDefinitions;
import com.arte.ainew.pojo.tool.ToolAdmissionInput;
import com.arte.ainew.pojo.tool.ToolBindingResolution;
import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.ainew.spi.adapter.PaidToolAdapter;
import com.arte.ainew.spi.auth.ToolAdmissionAccess;
import com.arte.ainew.spi.control.BudgetDefinitionProvider;
import com.arte.ainew.spi.control.PublishedAiCatalog;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 收费工具组合公共身份／空间门控及发布／预算端口，提交事务按同一物理事务再次核验。
 */
public final class PlatformPaidToolAccess {
    private final PlatformToolManagementAccess platform;
    private final StaticToolRegistry registry;
    private final PublishedAiCatalog published;
    private final BudgetDefinitionProvider budgets;
    private R2dbcToolUseAuthorization reactive;
    private R2dbcModelDispatchControl control;
    private R2dbcBudgetSettlementService accounts;

    public PlatformPaidToolAccess(PlatformToolManagementAccess platform, StaticToolRegistry registry,
                                  PublishedAiCatalog published, BudgetDefinitionProvider budgets) {
        this.platform = platform;
        this.registry = registry;
        this.published = published;
        this.budgets = budgets;
    }

    PlatformPaidToolAccess reactive(R2dbcToolUseAuthorization authorization, R2dbcModelDispatchControl control,
                                    R2dbcBudgetSettlementService accounts) {
        this.reactive = authorization;
        this.control = control;
        this.accounts = accounts;
        return this;
    }

    boolean supportsReactiveCharge(ExecutionContext context) {
        return reactive != null && control != null && accounts != null;
    }

    public Mono<ToolAdmissionAccess.Permit> authorize(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
        return Mono.defer(() -> {
            requireContract(input, context, binding);
            if (supportsReactiveCharge(context)) return authorizeReactive(input, context, binding);
            return platform.authorizeUse(context).flatMap(current -> {
                var scopes = new java.util.HashSet<>(context.authorization().scopes());
                scopes.retainAll(current.executionScopes());
                if (!scopes.containsAll(binding.tool().tool().risk().requiredScopes())) throw denied();
                return published.inSnapshot(context, definitions -> budgets.resolve(input.budgetRef(), context, BudgetDefinitionProvider.Operation.EXECUTE)
                        .map(budget -> {
                            requireDefinitions(input, binding, definitions, budget);
                            return (ToolAdmissionAccess.Permit) new ToolAdmissionAccess.Permit() {
                                public ExecutionAuthorization authorization() {
                                    return context.authorization().restrictTo(scopes);
                                }

                                public void requireInCurrentTransaction(ToolExecutionSnapshot actual) {
                                    current.requireInCurrentTransaction(actual.binding().tool().tool().risk().requiredScopes());
                                    requirePublishedBudget(actual, context);
                                }
                            };
                        }));
            });
        });
    }

    private Mono<ToolAdmissionAccess.Permit> authorizeReactive(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
        return reactive.beforeDeadline(context, () -> requirePaid(input, context, binding, true)).map(current -> {
            var scopes = new HashSet<>(context.authorization().scopes());
            scopes.retainAll(current);
            var authorization = context.authorization().restrictTo(scopes);
            return new ToolAdmissionAccess.Permit() {
                public ExecutionAuthorization authorization() {
                    return authorization;
                }

                public boolean supportsReactiveTransaction() {
                    return true;
                }

                public Mono<Void> requireInReactiveTransaction(ToolExecutionSnapshot actual) {
                    return Mono.defer(() -> {
                        requireContract(actual.input(), context, actual.binding());
                        if (!Objects.equals(actual.input().budgetRef(), actual.request().context().budgetRef())) throw denied();
                        // Run 写事务随后锁根和币种预算；账户与封锁检查留给派发，避免与 Run 持锁反序。
                        return requirePaid(actual.input(), context, actual.binding(), context.parentExecutionId() == null).then();
                    });
                }

                public void requireInCurrentTransaction(ToolExecutionSnapshot actual) {
                    platform.requireUseInCurrentTransaction(context, actual.binding().tool().tool().risk().requiredScopes());
                    requirePublishedBudget(actual, context);
                }
            };
        });
    }

    private void requirePublishedBudget(ToolExecutionSnapshot actual, ExecutionContext context) {
        requireContract(actual.input(), context, actual.binding());
        if (!Objects.equals(actual.input().budgetRef(), actual.request().context().budgetRef())) throw denied();
        published.inCurrentTransaction(context, latest -> {
            var budget = budgets.resolveInCurrentTransaction(actual.input().budgetRef(), context, BudgetDefinitionProvider.Operation.EXECUTE);
            requireDefinitions(actual.input(), actual.binding(), latest, budget);
            return null;
        });
    }

    private Mono<Set<String>> requirePaid(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding, boolean checkAccount) {
        var tool = binding.tool().tool();
        var charged = new ExecutionContext(context.executionId(), context.traceId(), context.authorization(),
                context.deadline(), context.parentExecutionId(), input.budgetRef(), context.releaseRef(), context.idempotencyKey());
        return reactive.require(context, tool.definition(), tool.risk().requiredScopes())
                .flatMap(scopes -> control.requireToolBudget(charged, tool.price()).flatMap(definition -> {
                    if (!checkAccount) return Mono.just(scopes);
                    return accounts.toolPriceBlocked(tool.price().rate()).flatMap(blocked -> blocked ? Mono.error(denied())
                                : accounts.lockAccount(definition.owner(), definition.budgetRef(),
                                        com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND))
                                .filter(account -> definition.limit().equals(account.limit()) && definition.rate().equals(account.rateVersion()))
                                .switchIfEmpty(Mono.error(PlatformPaidToolAccess::denied)).thenReturn(scopes);
                }))
                .onErrorMap(R2dbcBudgetSettlementService.Rejected.class, error -> denied())
                .onErrorMap(AdmissionException.class, error -> denied());
    }

    private void requireContract(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
        var adapter = registry.executor(binding.tool()).orElseThrow(PlatformPaidToolAccess::denied);
        if (binding.tool().tool().price() == null || input.budgetRef() == null || !binding.owner().equals(ExecutionOwners.from(context))
                || !(adapter instanceof PaidToolAdapter paid) || !paid.revision().equals(binding.tool())) throw denied();
        paid.requireCharge(input, context, binding);
    }

    private void requireDefinitions(ToolAdmissionInput input, ToolBindingResolution binding, PublishedAiDefinitions definitions, BudgetDefinition budget) {
        var price = binding.tool().tool().price();
        var rate = definitions.rate(price.rate()).orElseThrow(PlatformPaidToolAccess::denied);
        if (!budget.budgetRef().equals(input.budgetRef()) || !budget.owner().equals(binding.owner()) || !budget.rate().equals(price.rate())
                || !price.perCall().equals(rate.toolPerCall()) || !budget.limit().currency().equals(price.perCall().currency()))
            throw denied();
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Current paid tool access denied"); }
}
