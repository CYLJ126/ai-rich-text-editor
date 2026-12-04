package com.arte.app.service.rbac;

import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.platform.identity.AccountSecurityEvents;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.pojo.rbac.param.RoleParam;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * RBAC 授权管理，在写事务中复核操作者身份和当前权限。
 * 授权管理权限允许分配任意角色及操作权限，仅供受信管理员使用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 23:50 ✾
 */
@Service
public class RbacGrantAdministration {

    private final R2dbcRbacUserStore users;
    private final R2dbcCurrentOperations operations;
    private final PublicTransactionRunner transactions;
    private final RbacRelationService relations;
    private final AccountSecurityEvents audit;

    public RbacGrantAdministration(DatabaseClient database, PublicTransactionRunner transactions, RbacRelationService relations,
            AccountSecurityEvents audit) {
        this.users = new R2dbcRbacUserStore(database);
        this.operations = new R2dbcCurrentOperations(database);
        this.transactions = transactions;
        this.relations = relations;
        this.audit = audit;
    }

    public Mono<Boolean> replace(Authentication actor, String source, List<String> targets, RbacRelationEnum type, String operationId) {
        if (type == null || type == RbacRelationEnum.USER_TO_DEPARTMENT || type == RbacRelationEnum.USER_TO_GROUP) {
            return Mono.error(denied());
        }
        String permission = switch (type) {
            case USER_TO_ROLE, USER_TO_OPERATION, ROLE_TO_OPERATION -> "rbac:grant";
            case USER_TO_MENU -> "user:update";
            case ROLE_TO_MENU -> "role:update";
            default -> throw new IllegalArgumentException("Unsupported RBAC binding");
        };
        List<String> requested = targets == null ? List.of() : targets.stream().distinct().toList();
        return change(actor, permission, "rbac.binding.replaced", operationId,
                Map.of("source", source, "targets", requested, "bindingType", type.getValue()),
                () -> relations.replaceBindings(actor.getName(), source, requested, type));
    }

    public Mono<Boolean> assignRole(Authentication actor, RoleParam param, String operationId) {
        return change(actor, "rbac:grant", "rbac.role.assignments.changed", operationId,
                Map.of("role", param.getRoleCode(), "users", param.getUserNames(), "assigned", param.getAssignOrCancel()),
                () -> relations.assignRoleToUsers(actor.getName(), param));
    }

    public Mono<Boolean> maintainIdentity(Authentication actor, Supplier<Mono<Boolean>> write) {
        return authorize(actor, "rbac:grant", write);
    }

    public Mono<Boolean> change(Authentication actor, String permission, String action, String operationId,
            Map<String, ?> details, Supplier<Mono<Boolean>> write) {
        return authorize(actor, permission, () -> audit.actor(actor).flatMap(subject -> write.get()
                .flatMap(changed -> changed ? audit.record(subject, action, operationId, details).thenReturn(true) : Mono.just(false))));
    }

    private Mono<Boolean> authorize(Authentication actor, String permission, Supplier<Mono<Boolean>> write) {
        if (actor == null || !actor.isAuthenticated() || !(actor.getPrincipal() instanceof JwtUserDto user)
                || user.userOnlineInfo().getId() == null || user.userOnlineInfo().getAccountCreatedAt() == null || user.getUsername() == null
                || !user.getUsername().equals(actor.getName())) {
            return Mono.error(denied());
        }
        UserOnlineInfo info = user.userOnlineInfo();
        if (info.getSecurityEpoch() == null || info.getSecurityEpoch() < 0) {
            return Mono.error(denied());
        }
        return transactions.required(() -> users.lockActiveAccount(info.getId(), actor.getName(), info.getAccountCreatedAt(),
                        info.getSecurityEpoch())
                .switchIfEmpty(Mono.error(RbacGrantAdministration::denied))
                .then(operations.permitted(actor.getName(), List.of("admin", permission)))
                .flatMap(allowed -> allowed ? Mono.defer(write) : Mono.error(denied())));
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("RBAC grant administration denied");
    }
}
