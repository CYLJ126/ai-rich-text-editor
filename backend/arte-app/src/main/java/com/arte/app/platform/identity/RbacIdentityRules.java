package com.arte.app.platform.identity;

import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.enums.StatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.PrincipalIdentity;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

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

    static void validateBinding(AccountBinding binding, Account account) {
        var identity = binding.identity();
        if (!PROVIDER.equals(identity.provider())
                || !String.valueOf(account.id()).equals(identity.externalUserId())
                || !account.createdAt().equals(binding.externalCreatedAt())) {
            throw failure(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
        }
    }

    record Account(long id, String name, StatusEnum status, LocalDateTime createdAt) {
        public boolean active() {
            return StatusEnum.isNormal(status);
        }
    }

    static Principal principal(PrincipalIdentity identity, Account account) {
        return new Principal(identity.subjectId(), PrincipalKindEnum.USER, identity.retiredAt() != null
                ? PrincipalStatusEnum.DELETED : account.active() ? PrincipalStatusEnum.ACTIVE : PrincipalStatusEnum.SUSPENDED);
    }

    static PlatformException failure(PlatformErrorCodeEnum code) {
        return new PlatformException(code, UUID.randomUUID().toString());
    }

    static Authentication capture(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof JwtUserDto(UserOnlineInfo online))
                || online == null || online.getId() == null || online.getAccountCreatedAt() == null
                || !Objects.equals(authentication.getName(), online.getUserName())) {
            throw failure(PlatformErrorCodeEnum.UNAUTHENTICATED);
        }
        UserOnlineInfo copy = new UserOnlineInfo().setId(online.getId()).setUserName(online.getUserName())
                .setAccountCreatedAt(online.getAccountCreatedAt());
        return UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(copy), null, List.of());
    }
}
