package com.arte.app.platform.persistence;

import com.arte.ai.application.execution.InvocationDispatchWorker;
import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.tool.*;
import com.arte.app.platform.ai.AiControlData;
import com.arte.app.platform.ai.DatabaseAiControlService;
import com.arte.app.platform.ai.tool.LocalTextTools;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.time.Clock;
import java.time.Duration;
import java.util.*;

import com.arte.app.platform.persistence.ToolBillingTestData.Contract;

import static com.arte.app.platform.persistence.ToolBillingTestData.PRICE;
import static com.arte.app.platform.persistence.ToolBillingTestData.money;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 正式平台当前权限、目录批准、空间预算及公开 HTTP；计费适配只在测试显式登记。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/21 14:00 ✾
 */
class PlatformToolBillingIntegrationTest {

    @Configuration(proxyBeanMethods = false)
    static class Registration {
        @Bean
        Contract paidContract(LocalTextTools text) {
            return new Contract(text);
        }

        @Bean
        @Primary
        StaticToolRegistry paidRegistry(Contract contract) {
            return contract.registry();
        }
    }

    void prepareBudget(ToolAcceptanceRig rig, org.springframework.context.ApplicationContext c) {
        var db = c.getBean(DatabaseAiControlService.class);
        DatabaseAiTestCatalog.publish(db, c, rig.base.f.actor, rig.base.meta("import"));
        var old = db.catalog().catalog();
        var rates = new ArrayList<>(old.rates());
        rates.add(new ControlConfiguration.Rate(PRICE.rate(), null, null, PRICE.perCall()));
        var preset = new AiControlData.Preset(true, List.of(), List.of(new AiControlData.BudgetPreset(PRICE.rate(), money("10"))));
        db.publish(rig.base.f.actor, rig.base.meta("publish-tool-price"), 1, new AiControlData.Catalog(old.capabilities(), old.bindings(), old.connections(), rates, old.legacyGrants(), old.legacyBudgets(), preset, old.disabledConnections(), old.reviewedPlans()));
        var current = db.get(rig.base.f.actor, rig.scope);
        c.getBean(com.arte.app.platform.ai.WorkspaceAiGovernanceService.class).updateRules(rig.base.f.actor, rig.base.meta("approve-tool-budget"), rig.scope, current.workspaceVersion(), 0, preset.budgets());
        DatabaseAiTestCatalog.prepareWithAccounts(c, rig.base.f.actor, rig.scope);
    }

    String publishAndBind(ToolAcceptanceRig rig, ManagementHttpHarness client, Contract contract) throws Exception {
        var review = Map.of("examples", List.of(Map.of("input", Map.of("text", "abc"), "output", Map.of("codePoints", 3))), "riskEvidence", "Reviewed per-call price and trusted invoice; no external data", "minimumApproval", "NONE");
        rig.post(client, "tool/publishTool", Map.of("scope", rig.scope, "tool", contract.revision.tool().definition(), "expectedVersion", "0", "reason", "billing review", "review", review), "publish-paid", 200);
        return rig.post(client, "tool/prepareDefaultBinding", Map.of("scope", rig.scope, "tool", contract.revision.tool().definition(), "configuration", Map.of()), "bind-paid", 200).get("bindingId").asString();
    }

    @Test
    void billingFlagIsClosedForApprovedPaidTools() throws Exception {
        try (var rig = new ToolAcceptanceRig()) {
            var metadata = new Contract(new LocalTextTools(Clock.systemUTC()));
            rig.context().withUserConfiguration(Registration.class).withPropertyValues("arte.ai-execution.scheduling.tool-manifest=" + metadata.manifest()).run(c -> {
                assertNull(c.getStartupFailure());
                prepareBudget(rig, c);
                var client = rig.client(c);
                var binding = publishAndBind(rig, client, c.getBean(Contract.class));
                rig.post(client, "tool/previewInvocation", Map.of("scope", rig.scope, "input", Map.of("bindingId", binding, "arguments", Map.of("text", "abc"), "budgetRef", "unapproved")), null, 403);
                assertEquals(0, rig.base.f.jdbc.queryForObject("SELECT COUNT(*) FROM arte_ai_reservation", Integer.class));
            });
        }
    }
}
