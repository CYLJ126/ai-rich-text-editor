package com.arte.app.service.base;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.arte.app.api.base.TagRelationService;
import com.arte.app.mapper.base.TagRelationMapper;
import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.base.TagRelationDto;
import com.arte.app.pojo.base.TagRelationPo;
import com.arte.core.enums.StatusEnum;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import jakarta.annotation.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * <p>
 * 标签关系表 服务实现类
 * </p>
 *
 * @author zhangsc
 * @since 2025-12-20
 */
@Service
public class TagRelationServiceImpl extends ServiceImpl<TagRelationMapper, TagRelationDto> implements TagRelationService {
    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner transactions;

    @Override
    public List<TagRelationDto> listTagIds(List<Integer> sourceId) {
        QueryWrapper<TagRelationDto> tagIdsQueryWrapper = new QueryWrapper<>();
        tagIdsQueryWrapper.in(TagRelationPo.COL_SOURCE_ID, sourceId);
        return list(tagIdsQueryWrapper);
    }

    @Override
    public List<TagRelationDto> listSourceIds(Collection<Integer> tags) {
        QueryWrapper<TagRelationDto> sourceIdsQueryWrapper = new QueryWrapper<>();
        sourceIdsQueryWrapper.in(TagRelationPo.COL_TAG_ID, tags);
        return list(sourceIdsQueryWrapper);
    }

    @Override
    public Mono<Boolean> addRelation(String owner, TagRelationDto param) {
        String type = param.getTagType().getValue();
        var existing = databaseClient.sql("""
                        SELECT tag_type FROM arte_base_tag_relation WHERE tag_id = :tag AND source_id = :source FOR UPDATE
                        """).bind("tag", param.getTagId()).bind("source", param.getSourceId()).mapValue(String.class).one();
        return transactions.required(() -> databaseClient.sql("""
                        SELECT id FROM arte_base_tag WHERE id = :tag AND BINARY create_by = BINARY :owner FOR UPDATE
                        """).bind("tag", param.getTagId()).bind("owner", owner).mapValue(Integer.class).one()
                .switchIfEmpty(Mono.error(() -> new AccessDeniedException("Tag unavailable")))
                .then(existing).flatMap(savedType -> type.equals(savedType) ? Mono.just(false)
                        : Mono.error(new DuplicateKeyException("Source and tag are already bound")))
                .switchIfEmpty(Mono.defer(() -> databaseClient.sql("""
                                INSERT INTO arte_base_tag_relation (tag_type, tag_id, source_id) VALUES (:type, :tag, :source)
                                """).bind("type", type).bind("tag", param.getTagId()).bind("source", param.getSourceId())
                        .fetch().rowsUpdated().filter(count -> count == 1).switchIfEmpty(Mono.error(
                                () -> new IllegalStateException("Tag relation was not inserted"))).thenReturn(true))));
    }

    @Override
    public Mono<Boolean> deleteRelation(String owner, TagRelationDto param) {
        return transactions.required(() -> scoped(owner, param, """
                        DELETE relation FROM arte_base_tag_relation relation JOIN arte_base_tag tag ON tag.id = relation.tag_id
                        WHERE BINARY tag.create_by = BINARY :owner AND relation.tag_type = :type AND relation.source_id = :source
                          AND (:tag IS NULL OR relation.tag_id = :tag)
                        """).fetch().rowsUpdated().map(rows -> rows > 0));
    }

    @Override
    public Mono<List<TagDto>> relatedTags(String owner, TagRelationDto param) {
        return scoped(owner, param, """
                        SELECT tag.id, tag.name, tag.order_id, tag.status, tag.description, tag.father_id,
                               tag.create_by, tag.create_time, tag.update_by, tag.update_time
                        FROM arte_base_tag_relation relation JOIN arte_base_tag tag ON tag.id = relation.tag_id
                        WHERE BINARY tag.create_by = BINARY :owner AND relation.tag_type = :type AND relation.source_id = :source
                          AND (:tag IS NULL OR relation.tag_id = :tag) ORDER BY tag.id
                        """).map((row, metadata) -> tag(row)).all().collectList();
    }

    private DatabaseClient.GenericExecuteSpec scoped(String owner, TagRelationDto param, String sql) {
        var query = databaseClient.sql(sql).bind("owner", owner)
                .bind("type", param.getTagType().getValue()).bind("source", param.getSourceId());
        return param.getTagId() == null ? query.bindNull("tag", Integer.class) : query.bind("tag", param.getTagId());
    }

    static TagDto tag(Row row) {
        var tag = new TagDto();
        tag.setId(row.get("id", Integer.class)).setName(row.get("name", String.class))
                .setOrderId(row.get("order_id", Integer.class)).setFatherId(row.get("father_id", Integer.class))
                .setDescription(row.get("description", String.class));
        String status = row.get("status", String.class);
        if (status != null) tag.setStatus(StatusEnum.fromValue(Integer.parseInt(status)));
        tag.setCreateBy(row.get("create_by", String.class));
        tag.setUpdateBy(row.get("update_by", String.class));
        tag.setCreateTime(row.get("create_time", LocalDateTime.class));
        tag.setUpdateTime(row.get("update_time", LocalDateTime.class));
        return tag;
    }
}
