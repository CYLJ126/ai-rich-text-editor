package com.arte.app.platform.persistence;

import com.arte.ai.application.tool.discovery.StaticToolDiscovery;
import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.control.ExecutionTarget;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.pojo.tool.*;
import com.arte.ai.serialization.ToolCatalogDigests;
import com.arte.ai.spi.adapter.PaidToolAdapter;
import com.arte.ai.spi.adapter.StaticToolDefinitionSource;
import com.arte.ai.spi.persistence.ToolCatalogStore;
import com.arte.app.platform.ai.tool.LocalTextTools;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.value.StructuredValue;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.*;


final class ToolBillingTestData {
    private ToolBillingTestData() {
    }

    static DefinitionRef ref(String type, String id) {
        return new DefinitionRef(type, id, "v1");
    }

    static Money money(String value) {
        return new Money(new BigDecimal(value), Currency.getInstance("CNY"));
    }

    static final ToolPrice PRICE = new ToolPrice(ref("rate", "paid-count-rate"), money("0.25"));

    static final class Contract implements PaidToolAdapter {
        final LocalTextTools text;
        final ToolDefinitionRevision revision;

        Contract(LocalTextTools text) {
            this.text = text;
            revision = fixtureRevision(text, PRICE, text.revision().tool().defaultPolicy());
        }

        static ToolDefinitionRevision fixtureRevision(LocalTextTools text, ToolPrice price, ToolExecutionPolicy policy) {
            var base = text.revision().tool();
            var unsigned = new ToolDefinition(ref("tool", "arte.paid.count"), base.providerId(), "按次收费测试计数", "测试登记的受控计数；每次报价上界 0.25 CNY", base.tags(), ref("capability", "paid-count"),
                    base.inputSchema(), base.outputSchema(), base.configurationSchema(), base.defaultConfiguration(), base.capabilities(), base.risk(), policy, "0".repeat(64), price);
            var signed = new ToolDefinition(unsigned.definition(), unsigned.providerId(), unsigned.title(), unsigned.description(), unsigned.tags(), unsigned.capability(), unsigned.inputSchema(), unsigned.outputSchema(), unsigned.configurationSchema(),
                    unsigned.defaultConfiguration(), unsigned.capabilities(), unsigned.risk(), unsigned.defaultPolicy(), ToolCatalogDigests.tool(unsigned), price);
            return new ToolDefinitionRevision(signed, text.revision().provider(), new ExecutionTarget.Local(ref("tool-adapter", "paid-count")));
        }

        public ToolDefinitionRevision revision() {
            return revision;
        }

        public com.arte.ai.pojo.control.CapabilityDescriptor capability() {
            return revision.tool().discoveredCapability();
        }

        public void requireCharge(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
            if (!binding.tool().equals(revision) || input.budgetRef() == null || !binding.effectiveConfiguration().equals(revision.tool().defaultConfiguration()))
                throw new AccessDeniedException("Paid test contract mismatch");
        }

        public Mono<ToolResult> invoke(GatewayCall<ToolInvocation> call) {
            var value = ((StructuredValue.StringValue) call.request().input().arguments().fields().get("text")).value();
            return Mono.just(new ToolResult(call.request().input().callId(), ToolResult.Outcome.SUCCEEDED, new StructuredValue.ObjectValue(Map.of("codePoints", new StructuredValue.NumberValue(BigDecimal.valueOf(value.codePointCount(0, value.length()))))),
                    List.of(), List.of(), ExecutionError.SideEffect.NONE, null, new ToolCharge(PRICE.perCall(), "test-invoice-" + call.attempt().attemptId())));
        }

        StaticToolRegistry registry() {
            var local = text.registry().registrations().getFirst();
            var adapters = new HashMap<>(local.localAdapters());
            adapters.put(((ExecutionTarget.Local) revision.target()).adapter(), this);
            var definitions = new StaticToolDefinitionSource.Definitions(text.definitions().schemas(), List.of(text.revision(), revision));
            return new StaticToolRegistry(List.of(new StaticToolRegistry.Registration(local.provider(), () -> Mono.just(definitions), adapters)));
        }

        String manifest() {
            return StaticToolDiscovery.manifest(new ToolCatalogStore.Batch(List.of(text.registry().registrations().getFirst().provider()), text.definitions().schemas(), List.of(text.revision(), revision)));
        }
    }

}
