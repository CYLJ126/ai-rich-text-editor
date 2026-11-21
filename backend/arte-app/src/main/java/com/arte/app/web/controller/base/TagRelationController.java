package com.arte.app.web.controller.base;

import cn.hutool.core.lang.Assert;
import com.arte.app.api.base.TagRelationService;
import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.base.TagRelationDto;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.i18n.MessageUtils;
import com.arte.core.pojo.ResultContext;
import jakarta.annotation.Resource;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Locale;

/**
 * <p>
 * 标签关系表 前端控制器
 * </p>
 *
 * @author zhangsc
 * @since 2025-12-20
 */
@RestController
@RequestMapping("/tag-relation")
public class TagRelationController {

    @Resource
    private TagRelationService tagrelationService;

    @PostMapping("/addTagRelation")
    @PreAuthorize("hasAnyAuthority('admin','tagRelation:add')")
    public Mono<ResultContext<Boolean>> addTagRelation(Authentication authentication, @RequestBody TagRelationDto param, Locale locale) {
        Assert.notNull(param.getTagType(), MessageUtils.get("error.field.tagTypeRequired"));
        Assert.notNull(param.getTagId(), MessageUtils.get("error.field.tagIdRequired"));
        Assert.notNull(param.getSourceId(), MessageUtils.get("error.field.sourceIdRequired"));
        return Mono.defer(() -> tagrelationService.addRelation(authentication.getName(), param))
                .map(created -> ResultContext.success(created ? Boolean.TRUE : null, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/deleteTagRelation")
    @PreAuthorize("hasAnyAuthority('admin','tagRelation:delete')")
    public Mono<ResultContext<Boolean>> deleteTagRelationById(Authentication authentication, @RequestBody TagRelationDto param,
                                                            Locale locale) {
        validateScope(param);
        return Mono.defer(() -> tagrelationService.deleteRelation(authentication.getName(), param))
                .map(removed -> ResultContext.success(removed, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/listTagRelations")
    @PreAuthorize("hasAnyAuthority('admin','tagRelation:list')")
    public Mono<ResultContext<List<TagDto>>> listTagRelations(Authentication authentication, @RequestBody TagRelationDto param, Locale locale) {
        validateScope(param);
        return tagrelationService.relatedTags(authentication.getName(), param)
                .map(tags -> ResultContext.success(tags, ResultCodeEnum.SUCCESS, locale));
    }

    private static void validateScope(TagRelationDto param) {
        Assert.notNull(param.getTagType(), MessageUtils.get("error.field.tagTypeRequired"));
        Assert.notNull(param.getSourceId(), MessageUtils.get("error.field.sourceObjectIdRequired"));
    }

}
