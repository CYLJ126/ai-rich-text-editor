package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.discovery.StaticToolRegistry;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.config.NewAiToolApprovalProperties;
import com.arte.ainew.infrastructure.http.HttpHealthToolAdapter;
import com.arte.ainew.infrastructure.http.McpHealthToolAdapter;
import com.arte.ainew.infrastructure.http.ModelScopeBingToolAdapter;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.spi.auth.ToolApprovalAccess;
import com.arte.ainew.spi.auth.ToolChatAccess;
import com.arte.ainew.spi.auth.ToolInvocationAccess;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolApprovalStore;
import com.arte.app.platform.ai.tool.*;
import com.arte.app.platform.article.R2dbcArticleRevisionCommands;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceWriteService;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.workspace.WorkspaceService;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.workspace.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Clock;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 正式应用的静态工具目录与执行授权装配；不开启功能开关，不自动发布、建绑或授予角色。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/19 11:18 ✾
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({NewAiToolApprovalProperties.class, LocalToolWriteProperties.class})
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public class PlatformToolExecutionConfiguration {
    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-new-tool-chat", name = "enabled", havingValue = "true")
    ToolChatAccess toolChatAccess(PlatformToolManagementAccess platform, ToolInvocationAccess controls,
                                 ObjectProvider<R2dbcToolUseAuthorization> reactiveTools) {
        var reactive = reactiveTools.getIfAvailable();
        var scopes = Set.of("ai:invoke");
        return (current, cancelling) -> {
            if (cancelling) {
                return controls.authorizeOwner(ExecutionOwners.from(current), current, ToolInvocationAccess.Operation.CANCEL)
                        .map(permit -> toolChatPermit(current, permit::requireInCurrentTransaction,
                                permit.supportsReactiveTransaction() ? permit::requireInReactiveTransaction : null));
            }
            if (reactive != null) {
                return reactive.authorize(current, null, scopes).map(ignored -> toolChatPermit(current,
                        null, () -> reactive.require(current, null, scopes).then()));
            }
            return platform.authorizeUse(current).map(permit -> toolChatPermit(current,
                    () -> permit.requireInCurrentTransaction(scopes), null));
        };
    }

    private static ToolChatAccess.Permit toolChatPermit(ExecutionContext current, Runnable synchronous, Supplier<Mono<Void>> reactive) {
        return new ToolChatAccess.Permit() {
            private void requireOwner(ToolChatRunSnapshot snapshot) {
                if (!ExecutionOwners.from(current).equals(ExecutionOwners.from(snapshot.context()))
                        || !current.authorization().principal().equals(snapshot.context().authorization().principal())) {
                    throw new AccessDeniedException("Tool chat owner mismatch");
                }
            }

            @Override
            public void requireInCurrentTransaction(ToolChatRunSnapshot snapshot) {
                requireOwner(snapshot);
                if (synchronous == null) throw new AccessDeniedException("Tool chat requires a reactive transaction");
                synchronous.run();
            }

            @Override
            public boolean supportsReactiveTransaction() {
                return reactive != null;
            }

            @Override
            public Mono<Void> requireInReactiveTransaction(ToolChatRunSnapshot snapshot) {
                return Mono.defer(() -> {
                    requireOwner(snapshot);
                    return reactive == null ? ToolChatAccess.Permit.super.requireInReactiveTransaction(snapshot) : reactive.get();
                });
            }
        };
    }

    @Bean
    LocalTextTools localTextTools(@Qualifier("newAiClock") Clock clock) {
        return new LocalTextTools(clock);
    }

    @Bean
    @ConditionalOnProperty(name = {"arte.article.local-edit-tool.enabled", "arte.article.ai-writing.enabled",
            "arte.article.ai-context.enabled", "arte.ai-new-execution.enabled"}, havingValue = "true")
    LocalArticleEditTool localArticleEditTool(R2dbcArticleRevisionCommands revisions, @Qualifier("newAiClock") Clock clock) {
        return new LocalArticleEditTool(revisions, clock);
    }

    @Bean
    LocalWorkspaceTools localWorkspaceTools(LocalToolWriteProperties properties, ObjectProvider<WorkspaceService> workspaces,
                                           ObjectProvider<PlatformToolManagementAccess> platform, ObjectProvider<RbacIdentityProvider> identities,
                                           @Qualifier("platformAuthorizationService") ObjectProvider<AuthorizationService> authorization,
                                           @Qualifier("platformTransactionRunner") ObjectProvider<JdbcTransactionRunner> transactions,
                                           ObjectProvider<TenantStore> tenants, ObjectProvider<WorkspaceStore> spaces,
                                           ObjectProvider<TenantMembershipStore> tenantMembers, ObjectProvider<WorkspaceMembershipStore> workspaceMembers,
                                           ObjectProvider<PreferenceStore> preferences, ObjectProvider<ToolApprovalStore> approvals,
                                           ExecutionRecordCodec codec, @Qualifier("newAiClock") Clock clock,
                                           ObjectProvider<PublicTransactionRunner> reactiveTransactions,
                                           ObjectProvider<R2dbcToolDispatchPreparation> dispatch,
                                           ObjectProvider<R2dbcToolUseAuthorization> toolAccess,
                                           ObjectProvider<R2dbcToolBindingCurrentReader> bindings,
                                           ObjectProvider<R2dbcWorkspaceWriteService> workspaceWrites) {
        var dispatchPreparation = dispatch.getIfAvailable();
        if (dispatchPreparation != null) {
            return new LocalWorkspaceTools(properties, codec, reactiveWorkspaceToolWrite(reactiveTransactions.getObject(),
                    dispatchPreparation, toolAccess.getObject(), bindings.getObject(), workspaceWrites.getObject()));
        }
        var legacyWorkspace = workspaces.getIfAvailable();
        if (legacyWorkspace == null) {
            return new LocalWorkspaceTools(properties, codec, (call, command, result) ->
                    Mono.error(new AccessDeniedException("Reactive workspace write authority is unavailable")));
        }
        var tx = transactions.getObject();
        return new LocalWorkspaceTools(properties, legacyWorkspace, platform.getObject(), identities.getObject(), authorization.getObject(),
                new WorkspaceGovernanceLocks(tx, tenants.getObject(), spaces.getObject(), tenantMembers.getObject(),
                        workspaceMembers.getObject(), preferences.getObject()), tx, approvals, codec, clock);
    }

    static LocalWorkspaceTools.ReactiveWrite reactiveWorkspaceToolWrite(PublicTransactionRunner transactions, R2dbcToolDispatchPreparation dispatch,
            R2dbcToolUseAuthorization authorization, R2dbcToolBindingCurrentReader bindings, R2dbcWorkspaceWriteService workspaces) {
        return (call, command, result) -> transactions.required(() -> {
            var context = call.runtime().execution();
            var owner = ExecutionOwners.from(call.request().context());
            return dispatch.lockApprovedWrite(call)
                    .then(Mono.defer(() -> authorization.require(context, LocalWorkspaceTools.TOOL, Set.of(com.arte.ainew.application.auth.AdmissionAuthorization.INVOKE))))
                    .then(Mono.defer(() -> bindings.fixedInCurrentTransaction(owner, call.request().binding())))
                    .filter(fixed -> fixed.successful() && fixed.value().resolvedBinding().equals(call.binding()))
                    .switchIfEmpty(Mono.error(() -> R2dbcBudgetSettlementService.rejected(
                            com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE)))
                    .then(Mono.defer(() -> workspaces.renameFromExecution(context, command)))
                    .map(result)
                    .flatMap(value -> dispatch.requireWriteLive(call).thenReturn(value));
        });
    }

    /**
     * 历史 v1 的收尾查询独立登记，不改变已发布的执行契约，也不依赖当前写开关或原用户权限。
     */
    @Bean
    LocalWorkspaceOutcomeQuery localWorkspaceOutcomeQuery(LocalWorkspaceTools contract,
                                                          ObjectProvider<com.arte.core.spi.platform.CommandReceiptStore> receipts,
                                                          ObjectProvider<com.arte.ainew.spi.persistence.ToolOutcomeStore> outcomes,
                                                          ObjectProvider<R2dbcToolOutcomeEvidenceStore> reactiveOutcomes,
                                                          ObjectProvider<R2dbcCommandReceiptStore> reactiveReceipts) {
        return new LocalWorkspaceOutcomeQuery(contract, receipts.getIfAvailable(), outcomes, reactiveOutcomes, reactiveReceipts);
    }

    @Bean
    @Primary
    ToolUsagePolicy platformToolUsagePolicy(LocalTextTools text, LocalWorkspaceTools writes, ObjectProvider<HttpHealthToolAdapter> http,
                                            ObjectProvider<McpHealthToolAdapter> mcp, ObjectProvider<ModelScopeBingToolAdapter> bing,
                                            ObjectProvider<LocalArticleEditTool> articleEdit) {
        return new ToolUsagePolicy() {
            public void requireFree(com.arte.ainew.pojo.tool.ToolAdmissionInput input, com.arte.ainew.pojo.tool.ToolBindingResolution binding) {
                if (binding.tool().target() instanceof com.arte.ainew.pojo.control.ExecutionTarget.Remote) {
                    if (binding.tool().mcp()) {
                        var bingAdapter = bing.getIfAvailable();
                        if (bingAdapter != null
                                && binding.tool().tool().definition().equals(
                                bingAdapter.revision().tool().definition())) {
                            bingAdapter.requireFree(input, binding);
                            return;
                        }
                        var healthAdapter = mcp.getIfAvailable();
                        if (healthAdapter != null
                                && binding.tool().tool().definition().equals(
                                healthAdapter.revision().tool().definition())) {
                            healthAdapter.requireFree(input, binding);
                            return;
                        }
                        throw new org.springframework.security.access.AccessDeniedException(
                                "MCP tool is not covered by the reviewed free policy");
                    }
                    var remote = http.getIfAvailable();
                    if (remote == null)
                        throw new org.springframework.security.access.AccessDeniedException("HTTP tool disabled");
                    remote.requireFree(input, binding);
                } else if (binding.tool().tool().definition().equals(LocalWorkspaceTools.TOOL))
                    writes.requireFree(input, binding);
                else if (binding.tool().tool().definition().equals(LocalArticleEditTool.TOOL)) {
                    LocalArticleEditTool article = articleEdit.getIfAvailable();
                    if (article == null) {
                        throw new org.springframework.security.access.AccessDeniedException("Article edit tool disabled");
                    }
                    article.requireFree(input, binding);
                }
                else text.requireFree(input, binding);
            }

            public void requireResource(com.arte.ainew.pojo.tool.ToolAdmissionInput input, com.arte.ainew.common.execution.ExecutionContext context,
                                        com.arte.ainew.pojo.tool.ToolBindingResolution binding) {
                if (binding.tool().tool().definition().equals(LocalWorkspaceTools.TOOL))
                    writes.requireResource(input, context, binding);
            }
        };
    }

    @Bean
    StaticToolRegistry staticToolRegistry(LocalTextTools tools, LocalWorkspaceTools writes, LocalToolWriteProperties properties,
                                          ObjectProvider<HttpHealthToolAdapter> http,
                                          ObjectProvider<McpHealthToolAdapter> mcp,
                                          ObjectProvider<ModelScopeBingToolAdapter> bing,
                                          ObjectProvider<LocalArticleEditTool> articleEdit) {
        var registrations = new java.util.ArrayList<>(tools.registry().registrations());
        if (properties.enabled()) registrations.add(writes.registration());
        http.ifAvailable(remote -> registrations.add(remote.registration()));
        mcp.ifAvailable(remote -> registrations.add(remote.registration()));
        bing.ifAvailable(remote -> registrations.add(remote.registration()));
        articleEdit.ifAvailable(tool -> registrations.add(tool.registration()));
        return new StaticToolRegistry(registrations);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-new-tool-billing", name = "enabled", havingValue = "true")
    PlatformPaidToolAccess paidToolAccess(PlatformToolManagementAccess platform, StaticToolRegistry registry,
                                          com.arte.ainew.spi.control.PublishedAiCatalog published,
                                          com.arte.ainew.spi.control.BudgetDefinitionProvider budgets,
                                          ObjectProvider<R2dbcToolUseAuthorization> authorization, ObjectProvider<R2dbcModelDispatchControl> control,
                                          ObjectProvider<R2dbcBudgetSettlementService> accounts) {
        return new PlatformPaidToolAccess(platform, registry, published, budgets)
                .reactive(authorization.getIfAvailable(), control.getIfAvailable(), accounts.getIfAvailable());
    }

    @Bean
    PlatformToolExecutionAccess toolExecutionAccess(PlatformToolManagementAccess platform, ToolUsagePolicy tools, ObjectProvider<PlatformPaidToolAccess> paid,
                                                      ObjectProvider<R2dbcToolUseAuthorization> reactive) {
        return new PlatformToolExecutionAccess(platform, tools, paid.getIfAvailable()).reactive(reactive.getIfAvailable());
    }

    @Bean
    ToolApprovalAccess toolApprovalAccess(ObjectProvider<PlatformToolManagementAccess> platform, ObjectProvider<RbacIdentityProvider> identities,
                                          @Qualifier("platformTransactionRunner") ObjectProvider<JdbcTransactionRunner> transactions,
                                          ObjectProvider<TenantStore> tenants, ObjectProvider<WorkspaceStore> workspaces,
                                          ObjectProvider<TenantMembershipStore> tenantMembers, ObjectProvider<WorkspaceMembershipStore> workspaceMembers,
                                          ObjectProvider<PreferenceStore> preferences,
                                          ToolUsagePolicy tools, NewAiToolApprovalProperties properties,
                                          @Qualifier("newAiPersistenceScheduler") ObjectProvider<Scheduler> scheduler, @Qualifier("newAiClock") Clock clock,
                                          ObjectProvider<R2dbcToolUseAuthorization> reactive) {
        var current = reactive.getIfAvailable();
        if (current != null) return new PlatformToolApprovalAccess(current, tools, properties);
        var tx = transactions.getObject();
        return new PlatformToolApprovalAccess(platform.getObject(), identities.getObject(),
                new WorkspaceGovernanceLocks(tx, tenants.getObject(), workspaces.getObject(), tenantMembers.getObject(),
                        workspaceMembers.getObject(), preferences.getObject()), tx, tools, properties, scheduler.getObject(), clock);
    }
}
