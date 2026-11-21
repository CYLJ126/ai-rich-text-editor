package com.arte.app.platform.identity;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;

/**
 * 在调用方写事务内核验当前账号的直接操作及启用角色继承操作。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 18:58 ✾
 */
public final class R2dbcCurrentOperations {
    private final DatabaseClient database;

    public R2dbcCurrentOperations(DatabaseClient database) {
        this.database = database;
    }

    public Mono<Boolean> permitted(String accountName, String operation) {
        return permitted(accountName, List.of(operation));
    }

    public Mono<Boolean> permitted(String accountName, List<String> operations) {
        return permitted(accountName, operations, " FOR UPDATE");
    }

    public Mono<Boolean> permittedInSnapshot(String accountName, String operation) {
        return permitted(accountName, List.of(operation), "");
    }

    private Mono<Boolean> permitted(String accountName, List<String> operations, String lock) {
        return operationSet(accountName, lock).map(values -> operations.stream().anyMatch(values::contains));
    }

    public Mono<Set<String>> current(String accountName) {
        return operationSet(accountName, " FOR UPDATE");
    }

    private Mono<Set<String>> operationSet(String accountName, String lock) {
        return relations(accountName, "user_to_operation", lock).flatMap(direct ->
                relations(accountName, "user_to_role", lock).flatMap(roles -> {
                    if (roles.isEmpty()) return Mono.just(Set.copyOf(direct));
                    return database.sql("""
                                    SELECT role_code, status FROM arte_rbac_role
                                    WHERE role_code IN (:roles) ORDER BY role_code
                                    """ + lock).bind("roles", roles)
                            .map((row, metadata) -> Map.entry(row.get("role_code", String.class), row.get("status", String.class)))
                            .all().filter(role -> "1".equals(role.getValue())).map(Map.Entry::getKey).collectList()
                            .flatMap(active -> active.isEmpty() ? Mono.just(Set.copyOf(direct)) : inherited(active, lock).map(inherited -> {
                                var values = new HashSet<>(direct);
                                values.addAll(inherited);
                                return Set.copyOf(values);
                            }));
                }));
    }

    private Mono<List<String>> relations(String account, String kind, String lock) {
        return database.sql("""
                        SELECT target FROM arte_rbac_relation
                        WHERE source = :account AND binding_type = :kind ORDER BY target LIMIT 257
                        """ + lock).bind("account", account).bind("kind", kind).mapValue(String.class).all().collectList()
                .doOnNext(values -> {
                    if (values.size() > 256) throw new AccessDeniedException("RBAC relation capacity exceeded");
                });
    }

    private Mono<List<String>> inherited(List<String> roles, String lock) {
        return database.sql("""
                        SELECT target FROM arte_rbac_relation
                        WHERE binding_type = 'role_to_operation' AND source IN (:roles)
                        ORDER BY source, target LIMIT 1025
                        """ + lock).bind("roles", roles).mapValue(String.class).all().collectList().doOnNext(values -> {
                    if (values.size() > 1024) throw new AccessDeniedException("RBAC operation capacity exceeded");
                });
    }
}
