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

    Mono<Boolean> lockSource(String source, boolean roleSource) {
        String lock = roleSource ? "SELECT id FROM arte_rbac_role WHERE role_code = :source FOR UPDATE"
                : "SELECT id FROM arte_rbac_user WHERE user_name = :source FOR UPDATE";
        return databaseClient.sql(lock).bind("source", source).mapValue(Long.class).one().hasElement();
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
