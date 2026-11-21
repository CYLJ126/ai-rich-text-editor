package com.arte.ainew.application.tool.release;

import com.arte.ainew.application.tool.schema.ToolSchemaValidator;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ExecutionTarget;
import com.arte.ainew.pojo.tool.*;
import com.arte.ainew.spi.persistence.ToolCatalogStore;
import com.arte.core.pojo.reference.DefinitionRef;

import java.util.HashMap;
import java.util.Objects;

import static com.arte.ainew.pojo.tool.ToolReleaseReceipt.Rejection.INCOMPATIBLE;
import static com.arte.ainew.pojo.tool.ToolReleaseReceipt.Rejection.NONE;

/**
 * 校验待发布工具的固定契约、示例及兼容升级材料。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 14:04 ✾
 */
public final class ToolReleaseRules {
    private static final int MAX_RECORD_BYTES = 1_000_000;

    private ToolReleaseRules() {}

    /**
     * 事务内重验固定产品，防止绕过服务预检或用另一份契约的摘要替代当前事实。
     */
    public static boolean validProduct(ToolCatalogStore.Batch artifacts, ToolReleaseCommand.Review review) {
        var tool = artifacts.tools().getFirst().tool();
        var provider = artifacts.providers().getFirst();
        var target = artifacts.tools().getFirst().target();
        boolean supported = provider.kind() == ToolProviderDefinition.Kind.LOCAL && target instanceof ExecutionTarget.Local
                || (provider.kind() == ToolProviderDefinition.Kind.HTTP && !artifacts.tools().getFirst().mcp()
                || provider.kind() == ToolProviderDefinition.Kind.MCP && artifacts.tools().getFirst().mcp())
                && target instanceof ExecutionTarget.Remote remote
                && remote.connection().equals(provider.connection()) && ToolExecutionRules.remoteReadOnly(tool, tool.defaultPolicy());
        if (!supported || !tool.capabilities().features().isEmpty() || tool.capabilities().outcomeQuerySupported()
                || tool.risk().sideEffect() == CapabilityDescriptor.SideEffect.UNKNOWN
                || tool.risk().idempotency() == ToolRiskProfile.Idempotency.UNVERIFIED
                || tool.risk().idempotency() != ToolRiskProfile.Idempotency.NONE && review.idempotencyEvidence() == null)
            return false;
        var minimum = tool.risk().sideEffect() == CapabilityDescriptor.SideEffect.EXTERNAL_EFFECT
                ? ToolExecutionPolicy.ApprovalMode.INDEPENDENT_APPROVAL : tool.risk().minimumApprovalMode();
        if (!review.minimumApproval().satisfies(minimum) || !tool.defaultPolicy().approvalMode().satisfies(review.minimumApproval()))
            return false;
        var schemas = new ToolSchemaValidator();
        var documents = new HashMap<DefinitionRef, ToolSchemaDefinition>();
        artifacts.schemas().forEach(s -> documents.put(s.definition(), s));
        try {
            var input = schemas.compile(tool.inputSchema(), documents.get(tool.inputSchema()).document(), ToolSchemaValidator.Purpose.INPUT);
            var output = schemas.compile(tool.outputSchema(), documents.get(tool.outputSchema()).document(), ToolSchemaValidator.Purpose.OUTPUT);
            var config = schemas.compile(tool.configurationSchema(), documents.get(tool.configurationSchema()).document(), ToolSchemaValidator.Purpose.CONFIGURATION);
            if (!config.validate(tool.defaultConfiguration(), MAX_RECORD_BYTES).valid()) return false;
            return review.examples().stream().allMatch(e -> input.validate(e.input(), Math.min(ToolReleaseCommand.MAX_EXAMPLE_BYTES, tool.defaultPolicy().maxInputBytes())).valid()
                    && output.validate(e.output(), Math.min(ToolReleaseCommand.MAX_EXAMPLE_BYTES, tool.defaultPolicy().maxOutputBytes())).valid());
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    public static ToolReleaseReceipt.Rejection compatibility(ToolCatalogStore.Batch original, ToolCatalogStore.Batch target) {
        var old = original.tools().getFirst().tool();
        var next = target.tools().getFirst().tool();
        if (!Objects.equals(original.tools().getFirst().protocol(), target.tools().getFirst().protocol())
                || !Objects.equals(old.price(), next.price()) || !old.definition().id().equals(next.definition().id()) || !old.risk().equals(next.risk())
                || !old.capabilities().equals(next.capabilities()) || !old.defaultPolicy().equals(next.defaultPolicy())
                || !old.defaultConfiguration().equals(next.defaultConfiguration())) return INCOMPATIBLE;
        var oldDocuments = new HashMap<DefinitionRef, String>();
        var newDocuments = new HashMap<DefinitionRef, String>();
        original.schemas().forEach(s -> oldDocuments.put(s.definition(), s.checksum()));
        target.schemas().forEach(s -> newDocuments.put(s.definition(), s.checksum()));
        if (!Objects.equals(oldDocuments.get(old.inputSchema()), newDocuments.get(next.inputSchema()))
                || !Objects.equals(oldDocuments.get(old.outputSchema()), newDocuments.get(next.outputSchema()))
                || !Objects.equals(oldDocuments.get(old.configurationSchema()), newDocuments.get(next.configurationSchema())))
            return INCOMPATIBLE;
        // 只允许“已有发布前驱 → 首次发布目标”；不改写已发布边，因此按构造顺序无环，唯一索引防分叉。
        return NONE;
    }

}
