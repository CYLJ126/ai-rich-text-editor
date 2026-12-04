package com.arte.app.service.rbac;

import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.core.enums.StatusEnum;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 在既有 RBAC 事务中锁定关系来源及目标角色，保存和撤销授权关系。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:54 ✾
 */
final class R2dbcRbacRelationStore {
    private final DatabaseClient databaseClient;

    R2dbcRbacRelationStore(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    Mono<String> lockSource(String source, boolean roleSource, boolean adding) {
        String lock = roleSource ? "SELECT role_code FROM arte_rbac_role WHERE role_code = :source"
                + (adding ? " AND status = '1'" : "")
                : "SELECT user_name FROM arte_rbac_user WHERE user_name = :source";
        return databaseClient.sql(lock + " FOR UPDATE").bind("source", source).mapValue(String.class).one();
    }

    Mono<Boolean> lockTarget(String target, RbacRelationEnum type) {
        return switch (type) {
            case USER_TO_ROLE -> lockActiveRole(target);
            case USER_TO_MENU, ROLE_TO_MENU -> databaseClient.sql("""
                            SELECT id FROM arte_rbac_menu WHERE menu_code = :target AND status = 1 ORDER BY id FOR UPDATE
                            """).bind("target", target).mapValue(Integer.class).all().count().map(count -> count == 1);
            case USER_TO_OPERATION, ROLE_TO_OPERATION -> lockOperation(target);
            default -> Mono.just(false);
        };
    }

    private Mono<Boolean> lockOperation(String target) {
        // admin 是现行 RBAC 的保留权限标识，其余必须对应已启用的操作定义。
        if ("admin".equals(target)) {
            return Mono.just(true);
        }
        int separator = target.indexOf(':');
        if (separator <= 0 || separator == target.length() - 1) {
            return Mono.just(false);
        }
        return databaseClient.sql("""
                        SELECT id FROM arte_rbac_menu_operation
                        WHERE menu_code = :menu AND operation_code = :operation
                          AND BINARY menu_code = BINARY :menu AND BINARY operation_code = BINARY :operation
                          AND status = 1 FOR UPDATE
                        """).bind("menu", target.substring(0, separator)).bind("operation", target.substring(separator + 1))
                .mapValue(Integer.class).one().hasElement();
    }

    Mono<Long> clear(String source, RbacRelationEnum type) {
        return databaseClient.sql("""
                                    DELETE FROM arte_rbac_relation WHERE source = :source AND binding_type = :type
                                    """).bind("source", source).bind("type", type.getValue()).fetch().rowsUpdated();
    }

    Mono<Void> insert(String actor, String source, String target, RbacRelationEnum type) {
        return databaseClient.sql("""
                        INSERT INTO arte_rbac_relation (source, target, binding_type, create_by, create_time)
                        VALUES (:source, :target, :type, :actor, CURRENT_TIMESTAMP)
                        """).bind("source", source).bind("target", target).bind("type", type.getValue()).bind("actor", actor)
                .fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("RBAC binding was not saved"))).then();
    }

    Mono<List<String>> lockUsers(List<String> requested) {
        return databaseClient.sql("""
                        SELECT user_name FROM arte_rbac_user WHERE user_name IN (:names) ORDER BY id FOR UPDATE
                        """).bind("names", requested).mapValue(String.class).all().collectList();
    }

    Mono<Boolean> lockActiveRole(String role) {
        return databaseClient.sql("""
                                SELECT status FROM arte_rbac_role WHERE role_code = :role FOR UPDATE
                                """).bind("role", role).mapValue(String.class).one()
                        .map(status -> StatusEnum.DOING.getValue().toString().equals(status)).defaultIfEmpty(false);
    }

    Mono<List<String>> lockUnassignedUsers(String role, List<String> users) {
        return databaseClient.sql("""
                        SELECT u.user_name FROM arte_rbac_user u WHERE u.user_name IN (:names) AND NOT EXISTS (
                            SELECT 1 FROM arte_rbac_relation b
                            WHERE b.source = u.user_name AND b.target = :role AND b.binding_type = 'user_to_role')
                        ORDER BY u.id FOR UPDATE
                        """).bind("names", users).bind("role", role).mapValue(String.class).all().collectList();
    }

    Mono<Long> removeRole(String role, List<String> users) {
        return databaseClient.sql("""
                        DELETE FROM arte_rbac_relation WHERE source IN (:names) AND target = :role AND binding_type = 'user_to_role'
                        """).bind("names", users).bind("role", role).fetch().rowsUpdated();
    }
}
