package com.arte.ai.admission;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.testing.TestAiConfiguration;
import com.arte.ai.testing.TestControlCatalog;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.Currency;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 受信测试配置
 * <p>
 * 这些配置用于测试，连接地址是占位地址；测试不访问用户当前数据库，不调用真实模型供应商。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 16:22 ✾
 */
public final class AdmissionFixture {
    /**
     * 文本生成能力的固定版本引用：capability / text / v1
     */
    static final DefinitionRef CAP = new DefinitionRef("capability", "text", "v1");
    /**
     * 能力与连接、模型、上下文容量及费率之间的绑定引用：binding / text / v1
     */
    static final DefinitionRef BINDING = new DefinitionRef("binding", "text", "v1");
    /**
     * 测试连接定义的引用：connection / text / v1；具体配置包含协议、地址、凭据引用和超时
     */
    static final DefinitionRef CONNECTION = new DefinitionRef("connection", "text", "v1");
    /**
     * 测试费率版本引用：rate / text / v1；实际费率在 properties() 中声明
     */
    static final DefinitionRef RATE = new DefinitionRef("rate", "text", "v1");
    /**
     * 两分钟的测试执行期限，也用于连接读取超时及请求的相对期限
     */
    static final Duration TIMEOUT = Duration.ofMinutes(2);
    /**
     * 普通调用上下文的权限集合。预算管理由对应的测试授权授予。
     */
    static final Set<String> REGULAR = Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.READ);

    private AdmissionFixture() {
    }

    static ExecutionOwner owner(String subject) {
        return new ExecutionOwner("tenant", "workspace", subject);
    }

    static Money money(String amount) {
        return new Money(new BigDecimal(amount), Currency.getInstance("CNY"));
    }

    public static TestAiConfiguration properties() {
        var capabilities = new CapabilityDescriptor(CAP, CapabilityDescriptor.Kind.GENERATION, TestControlCatalog.INPUT_SCHEMA,
                TestControlCatalog.OUTPUT_SCHEMA, Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.STREAMING),
                CapabilityDescriptor.SideEffect.READ_ONLY, CapabilityDescriptor.Availability.EXECUTABLE);
        var grantScopes = new HashSet<>(REGULAR);
        grantScopes.add(AdmissionAuthorization.BUDGET_ADMIN);
        var grants = List.of(new ControlConfiguration.Grant("alice", "alice-id", ExecutionPrincipal.Kind.USER, "tenant", "workspace",
                        "alice-grant-v1", true, grantScopes, Set.of("text"), Set.of("alice-budget")),
                new ControlConfiguration.Grant("bob", "bob-id", ExecutionPrincipal.Kind.USER, "tenant", "workspace",
                        "bob-grant-v1", true, grantScopes, Set.of("text"), Set.of("bob-budget")));
        var connection = new ConnectionDefinition(CONNECTION, "test-provider", new DefinitionRef("protocol", "http", "v1"),
                URI.create("https://example.invalid/v1"), new DefinitionRef("secret", "test-credential", "v1"),
                ConnectionDefinition.State.ENABLED, Duration.ofSeconds(5), TIMEOUT, 4096);
        return new TestAiConfiguration(true, "appDataSource", "release-v1",
                new AiProperties.Limits(2048, 256, 4096, TIMEOUT, Duration.ofMinutes(15)), grants, List.of(capabilities),
                List.of(new ResolvedBinding(BINDING, capabilities, CONNECTION, "test-model", 1024L, RATE)), List.of(connection),
                List.of(new ControlConfiguration.Rate(RATE, money("1"), money("2"))),
                List.of(new ControlConfiguration.Budget("alice-budget", owner("alice-id"), money("100"), RATE),
                        new ControlConfiguration.Budget("bob-budget", owner("bob-id"), money("100"), RATE)));
    }
}
