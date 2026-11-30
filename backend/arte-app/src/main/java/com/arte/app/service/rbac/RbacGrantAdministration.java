package com.arte.app.service.rbac;

import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.common.enums.RbacRelationEnum;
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
    
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final RbacRelationService relations;

    public RbacGrantAdministration(DatabaseClient database, PublicTransactionRunner transactions, RbacRelationService relations) {
        this.database = database;
        this.transactions = transactions;
        this.relations = relations;
    }

    public Mono<Boolean> replace(Authentication actor, String source, List<String> targets, RbacRelationEnum type) {
        if (type != RbacRelationEnum.USER_TO_ROLE && type != RbacRelationEnum.USER_TO_OPERATION
                && type != RbacRelationEnum.ROLE_TO_OPERATION) {
            return Mono.error(denied());
        }
        return authorize(actor, () -> relations.replaceBindings(actor.getName(), source, targets, type));
    }

    public Mono<Boolean> assignRole(Authentication actor, RoleParam param) {
        return authorize(actor, () -> relations.assignRoleToUsers(actor.getName(), param));
    }

    public Mono<Boolean> maintainIdentity(Authentication actor, Supplier<Mono<Boolean>> write) {
        return authorize(actor, write);
    }

    private Mono<Boolean> authorize(Authentication actor, Supplier<Mono<Boolean>> write) {
        if (actor == null || !actor.isAuthenticated() || !(actor.getPrincipal() instanceof JwtUserDto user)
                || user.userOnlineInfo().getId() == null || user.userOnlineInfo().getAccountCreatedAt() == null || user.getUsername() == null
                || !user.getUsername().equals(actor.getName())) {
            return Mono.error(denied());
        }
        UserOnlineInfo info = user.userOnlineInfo();
        return transactions.required(() -> database.sql("""
                SELECT id FROM arte_rbac_user WHERE id = :id AND BINARY user_name = BINARY :name
                  AND create_time = :created AND status = '1' FOR UPDATE
                """).bind("id", info.getId()).bind("name", actor.getName()).bind("created", info.getAccountCreatedAt())
                .mapValue(Long.class).one().switchIfEmpty(Mono.error(RbacGrantAdministration::denied))
                .then(new R2dbcCurrentOperations(database).permitted(actor.getName(), List.of("admin", "rbac:grant")))
                .flatMap(allowed -> allowed ? Mono.defer(write) : Mono.error(denied())));
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("RBAC grant administration denied");
    }
}
