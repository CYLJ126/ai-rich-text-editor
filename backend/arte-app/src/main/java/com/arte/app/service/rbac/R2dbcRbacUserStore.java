package com.arte.app.service.rbac;

import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.pojo.rbac.UserDto;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.UserOnlineInfo;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * 读写 RBAC 账号、会话核验事实和直接或继承授权，账号详情只投影展示字段。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:53 ✾
 */
final class R2dbcRbacUserStore {
    private static final String USER_BINDINGS = """
            binding_type IN ('user_to_role', 'user_to_operation', 'user_to_menu', 'user_to_department', 'user_to_group')
            """;
    private final DatabaseClient databaseClient;

    R2dbcRbacUserStore(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    Function<String, Mono<Long>> prepareInsert(String actor, UserDto user) {
        String name = user.getUserName();
        DatabaseClient.GenericExecuteSpec statement = databaseClient.sql("""
                        INSERT INTO arte_rbac_user (id, user_name, status, mobile, email, password, description,
                            row_version, create_by, update_by)
                        VALUES (:id, :name, :status, :mobile, :email, :password, :description, :version, :actor, :actor)
                        """).bind("name", name).bind("status", user.getStatus().getValue().toString())
                .bind("mobile", user.getMobile()).bind("email", user.getEmail()).bind("actor", actor)
                .bind("version", Objects.requireNonNullElse(user.getRowVersion(), 0));
        statement = user.getId() == null ? statement.bindNull("id", Long.class) : statement.bind("id", user.getId());
        DatabaseClient.GenericExecuteSpec insert = user.getDescription() == null ? statement.bindNull("description", String.class)
                : statement.bind("description", user.getDescription());
        return hash -> insert.bind("password", hash).fetch().rowsUpdated();
    }

    Mono<Long> update(String actor, UserDto user, Long securityEpoch) {
        Map<String, Object> fields = new LinkedHashMap<String, Object>();
        fields.put("user_name", user.getUserName());
        fields.put("status", user.getStatus() == null ? null : user.getStatus().getValue().toString());
        fields.put("mobile", user.getMobile());
        fields.put("email", user.getEmail());
        fields.put("description", user.getDescription());
        fields.put("row_version", user.getRowVersion());
        fields.put("security_epoch", securityEpoch);
        fields.values().removeIf(Objects::isNull);
        StringBuilder sql = new StringBuilder("UPDATE arte_rbac_user SET update_by = :actor, update_time = CURRENT_TIMESTAMP");
        fields.keySet().forEach(column -> sql.append(", ").append(column).append(" = :").append(column));
        DatabaseClient.GenericExecuteSpec statement = databaseClient.sql(sql.append(" WHERE id = :id").toString()).bindValues(fields)
                .bind("actor", actor).bind("id", user.getId());
        return statement.fetch().rowsUpdated();
    }

    Mono<Boolean> sameLoginName(long id, String name) {
        return databaseClient.sql("SELECT id FROM arte_rbac_user WHERE id = :id AND user_name = :name FOR UPDATE")
                .bind("id", id).bind("name", name).mapValue(Long.class).one().hasElement();
    }

    Mono<Boolean> availableLoginName(String name) {
        return databaseClient.sql("SELECT account_id FROM arte_rbac_retired_user_name WHERE user_name = :name FOR UPDATE")
                .bind("name", name).mapValue(Long.class).one().hasElement().flatMap(retired -> {
                    if (retired) {
                        return Mono.just(false);
                    }
                    return databaseClient.sql("SELECT id FROM arte_rbac_relation WHERE source = :name AND "
                                    + USER_BINDINGS + " LIMIT 1 FOR UPDATE")
                            .bind("name", name).mapValue(Integer.class).one().hasElement().map(found -> !found);
                });
    }

    Mono<Void> retireLoginName(String oldName, long accountId) {
        return databaseClient.sql("INSERT INTO arte_rbac_retired_user_name (user_name, account_id) VALUES (:name, :id)")
                .bind("name", oldName).bind("id", accountId).then();
    }

    Mono<Void> transferUserBindings(String oldName, String newName) {
        return databaseClient.sql("UPDATE arte_rbac_relation SET source = :newName WHERE source = :oldName AND " + USER_BINDINGS)
                .bind("oldName", oldName).bind("newName", newName).then();
    }

    Mono<String> displayName(String name) {
        return databaseClient.sql("SELECT user_name FROM arte_rbac_user WHERE user_name = :name LIMIT 2")
                .bind("name", name).mapValue(String.class).all().collectList()
                .filter(names -> names.size() == 1).map(List::getFirst);
    }

    Mono<UserDto> display(String name) {
        return databaseClient.sql("""
                        SELECT id, user_name, status, mobile, email, description, row_version,
                               create_by, create_time, update_by, update_time
                        FROM arte_rbac_user WHERE user_name = :name LIMIT 2
                        """)
                .bind("name", name)
                .map((row, metadata) -> displayUser(row)).one();
    }

    private static UserDto displayUser(Row row) {
        UserDto user = new UserDto();
        user.setId(row.get("id", Long.class));
        user.setUserName(row.get("user_name", String.class));
        user.setStatus(StatusEnum.fromValue(Integer.parseInt(row.get("status", String.class))));
        user.setMobile(row.get("mobile", String.class));
        user.setEmail(row.get("email", String.class));
        user.setDescription(row.get("description", String.class));
        user.setRowVersion(row.get("row_version", Integer.class));
        user.setCreateBy(row.get("create_by", String.class));
        user.setCreateTime(row.get("create_time", LocalDateTime.class));
        user.setUpdateBy(row.get("update_by", String.class));
        user.setUpdateTime(row.get("update_time", LocalDateTime.class));
        return user;
    }

    Mono<Map<String, Collection<String>>> directRelations(String name) {
        return databaseClient.sql("""
                        SELECT 'user_to_operation' AS kind, target
                        FROM arte_rbac_relation
                        WHERE source = :name AND binding_type = 'user_to_operation'
                        UNION ALL
                        SELECT 'user_to_role' AS kind, r.role_code AS target
                        FROM arte_rbac_relation rr
                        JOIN arte_rbac_role r ON r.role_code = rr.target
                        WHERE rr.source = :name AND rr.binding_type = 'user_to_role' AND r.status = '1'
                        UNION ALL
                        SELECT 'user_to_menu' AS kind, m.menu_code AS target
                        FROM arte_rbac_relation rr
                        JOIN arte_rbac_menu m ON m.menu_code = rr.target
                        WHERE rr.source = :name AND rr.binding_type = 'user_to_menu' AND m.status = 1
                        ORDER BY kind, target
                        """)
                .bind("name", name)
                .map((row, metadata) -> Map.entry(row.get("kind", String.class), row.get("target", String.class)))
                .all().collectMultimap(Map.Entry::getKey, Map.Entry::getValue);
    }

    Mono<PageView<UserDto>> page(UserParam param, boolean includeAssignment, Locale locale) {
        long current = param.getCurrent(), size = param.getSize();
        if (current < 1 || size < 1) {
            return Mono.error(new IllegalArgumentException("invalid page bounds"));
        }
        long offset = Math.multiplyExact(current - 1, size);
        Map<String, Object> filters = new LinkedHashMap<String, Object>();
        addUserFilter(filters, "u.id = :id", param.getId());
        addUserFilter(filters, "u.user_name = :name", param.getUserName());
        addUserFilter(filters, "u.mobile = :mobile", param.getMobile());
        addUserFilter(filters, "u.email = :email", param.getEmail());
        addUserFilter(filters, "u.status = :status", param.getStatus() == null ? null : param.getStatus().getValue().toString());
        addUserFilter(filters, "u.create_by = :creator", param.getCreateBy());
        addUserFilter(filters, "u.create_time >= :floor", param.getCreateTimeFloor());
        addUserFilter(filters, "u.create_time <= :ceil", param.getCreateTimeCeil());
        String from = " FROM arte_rbac_user u";
        if (!filters.isEmpty()) {
            from += " WHERE " + String.join(" AND ", filters.keySet());
        }

        String assignment = includeAssignment ? """
                , EXISTS (SELECT 1 FROM arte_rbac_relation r WHERE r.target = :target AND r.binding_type = :relation
                            AND r.source = u.user_name AND BINARY r.source = BINARY u.user_name) AS assigned
                """ : "";
        DatabaseClient.GenericExecuteSpec records = bindUserFilters(databaseClient.sql("""
                SELECT u.id, u.user_name, u.status, u.mobile, u.email, u.description, u.row_version,
                       u.create_by, u.create_time, u.update_by, u.update_time
                """ + assignment + from + " ORDER BY u.id LIMIT :size OFFSET :offset"), filters)
                .bind("size", size).bind("offset", offset);
        if (includeAssignment) {
            records = records.bind("target", param.getTarget()).bind("relation", param.getRelationType().getValue());
        }
        Mono<List<UserDto>> page = records.map((row, metadata) -> {
            UserDto user = displayUser(row);
            if (includeAssignment && Long.valueOf(1).equals(row.get("assigned", Long.class))) {
                user.setAssigned(true);
            }
            return user;
        }).all().collectList();
        Mono<Long> count = bindUserFilters(databaseClient.sql("SELECT COUNT(*)" + from), filters).mapValue(Long.class).one();
        return count.flatMap(total ->
                (total <= offset ? Mono.just(List.<UserDto>of()) : page).map(rows -> {
                    PageView<UserDto> result = new PageView<UserDto>(locale);
                    result.setCurrent(current);
                    result.setSize(size);
                    result.setTotal(total);
                    result.setRecords(rows);
                    return result;
                }));
    }

    private static void addUserFilter(Map<String, Object> filters, String predicate, Object value) {
        if (value != null && (!(value instanceof String text) || CharSequenceUtil.isNotBlank(text))) {
            filters.put(predicate, value);
        }
    }

    private static DatabaseClient.GenericExecuteSpec bindUserFilters(DatabaseClient.GenericExecuteSpec query, Map<String, Object> filters) {
        for (Map.Entry<String, Object> filter : filters.entrySet()) {
            String predicate = filter.getKey();
            query = query.bind(predicate.substring(predicate.indexOf(':') + 1), filter.getValue());
        }
        return query;
    }

    Mono<UserOnlineInfo> login(String username) {
        return databaseClient.sql("""
                        SELECT id, user_name, create_time, password, mobile, email, status, security_epoch
                        FROM arte_rbac_user WHERE user_name = :name LIMIT 2
                        """).bind("name", username)
                .map((row, metadata) -> new UserOnlineInfo().setId(row.get("id", Long.class))
                        .setUserName(row.get("user_name", String.class)).setAccountCreatedAt(row.get("create_time", LocalDateTime.class))
                        .setSecurityEpoch(row.get("security_epoch", Long.class))
                        .setPassword(row.get("password", String.class)).setMobile(row.get("mobile", String.class))
                        .setEmail(row.get("email", String.class))
                        .setDepartments(List.of()).setGroups(List.of())
                        .setStatus("1".equals(row.get("status", String.class)) ? StatusEnum.DOING : null))
                .all().collectList().filter(matches -> matches.size() == 1).map(List::getFirst);
    }

    Mono<Long> currentSessionAccount(long id, String name, LocalDateTime createdAt, long epoch) {
        return activeAccount(id, name, createdAt, epoch, false).mapValue(Long.class).one();
    }

    Mono<Long> confirmLogin(UserOnlineInfo verified) {
        return databaseClient.sql("""
                        SELECT id FROM arte_rbac_user
                        WHERE id = :id AND BINARY user_name = BINARY :name AND create_time = :createdAt
                          AND status = :active AND security_epoch = :epoch AND BINARY password = BINARY :hash
                        """).bind("id", verified.getId()).bind("name", verified.getUserName())
                .bind("createdAt", verified.getAccountCreatedAt()).bind("active", StatusEnum.DOING.getValue().toString())
                .bind("epoch", verified.getSecurityEpoch()).bind("hash", verified.getPassword()).mapValue(Long.class).one();
    }

    Mono<Long> lockActiveAccount(long id, String name, LocalDateTime createdAt, long epoch) {
        return activeAccount(id, name, createdAt, epoch, true).mapValue(Long.class).one();
    }

    private DatabaseClient.GenericExecuteSpec activeAccount(long id, String name, LocalDateTime createdAt, long epoch, boolean lock) {
        return databaseClient.sql("""
                        SELECT id FROM arte_rbac_user
                        WHERE id = :id AND BINARY user_name = BINARY :name AND create_time = :createdAt
                          AND status = :active AND security_epoch = :epoch
                        """ + (lock ? " FOR UPDATE" : ""))
                .bind("id", id).bind("name", name).bind("createdAt", createdAt)
                .bind("active", StatusEnum.DOING.getValue().toString()).bind("epoch", epoch);
    }

    Mono<Map<String, Collection<String>>> inheritedRelations(String name, boolean includeInheritedMenus) {
        return databaseClient.sql("""
                        SELECT DISTINCT grants.binding_type, grants.target
                        FROM arte_rbac_relation membership
                        JOIN arte_rbac_role active_role ON active_role.role_code = membership.target AND active_role.status = '1'
                        JOIN arte_rbac_relation grants
                          ON grants.source = active_role.role_code
                          AND (grants.binding_type = 'role_to_operation'
                              OR (:includeMenus = 1 AND grants.binding_type = 'role_to_menu'))
                        WHERE membership.source = :name AND membership.binding_type = 'user_to_role'
                        """).bind("name", name).bind("includeMenus", includeInheritedMenus ? 1 : 0)
                .map((row, metadata) -> Map.entry(row.get("binding_type", String.class), row.get("target", String.class)))
                .all().collectMultimap(Map.Entry::getKey, Map.Entry::getValue);
    }

    Mono<Long> updatePassword(UserOnlineInfo verified, String newHash, long nextEpoch) {
        return databaseClient.sql("""
                                UPDATE arte_rbac_user
                                SET password = :newHash, security_epoch = :nextEpoch, update_by = :name, update_time = CURRENT_TIMESTAMP
                                WHERE id = :id AND BINARY user_name = BINARY :name AND create_time = :createdAt
                                  AND status = :active AND security_epoch = :epoch AND BINARY password = BINARY :oldHash
                                """)
                        .bind("newHash", newHash).bind("nextEpoch", nextEpoch).bind("id", verified.getId())
                        .bind("name", verified.getUserName()).bind("createdAt", verified.getAccountCreatedAt())
                        .bind("active", StatusEnum.DOING.getValue().toString()).bind("epoch", verified.getSecurityEpoch())
                        .bind("oldHash", verified.getPassword())
                        .fetch().rowsUpdated();
    }

    Mono<Void> insertDefaultTag(String name, String label, int position) {
        return databaseClient.sql("""
                                INSERT INTO arte_base_tag (name, status, order_id, create_by, update_by)
                                VALUES (:label, :status, :position, :name, :name)
                                """).bind("label", label)
                        .bind("status", StatusEnum.DOING.getValue().toString())
                        .bind("position", position).bind("name", name).then();
    }
}
