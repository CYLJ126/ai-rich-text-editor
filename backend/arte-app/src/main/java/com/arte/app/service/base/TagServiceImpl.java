package com.arte.app.service.base;

import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.base.TagService;
import com.arte.app.common.enums.TagTypeEnum;
import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.base.TagPo;
import com.arte.app.pojo.base.param.TagParam;
import com.arte.core.spi.platform.PublicTransactionRunner;
import jakarta.annotation.Resource;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 个人标签查询和写入
 *
 * @author zhangsc
 * @since 2025-02-08
 */
@Service
public class TagServiceImpl implements TagService {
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

    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner transactions;

    @Override
    public Mono<List<TagDto>> listTags(String owner, TagParam param) {
        return filtered(owner, param, param.getFatherIds(), false).map((row, metadata) -> TagRelationServiceImpl.tag(row))
                .all().collectList();
    }

    @Override
    public Mono<List<TagDto>> listRecursive(String owner, TagParam param) {
        return transactions.readOnly(() -> {
            Set<Integer> requestedParents = param.getFatherIds() == null ? Set.of() : param.getFatherIds();
            if (!requestedParents.isEmpty() || param.getTagTypes() == null || param.getTagTypes().isEmpty()) {
                return tree(owner, param, requestedParents);
            }
            List<String> names = param.getTagTypes().stream().map(TagTypeEnum::getDescription).toList();
            return databaseClient.sql("""
                            SELECT id FROM arte_base_tag WHERE BINARY create_by = BINARY :owner AND name IN (:names)
                            """).bind("owner", owner).bind("names", names).mapValue(Integer.class).all().collectList()
                    .flatMap(ids -> ids.isEmpty() ? Mono.just(List.of()) : tree(owner, param, new HashSet<>(ids)));
        });
    }

    private Mono<List<TagDto>> tree(String owner, TagParam param, Set<Integer> parents) {
        return filtered(owner, param, parents, true).map((row, metadata) -> TagRelationServiceImpl.tag(row)).all()
                .collectList().flatMap(tags -> {
                    if (tags.isEmpty() || param.getSourceId() == null) {
                        return Mono.just(toTree(tags, parents, Set.of()));
                    }
                    return databaseClient.sql("""
                                    SELECT relation.tag_id FROM arte_base_tag_relation relation
                                    JOIN arte_base_tag tag ON tag.id = relation.tag_id
                                    WHERE relation.source_id = :source AND BINARY tag.create_by = BINARY :owner
                                    """).bind("source", param.getSourceId()).bind("owner", owner).mapValue(Integer.class)
                            .all().collect(Collectors.toSet()).map(checked -> toTree(tags, parents, checked));
                });
    }

    private DatabaseClient.GenericExecuteSpec filtered(String owner, TagParam param, Set<Integer> parents,
                                                        boolean recursive) {
        StringBuilder where = new StringBuilder(" WHERE BINARY create_by = BINARY :owner");
        if (param.getId() != null) where.append(" AND id = :id");
        if (CharSequenceUtil.isNotBlank(param.getName())) where.append(" AND name = :name");
        if (param.getStatus() != null) where.append(" AND status = :status");
        boolean descriptionFilter = recursive && CharSequenceUtil.isNotEmpty(param.getDescription());
        if (descriptionFilter) where.append(" AND description LIKE CONCAT('%', :description, '%')");
        boolean parentFilter = parents != null && !parents.isEmpty();
        if (parentFilter) where.append(" AND father_id IN (:parents)");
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
        var query = databaseClient.sql(sql + " ORDER BY order_id, id" + (recursive ? " LIMIT 9999" : ""))
                .bind("owner", owner);
        if (param.getId() != null) query = query.bind("id", param.getId());
        if (CharSequenceUtil.isNotBlank(param.getName())) query = query.bind("name", param.getName());
        if (param.getStatus() != null) query = query.bind("status", param.getStatus().getValue().toString());
        if (descriptionFilter) query = query.bind("description", param.getDescription());
        if (parentFilter) query = query.bind("parents", parents);
        return query;
    }

    private List<TagDto> toTree(List<TagDto> tags, Set<Integer> parents, Set<Integer> checked) {
        var byId = tags.stream().collect(Collectors.toMap(TagPo::getId, Function.identity()));
        List<TagDto> roots = new ArrayList<>();
        for (TagDto tag : tags) {
            if (checked.contains(tag.getId())) tag.setChecked(true);
            if (tag.getFatherId() == null || parents.contains(tag.getFatherId())) {
                roots.add(tag);
                continue;
            }
            TagDto parent = byId.get(tag.getFatherId());
            if (parent != null) {
                if (parent.getChildren() == null) parent.setChildren(new ArrayList<>());
                parent.getChildren().add(tag);
            }
        }
        return roots;
    }

    @Override
    public Mono<Boolean> addTag(String owner, TagDto tag) {
        return transactions.required(() -> lockOwner(owner).flatMap(ignored -> ownedParent(owner, tag.getFatherId()))
                .filter(Boolean::booleanValue).flatMap(ignored -> nextOrder(owner, tag))
                .flatMap(order -> {
                    var query = databaseClient.sql("""
                                    INSERT INTO arte_base_tag (name, status, order_id, description, father_id, create_by, update_by)
                                    VALUES (:name, :status, :order, :description, :father, :owner, :owner)
                                    """).bind("name", tag.getName()).bind("order", order).bind("owner", owner);
                    return bindTagFields(query, tag).fetch().rowsUpdated().map(rows -> rows == 1);
                }).defaultIfEmpty(false));
    }

    private Mono<Integer> nextOrder(String owner, TagDto tag) {
        if (tag.getOrderId() != null) return Mono.just(tag.getOrderId());
        var query = databaseClient.sql("""
                        SELECT COALESCE(MAX(order_id), 0) + 1 FROM arte_base_tag
                        WHERE BINARY create_by = BINARY :owner AND father_id <=> :father
                        """).bind("owner", owner);
        return bindNullable(query, "father", tag.getFatherId(), Integer.class).mapValue(Integer.class).one();
    }

    @Override
    public Mono<Boolean> updateTag(String owner, TagDto tag) {
        if (tag.getId() == null) return Mono.just(false);
        return transactions.required(() -> lockOwner(owner).flatMap(ignored -> ownedParent(owner, tag.getFatherId()))
                .filter(Boolean::booleanValue).flatMap(ignored -> noCycle(owner, tag))
                .filter(Boolean::booleanValue).flatMap(ignored -> {
                    var query = databaseClient.sql("""
                                    UPDATE arte_base_tag SET name = COALESCE(:name, name), status = COALESCE(:status, status),
                                        order_id = COALESCE(:order, order_id), description = COALESCE(:description, description),
                                        father_id = COALESCE(:father, father_id), update_by = :owner, update_time = CURRENT_TIMESTAMP
                                    WHERE BINARY create_by = BINARY :owner AND id = :id
                                    """).bind("owner", owner).bind("id", tag.getId());
                    query = bindNullable(query, "name", tag.getName(), String.class);
                    query = bindNullable(query, "order", tag.getOrderId(), Integer.class);
                    return bindTagFields(query, tag).fetch().rowsUpdated().map(rows -> rows == 1);
                }).defaultIfEmpty(false));
    }

    private Mono<Boolean> ownedParent(String owner, Integer id) {
        if (id == null) return Mono.just(true);
        return databaseClient.sql("SELECT id FROM arte_base_tag WHERE BINARY create_by = BINARY :owner AND id = :id")
                .bind("owner", owner).bind("id", id).mapValue(Integer.class).one().hasElement();
    }

    private Mono<Boolean> noCycle(String owner, TagDto tag) {
        if (tag.getFatherId() == null) return Mono.just(true);
        return databaseClient.sql(DESCENDANTS + "SELECT id FROM descendants WHERE id = :father")
                .bind("owner", owner).bind("id", tag.getId()).bind("father", tag.getFatherId()).mapValue(Integer.class)
                .one().hasElement().map(descendant -> !descendant);
    }

    @Override
    public Mono<Boolean> reorderTags(String owner, List<TagDto> tags) {
        if (tags.isEmpty()) return Mono.just(false);
        List<Integer> ids = tags.stream().map(TagPo::getId).toList();
        if (ids.contains(null) || new HashSet<>(ids).size() != ids.size()) return Mono.just(false);
        return transactions.required(() -> lockOwner(owner).then(databaseClient.sql("""
                        SELECT id FROM arte_base_tag WHERE BINARY create_by = BINARY :owner AND id IN (:ids)
                        """).bind("owner", owner).bind("ids", ids).mapValue(Integer.class).all().count())
                .filter(count -> count == ids.size())
                .flatMap(ignored -> Flux.fromIterable(ids).index().concatMap(entry -> databaseClient.sql("""
                                UPDATE arte_base_tag SET order_id = :order, update_by = :owner, update_time = CURRENT_TIMESTAMP
                                WHERE BINARY create_by = BINARY :owner AND id = :id
                                """).bind("order", Math.toIntExact(entry.getT1() + 1)).bind("owner", owner)
                        .bind("id", entry.getT2()).then()).then(Mono.just(true))).defaultIfEmpty(false));
    }

    @Override
    public Mono<Boolean> removeRecursive(String owner, Integer id) {
        if (id == null) return Mono.just(false);
        return transactions.required(() -> lockOwner(owner).then(databaseClient.sql(DESCENDANTS + """
                        SELECT tag.id FROM arte_base_tag tag JOIN descendants on tag.id = descendants.id
                        ORDER BY tag.id FOR UPDATE
                        """).bind("owner", owner).bind("id", id).mapValue(Integer.class).all().collectList())
                .filter(ids -> !ids.isEmpty())
                .flatMap(ids -> databaseClient.sql("DELETE FROM arte_base_tag_relation WHERE tag_id IN (:ids)")
                        .bind("ids", ids).then().then(databaseClient.sql("DELETE FROM arte_base_tag WHERE id IN (:ids)")
                                .bind("ids", ids).fetch().rowsUpdated()).map(rows -> rows > 0))
                .defaultIfEmpty(false));
    }

    private Mono<Long> lockOwner(String owner) {
        return databaseClient.sql("""
                        SELECT id FROM arte_rbac_user
                        WHERE user_name = :owner AND BINARY user_name = BINARY :owner AND status = '1' FOR UPDATE
                        """).bind("owner", owner).mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(() -> new AccessDeniedException("Tag owner unavailable")));
    }

    private DatabaseClient.GenericExecuteSpec bindTagFields(DatabaseClient.GenericExecuteSpec query, TagDto tag) {
        var status = tag.getStatus() == null ? null : tag.getStatus().getValue().toString();
        query = bindNullable(query, "status", status, String.class);
        query = bindNullable(query, "description", tag.getDescription(), String.class);
        return bindNullable(query, "father", tag.getFatherId(), Integer.class);
    }

    private <T> DatabaseClient.GenericExecuteSpec bindNullable(DatabaseClient.GenericExecuteSpec query, String name,
                                                              T value, Class<T> type) {
        return value == null ? query.bindNull(name, type) : query.bind(name, value);
    }
}
