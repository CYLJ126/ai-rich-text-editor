package com.arte.ai.application.model;

import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.model.ModelDrafts.Credential;
import com.arte.ai.pojo.model.ModelDrafts.CredentialKind;
import com.arte.ai.pojo.model.ModelDrafts.ReviewedPlanList;
import com.arte.ai.pojo.model.ModelListFilter;
import com.arte.ai.pojo.model.ReviewedModelPlan;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * 模型管理使用的稳定游标签名、审核方案筛选及凭据加密关联数据。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 23:46 ✾
 */
public final class ModelDraftChecks {
    private ModelDraftChecks() {
    }

    public static String listCursorNamespace(ModelListFilter filter, int size) {
        // Keep issued, unfiltered cursors valid. Filtered cursors bind the complete query.
        return filter.unfiltered() ? "model-list" : DefaultCommandExecutor.digest(List.of(
                "model-list-filter-v1", filter.search(), Objects.toString(filter.modelKind(), ""),
                Objects.toString(filter.state(), ""), Integer.toString(size)));
    }

    public static String signedCursor(ModelCredentialCipher cipher, String subject, Scope scope, String key, String namespace) {
        return key + "." + cipher.fingerprint(DefaultCommandExecutor.digest(List.of(namespace, subject, scope.tenantId(), scope.workspaceId(), key)));
    }

    public static String cursorKey(ModelCredentialCipher cipher, String subject, Scope scope, String value, String namespace) {
        if (value == null) {
            return "";
        }
        if (!value.matches("[a-f0-9]{64}\\.[a-f0-9]{64}") || !MessageDigest.isEqual(
                signedCursor(cipher, subject, scope, value.substring(0, 64), namespace).getBytes(StandardCharsets.UTF_8),
                value.getBytes(StandardCharsets.UTF_8))) {
            throw new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, "model-preparation");
        }
        return value.substring(0, 64);
    }

    public static boolean supportsPlan(ModelGateway gateway, ReviewedModelPlan plan, ConnectionDefinition connection) {
        com.arte.ai.pojo.control.ResolvedBinding metadata = ReviewedModelPlanChecks.metadata(plan);
        return plan.image() != null ? com.arte.ai.infrastructure.provider.ImageGenerationRoute.supports(metadata, connection)
                : gateway != null && gateway.supportsModel(metadata, connection);
    }

    public static ReviewedPlanList reviewedPlanPage(List<ReviewedModelPlan> plans, long revision, ModelCredentialCipher cipher,
                                                    String subject, Scope scope, ResourceRef ref, String cursor, int size,
                                                    Predicate<ReviewedModelPlan> allowed) {
        return reviewedPlanPage(plans, revision, cipher, subject, scope, "reviewed-plans:" + ref.resourceId(), cursor, size, allowed);
    }

    public static ReviewedPlanList reviewedPlanPage(List<ReviewedModelPlan> plans, long revision, ModelCredentialCipher cipher,
                                                    String subject, Scope scope, String cursorScope, String cursor, int size,
                                                    Predicate<ReviewedModelPlan> allowed) {
        String namespace = cursorScope + ":" + revision;
        String after = cursorKey(cipher, subject, scope, cursor, namespace);
        List<ReviewedModelPlan> candidates = plans.stream().sorted(Comparator.comparing(ModelDraftChecks::planKey))
                .filter(plan -> planKey(plan).compareTo(after) > 0).toList();
        List<ReviewedModelPlan> result = new ArrayList<>();
        for (int index = 0; index < candidates.size(); index++) {
            var plan = candidates.get(index);
            if (allowed.test(plan)) {
                result.add(plan);
            }
            if (result.size() == size) {
                String next = index + 1 < candidates.size() ? signedCursor(cipher, subject, scope, planKey(plan), namespace) : null;
                return new ReviewedPlanList(result, revision, next);
            }
        }
        return new ReviewedPlanList(result, revision, null);
    }

    private static String planKey(ReviewedModelPlan plan) {
        return DefaultCommandExecutor.digest(List.of(plan.planRef().type(), plan.planRef().id(), plan.planRef().version()));
    }

    public static String associatedData(ResourceRef ref, Scope scope, String responsible, long version) {
        return DefaultCommandExecutor.digest(List.of("model-credential-v1", ref.tenantId(), scope.workspaceId(), ref.resourceId(), responsible, Long.toString(version)));
    }

    public static String associatedData(Credential credential) {
        return associatedData(credential.resource(), credential.scope(), credential.responsibleSubjectId(), credential.version(), credential.kind());
    }

    public static String associatedData(ResourceRef ref, Scope scope, String responsible, long version, CredentialKind kind) {
        String base = associatedData(ref, scope, responsible, version);
        return switch (kind) {
            case PERSONAL -> base;
            case TENANT -> DefaultCommandExecutor.digest(List.of("tenant-credential-v1", base));
            case WORKSPACE -> DefaultCommandExecutor.digest(List.of("workspace-credential-v1", base));
        };
    }
}
