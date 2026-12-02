package com.arte.app.service.base;

import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.base.TagRelationDto;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

import static com.arte.app.service.base.R2dbcPrivateTagStore.tag;

/**
 * 读取个人标签关联，并在调用方事务中锁定和写入关联。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 10:39 ✾
 */
final class R2dbcPrivateTagRelationStore {
    private final DatabaseClient database;

    R2dbcPrivateTagRelationStore(DatabaseClient database) {
        this.database = database;
    }

    /** 读取标签树在指定来源上已选中的本人标签 ID。 */
    Flux<Integer> findLinkedTagIds(String owner, Integer sourceId) {
        return database.sql("""
                        SELECT relation.tag_id FROM arte_base_tag_relation relation
                        JOIN arte_base_tag tag ON tag.id = relation.tag_id
                        WHERE relation.source_id = :source AND BINARY tag.create_by = BINARY :owner
                        """).bind("source", sourceId).bind("owner", owner).mapValue(Integer.class).all();
    }

    /** 在修改关联前锁定该关联使用的本人标签。 */
    Mono<Integer> lockOwnedTag(String owner, Integer tagId) {
        return database.sql("""
                        SELECT id FROM arte_base_tag WHERE id = :tag AND BINARY create_by = BINARY :owner FOR UPDATE
                        """).bind("tag", tagId).bind("owner", owner).mapValue(Integer.class).one();
    }

    /** 按来源和标签唯一键锁定已有的关联并读取其类型。 */
    Mono<String> lockRelationType(Integer tagId, Integer sourceId) {
        return database.sql("""
                        SELECT tag_type FROM arte_base_tag_relation WHERE tag_id = :tag AND source_id = :source FOR UPDATE
                        """).bind("tag", tagId).bind("source", sourceId).mapValue(String.class).one();
    }

    /** 插入关联并返回受影响行数。 */
    Mono<Long> insert(String type, Integer tagId, Integer sourceId) {
        return database.sql("""
                        INSERT INTO arte_base_tag_relation (tag_type, tag_id, source_id) VALUES (:type, :tag, :source)
                        """).bind("type", type).bind("tag", tagId).bind("source", sourceId).fetch().rowsUpdated();
    }

    /** 删除同一事务中已锁定的标签对应的关联，以便随后删除标签。 */
    Mono<Void> deleteByTagIds(List<Integer> ids) {
        return database.sql("DELETE FROM arte_base_tag_relation WHERE tag_id IN (:ids)").bind("ids", ids).then();
    }

    /** 按当前账号、来源和类型删除关联，标签 ID 可用于限定单条关联。 */
    Mono<Long> deleteScoped(String owner, TagRelationDto param) {
        return scoped(owner, param, """
                        DELETE relation FROM arte_base_tag_relation relation JOIN arte_base_tag tag ON tag.id = relation.tag_id
                        WHERE BINARY tag.create_by = BINARY :owner AND relation.tag_type = :type AND relation.source_id = :source
                          AND (:tag IS NULL OR relation.tag_id = :tag)
                        """).fetch().rowsUpdated();
    }

    /** 按当前账号、来源和类型读取关联的标签，按标签 ID 排序。 */
    Flux<TagDto> findScoped(String owner, TagRelationDto param) {
        return scoped(owner, param, """
                        SELECT tag.id, tag.name, tag.order_id, tag.status, tag.description, tag.father_id,
                               tag.create_by, tag.create_time, tag.update_by, tag.update_time
                        FROM arte_base_tag_relation relation JOIN arte_base_tag tag ON tag.id = relation.tag_id
                        WHERE BINARY tag.create_by = BINARY :owner AND relation.tag_type = :type AND relation.source_id = :source
                          AND (:tag IS NULL OR relation.tag_id = :tag) ORDER BY tag.id
                        """).map((row, metadata) -> tag(row)).all();
    }

    /** 绑定关联查询与条件删除共用的范围。 */
    private DatabaseClient.GenericExecuteSpec scoped(String owner, TagRelationDto param, String sql) {
        DatabaseClient.GenericExecuteSpec query = database.sql(sql).bind("owner", owner)
                .bind("type", param.getTagType().getValue()).bind("source", param.getSourceId());
        return param.getTagId() == null ? query.bindNull("tag", Integer.class) : query.bind("tag", param.getTagId());
    }
}
