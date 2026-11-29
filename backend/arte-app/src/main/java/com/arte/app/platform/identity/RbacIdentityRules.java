package com.arte.app.platform.identity;

import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.pojo.platform.PrincipalIdentity;

import java.time.LocalDateTime;

import static com.arte.app.platform.identity.RbacIdentityProvider.failure;

/**
 * 根据账号代次核验数据库中的稳定主体绑定。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 21:35 ✾
 */
final class RbacIdentityRules {
    static final String PROVIDER = "arte-rbac";

    record AccountBinding(PrincipalIdentity identity, LocalDateTime externalCreatedAt) {
    }

    private RbacIdentityRules() {
    }

    static void validateBinding(AccountBinding binding, RbacAccountReader.Account account) {
        var identity = binding.identity();
        if (!PROVIDER.equals(identity.provider())
                || !String.valueOf(account.id()).equals(identity.externalUserId())
                || !account.createdAt().equals(binding.externalCreatedAt())) {
            throw failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
        }
    }
}
