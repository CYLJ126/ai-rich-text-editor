package com.arte.app.service.base;

import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.base.param.TagParam;
import com.arte.core.enums.StatusEnum;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

/**
 * 读取个人标签，并在调用方的事务中锁定账号、检查层级和写入标签。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 10:39 ✾
 */
final class R2dbcPrivateTagStore {
    private static final String COLUMNS =
            "id, name, status, order_id, description, father_id, create_by, update_by, create_time, update_time";
    private static final String DESCENDANTS = """
            WITH RECURSIVE descendants AS (
                SELECT id FROM arte_base_tag WHERE BINARY create_by = BINARY :owner AND id = :id
                UNION DISTINCT
                SELECT child.id FROM arte_base_tag child JOIN descendants parent ON child.father_id = parent.id
                WHERE BINARY child.create_by = BINARY :owner
            )
            """;

    private final DatabaseClient database;

    R2dbcPrivateTagStore(DatabaseClient database) {
        this.database = database;
    }

    /** 按查询条件读取标签，递归查询时由匹配节点展开本人子树。 */
    Flux<TagDto> list(String owner, TagParam param, Set<Integer> parents, boolean recursive) {
        StringBuilder where = new StringBuilder(" WHERE BINARY create_by = BINARY :owner");
        if (param.getId() != null) {
            where.append(" AND id = :id");
        }
        if (CharSequenceUtil.isNotBlank(param.getName())) {
            where.append(" AND name = :name");
        }
        if (param.getStatus() != null) {
            where.append(" AND status = :status");
        }
        boolean descriptionFilter = recursive && CharSequenceUtil.isNotEmpty(param.getDescription());
        if (descriptionFilter) {
            where.append(" AND description LIKE CONCAT('%', :description, '%')");
        }
        boolean parentFilter = parents != null && !parents.isEmpty();
        if (parentFilter) {
            where.append(" AND father_id IN (:parents)");
        }
        String sql = "SELECT " + COLUMNS + " FROM arte_base_tag" + where;
        if (recursive) {
            sql = """
                    WITH RECURSIVE selected_tags AS (
                        %s
                        UNION DISTINCT
                        SELECT %s FROM arte_base_tag child JOIN selected_tags parent ON child.father_id = parent.id
                        WHERE BINARY child.create_by = BINARY :owner
                    )
                    SELECT %s FROM selected_tags
                    """.formatted(sql, "child." + COLUMNS.replace(", ", ", child."), COLUMNS);
        }
        DatabaseClient.GenericExecuteSpec query = database.sql(sql + " ORDER BY order_id, id" + (recursive ? " LIMIT 9999" : ""))
                .bind("owner", owner);
        if (param.getId() != null) {
            query = query.bind("id", param.getId());
        }
        if (CharSequenceUtil.isNotBlank(param.getName())) {
            query = query.bind("name", param.getName());
        }
        if (param.getStatus() != null) {
            query = query.bind("status", param.getStatus().getValue().toString());
        }
        if (descriptionFilter) {
            query = query.bind("description", param.getDescription());
        }
        if (parentFilter) {
            query = query.bind("parents", parents);
        }
        return query.map((row, metadata) -> tag(row)).all();
    }

    /** 读取当前账号下与指定名称匹配的标签 ID。 */
    Flux<Integer> findIdsByNames(String owner, List<String> names) {
        return database.sql("""
                        SELECT id FROM arte_base_tag WHERE BINARY create_by = BINARY :owner AND name IN (:names)
                        """).bind("owner", owner).bind("names", names).mapValue(Integer.class).all();
    }

    /** 锁定启用的账号行，串行化同一账号的标签结构写入。 */
    Mono<Long> lockOwner(String owner) {
        return database.sql("""
                        SELECT id FROM arte_rbac_user
                        WHERE user_name = :owner AND BINARY user_name = BINARY :owner AND status = '1' FOR UPDATE
                        """).bind("owner", owner).mapValue(Long.class).one();
    }

    /** 确认指定标签归当前账号。 */
    Mono<Boolean> existsOwned(String owner, Integer id) {
        return database.sql("SELECT id FROM arte_base_tag WHERE BINARY create_by = BINARY :owner AND id = :id")
                .bind("owner", owner).bind("id", id).mapValue(Integer.class).one().hasElement();
    }

    /** 读取同级标签的下一个排序值，空父 ID 对应根层。 */
    Mono<Integer> nextOrder(String owner, Integer fatherId) {
        DatabaseClient.GenericExecuteSpec query = database.sql("""
                        SELECT COALESCE(MAX(order_id), 0) + 1 FROM arte_base_tag
                        WHERE BINARY create_by = BINARY :owner AND father_id <=> :father
                        """).bind("owner", owner);
        return bindNullable(query, "father", fatherId, Integer.class).mapValue(Integer.class).one();
    }

    /** 新增标签并设置创建人与更新人。 */
    Mono<Long> insert(String owner, TagDto tag, int order) {
        DatabaseClient.GenericExecuteSpec query = database.sql("""
                        INSERT INTO arte_base_tag (name, status, order_id, description, father_id, create_by, update_by)
                        VALUES (:name, :status, :order, :description, :father, :owner, :owner)
                        """).bind("name", tag.getName()).bind("order", order).bind("owner", owner);
        return bindTagFields(query, tag).fetch().rowsUpdated();
    }

    /** 检查候选父节点是否在当前标签的本人子树内，子树包含根节点本身。 */
    Mono<Boolean> containsDescendant(String owner, Integer id, Integer fatherId) {
        return database.sql(DESCENDANTS + "SELECT id FROM descendants WHERE id = :father")
                .bind("owner", owner).bind("id", id).bind("father", fatherId).mapValue(Integer.class)
                .one().hasElement();
    }

    /** 更新本人标签，空参数沿用该字段当前值。 */
    Mono<Long> update(String owner, TagDto tag) {
        DatabaseClient.GenericExecuteSpec query = database.sql("""
                        UPDATE arte_base_tag SET name = COALESCE(:name, name), status = COALESCE(:status, status),
                            order_id = COALESCE(:order, order_id), description = COALESCE(:description, description),
                            father_id = COALESCE(:father, father_id), update_by = :owner, update_time = CURRENT_TIMESTAMP
                        WHERE BINARY create_by = BINARY :owner AND id = :id
                        """).bind("owner", owner).bind("id", tag.getId());
        query = bindNullable(query, "name", tag.getName(), String.class);
        query = bindNullable(query, "order", tag.getOrderId(), Integer.class);
        return bindTagFields(query, tag).fetch().rowsUpdated();
    }

    /** 统计请求 ID 中属于当前账号的标签数。 */
    Mono<Long> countOwned(String owner, List<Integer> ids) {
        return database.sql("""
                        SELECT id FROM arte_base_tag WHERE BINARY create_by = BINARY :owner AND id IN (:ids)
                        """).bind("owner", owner).bind("ids", ids).mapValue(Integer.class).all().count();
    }

    /** 更新本人标签的顺序和更新记录。 */
    Mono<Void> updateOrder(String owner, int id, int order) {
        return database.sql("""
                        UPDATE arte_base_tag SET order_id = :order, update_by = :owner, update_time = CURRENT_TIMESTAMP
                        WHERE BINARY create_by = BINARY :owner AND id = :id
                        """).bind("order", order).bind("owner", owner).bind("id", id).then();
    }

    /** 按 ID 顺序锁定本人标签及其本人后代。 */
    Flux<Integer> lockDescendants(String owner, Integer id) {
        return database.sql(DESCENDANTS + """
                        SELECT tag.id FROM arte_base_tag tag JOIN descendants on tag.id = descendants.id
                        ORDER BY tag.id FOR UPDATE
                        """).bind("owner", owner).bind("id", id).mapValue(Integer.class).all();
    }

    /** 删除调用方已在同一事务中锁定的标签。 */
    Mono<Long> deleteByIds(List<Integer> ids) {
        return database.sql("DELETE FROM arte_base_tag WHERE id IN (:ids)").bind("ids", ids).fetch().rowsUpdated();
    }

    /** 绑定新增和更新共用的可空字段。 */
    private static DatabaseClient.GenericExecuteSpec bindTagFields(DatabaseClient.GenericExecuteSpec query, TagDto tag) {
        String status = tag.getStatus() == null ? null : tag.getStatus().getValue().toString();
        query = bindNullable(query, "status", status, String.class);
        query = bindNullable(query, "description", tag.getDescription(), String.class);
        return bindNullable(query, "father", tag.getFatherId(), Integer.class);
    }

    /** 保留可空字段的列类型。 */
    private static <T> DatabaseClient.GenericExecuteSpec bindNullable(DatabaseClient.GenericExecuteSpec query, String name,
                                                                     T value, Class<T> type) {
        return value == null ? query.bindNull(name, type) : query.bind(name, value);
    }

    /** 映射平铺列表、树和关联查询共用的标签投影。 */
    static TagDto tag(Row row) {
        TagDto tag = new TagDto();
        tag.setId(row.get("id", Integer.class)).setName(row.get("name", String.class))
                .setOrderId(row.get("order_id", Integer.class)).setFatherId(row.get("father_id", Integer.class))
                .setDescription(row.get("description", String.class));
        String status = row.get("status", String.class);
        if (status != null) {
            tag.setStatus(StatusEnum.fromValue(Integer.parseInt(status)));
        }
        tag.setCreateBy(row.get("create_by", String.class));
        tag.setUpdateBy(row.get("update_by", String.class));
        tag.setCreateTime(row.get("create_time", LocalDateTime.class));
        tag.setUpdateTime(row.get("update_time", LocalDateTime.class));
        return tag;
    }
}
