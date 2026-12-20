package com.arte.app.platform.ai;

import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.model.ModelPublications;
import com.arte.ai.pojo.model.ModelResource;
import com.arte.ai.pojo.model.ModelResourceCommands.ModelKind;
import com.arte.ai.pojo.model.ModelResourceVersion;
import com.arte.ai.pojo.model.ModelSelection;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.workspace.PolicyRules;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.BooleanSupplier;

import static com.arte.app.platform.ai.AiControlData.*;

/**
 * 空间 AI 的连接选项、预算上限、模型选择和游标规则。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 17:22 ✾
 */
final class WorkspaceAiGovernanceRules {

    private WorkspaceAiGovernanceRules() {
    }

    static PolicyConnectionOptions connectionOptions(String tenantId, Scope scope, PolicyRules ceiling,
                                                     Catalog catalog, List<URI> origins, boolean platformCatalog) {
        Set<String> protocols = new TreeSet<>();
        Set<String> providers = new TreeSet<>();
        Set<String> hosts = new TreeSet<>();
        if (catalog != null) {
            for (ConnectionDefinition connection : catalog.connections()) {
                String protocol = connection.protocol().id();
                String provider = connection.providerId();
                String host = connection.endpoint().getHost();
                if (host == null || catalog.connectionDisabled(connection)
                        || !com.arte.ai.infrastructure.http.HttpEgressPolicy.allows(origins, connection.endpoint())) {
                    continue;
                }
                if (platformCatalog || ceiling.allowedProtocols().contains(protocol)
                        && ceiling.allowedProviders().contains(provider) && ceiling.allowedDestinations().contains(host)) {
                    protocols.add(protocol);
                    providers.add(provider);
                    hosts.add(host);
                }
            }
        }
        return new PolicyConnectionOptions(tenantId, scope, protocols.stream().limit(256).toList(),
                providers.stream().limit(256).toList(), hosts.stream().limit(256).toList());
    }

    static List<BudgetRateOption> rateValues(PlatformJson json, Catalog catalog, BudgetRules rules) {
        if (catalog == null) return List.of();
        Set<DefinitionRef> configured = rules == null ? Set.of()
                : rules.rules().stream().map(BudgetPreset::rate).collect(java.util.stream.Collectors.toSet());
        return catalog.rates().stream().map(rate -> {
                    var image = rate.image();
                    return new BudgetRateOption(rate.definition(), rate.toolPerCall() == null ? "MODEL" : "TOOL",
                            rate.currency().getCurrencyCode(), configured.contains(rate.definition()),
                            amount(image == null ? rate.inputPerMillion() : image.inputPerMillion()),
                            amount(image == null ? rate.outputPerMillion() : image.outputPerMillion()),
                            amount(rate.toolPerCall()), image == null ? null : amount(image.perImage()));
                })
                .sorted(Comparator.comparing(item -> json.write(item.rate()))).toList();
    }

    private static String amount(Money price) {
        return price == null ? null : price.amount().toPlainString();
    }

    static String selectionBlocker(WorkspaceConfiguration configuration, String resourceId, DefinitionRef binding) {
        if (configuration == null) {
            return "WORKSPACE_AI_NOT_PREPARED";
        }
        if (!configuration.enabled()) {
            return "WORKSPACE_AI_DISABLED";
        }
        Optional<ModelSelection> selected = configuration.models().stream().filter(model -> model.resourceId().equals(resourceId)).findFirst();
        if (selected.isEmpty()) {
            return "MODEL_NOT_ENABLED";
        }
        return selected.get().binding().equals(binding) ? null : "MODEL_VERSION_NOT_ENABLED";
    }

    static List<String> usageActions(String reason, BooleanSupplier canManage) {
        List<String> result = new ArrayList<>();
        if ("BUDGET_NOT_PREPARED".equals(reason)) {
            result.add("PREPARE_OWN_BUDGET");
        }
        if (Set.of("WORKSPACE_AI_NOT_PREPARED", "WORKSPACE_AI_DISABLED", "MODEL_NOT_ENABLED", "MODEL_VERSION_NOT_ENABLED",
                "BUDGET_RULE_NOT_CONFIGURED", "BUDGET_RULE_ZERO").contains(reason) && canManage.getAsBoolean()) {
            result.add("CONFIGURE_WORKSPACE_AI");
        }
        return List.copyOf(result);
    }

    static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "workspace-ai");
    }

    static Model modelCandidate(ModelResource model, ModelPublications.Release release, ModelResourceVersion version,
                                PolicyRules tenantPolicy, PolicyRules spacePolicy, List<ModelSelection> selected) {
        ConnectionDefinition connection = version.publication().connection();
        List<String> restrictions = null;
        if (tenantPolicy != null && spacePolicy != null) {
            String protocol = connection.protocol().id();
            String host = connection.endpoint().getHost();
            boolean workspaceCredential = release.credentialKind() == com.arte.ai.pojo.model.ModelDrafts.CredentialKind.WORKSPACE;
            Set<String> fields = new LinkedHashSet<>(tenantPolicy.connectionRestrictions(protocol, connection.providerId(), host, workspaceCredential));
            fields.addAll(spacePolicy.connectionRestrictions(protocol, connection.providerId(), host, workspaceCredential));
            restrictions = List.copyOf(fields);
        }
        // 门控只检查读取与目标范围；配置者无需拥有 MODEL_USE 或消费租户凭据。
        return new Model(release.resource().resourceId(), release.binding(), model.name(), model.ownership().workspaceId() == null
                ? ModelKind.TENANT : ModelKind.PERSONAL, connection.definition(), version.publication().rate().definition(),
                selected.contains(new ModelSelection(release.resource().resourceId(), release.binding())), restrictions,
                !model.versionEnabled(release.binding()));
    }

    static List<BudgetPreset> approvedCaps(List<BudgetPreset> template, List<BudgetPreset> defaults, BudgetRules rules) {
        Map<DefinitionRef, BudgetPreset> result = new LinkedHashMap<>();
        var values = new ArrayList<>(template);
        values.addAll(defaults);
        if (rules != null) values.addAll(rules.rules());
        for (BudgetPreset value : values) {
            result.merge(value.rate(), value, (a, b) -> a.limit().amount().compareTo(b.limit().amount()) >= 0 ? a : b);
        }
        return List.copyOf(result.values());
    }

    static String optionsCursor(PlatformJson json, byte[] secret, String subject, Scope scope, String kind, long revision, Object values, int offset) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret, "HmacSHA256"));
            String input = json.write(List.of(subject, scope, kind, revision, values, offset));
            return offset + "." + HexFormat.of().formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    static int optionsOffset(PlatformJson json, byte[] secret, String subject, Scope scope, String kind, long revision, List<?> values, String value) {
        if (value == null) return 0;
        try {
            int offset = Integer.parseInt(value.substring(0, value.indexOf('.')));
            if (offset <= 0 || offset >= values.size() || !MessageDigest.isEqual(value.getBytes(StandardCharsets.UTF_8),
                    optionsCursor(json, secret, subject, scope, kind, revision, values, offset).getBytes(StandardCharsets.UTF_8))) {
                throw new IllegalArgumentException();
            }
            return offset;
        } catch (RuntimeException failure) {
            throw error(PlatformErrorCodeEnum.INVALID_ARGUMENT);
        }
    }
}
