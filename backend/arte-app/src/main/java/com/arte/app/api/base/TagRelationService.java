package com.arte.app.api.base;

import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.base.TagRelationDto;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * <p>
 * 标签关系表 服务类
 * </p>
 *
 * @author zhangsc
 * @since 2025-12-20
 */
public interface TagRelationService {

    Mono<Boolean> addRelation(String owner, TagRelationDto param);

    Mono<Boolean> deleteRelation(String owner, TagRelationDto param);

    Mono<List<TagDto>> relatedTags(String owner, TagRelationDto param);
}
