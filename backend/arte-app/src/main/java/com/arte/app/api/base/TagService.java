package com.arte.app.api.base;

import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.base.param.TagParam;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 个人标签服务
 *
 * @author zhangsc
 * @since 2025-02-08
 */
public interface TagService {

    Mono<List<TagDto>> listTags(String owner, TagParam param);

    Mono<List<TagDto>> listRecursive(String owner, TagParam param);

    Mono<Boolean> addTag(String owner, TagDto tag);

    Mono<Boolean> updateTag(String owner, TagDto tag);

    Mono<Boolean> reorderTags(String owner, List<TagDto> tags);

    Mono<Boolean> removeRecursive(String owner, Integer id);
}
