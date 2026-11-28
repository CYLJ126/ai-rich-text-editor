package com.arte.app.platform.identity;

import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.pojo.platform.PrincipalIdentity;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static com.arte.app.platform.identity.RbacIdentityProvider.failure;

/**
 * 根据账号代次和配置核验稳定主体绑定。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 21:35 ✾
 */
final class RbacIdentityRules {
    static final String PROVIDER = "arte-rbac";

    record AccountBinding(PrincipalIdentity identity, LocalDateTime externalCreatedAt) {
    }

    private final PlatformIdentityProperties properties;
    private final Supplier<List<ControlConfiguration.Grant>> legacyGrants;

    RbacIdentityRules(PlatformIdentityProperties properties, Supplier<List<ControlConfiguration.Grant>> legacyGrants) {
        this.properties = properties;
        this.legacyGrants = legacyGrants;
    }

    String candidate(RbacAccountReader.Account account) {
        var binding = properties.bindings().stream().filter(b -> b.userId() == account.id()).findFirst();
        var named = legacyGrants.get().stream().filter(g -> g.subjectName().equals(account.name())).toList();
        if (binding.isPresent()) {
            if (named.stream().anyMatch(g -> g.principalKind() != ExecutionPrincipal.Kind.USER
                    || !g.subjectId().equals(binding.get().subjectId()))) {
                throw failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
            }
            return binding.get().subjectId();
        }
        // 部署前既有用户必须经核对；即使当前 grants 已删除，也不自动切断其历史身份。
        if (account.id() <= properties.legacyUserIdCeiling() || !named.isEmpty()) {
            throw failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
        }
        return UUID.randomUUID().toString();
    }

    void validateBinding(AccountBinding binding, RbacAccountReader.Account account) {
        var identity = binding.identity();
        if (!PROVIDER.equals(identity.provider())
                || !String.valueOf(account.id()).equals(identity.externalUserId())
                || !account.createdAt().equals(binding.externalCreatedAt())) {
            throw failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
        }
        var configured = properties.bindings().stream().filter(b -> b.userId() == account.id()).findFirst();
        if (configured.isPresent() && !configured.get().subjectId().equals(identity.subjectId())) {
            throw failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
        }
        if (legacyGrants.get().stream().anyMatch(g -> g.subjectName().equals(account.name())
                && (g.principalKind() != ExecutionPrincipal.Kind.USER || !g.subjectId().equals(identity.subjectId())))) {
            throw failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
        }
    }
}
