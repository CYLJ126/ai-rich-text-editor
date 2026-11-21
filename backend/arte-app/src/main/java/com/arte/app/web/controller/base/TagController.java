package com.arte.app.web.controller.base;

import com.arte.app.api.base.TagService;
import com.arte.app.pojo.base.TagDto;
import com.arte.app.pojo.base.param.TagParam;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.StatusEnum;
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
 * 标签表 前端控制器
 * </p>
 *
 * @author zhangsc
 * @since 2025-02-08
 */
@RestController
@RequestMapping("/base/tag")
public class TagController {

    @Resource
    private TagService tagService;

    @PostMapping("/listTags")
    @PreAuthorize("hasAnyAuthority('admin','tag:list')")
    public Mono<ResultContext<List<TagDto>>> listTags(Authentication authentication, @RequestBody TagParam param,
                                                        Locale locale) {
        return tagService.listTags(authentication.getName(), param)
                .map(tags -> ResultContext.success(tags, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/listRecursive")
    @PreAuthorize("hasAnyAuthority('admin','tag:list')")
    public Mono<ResultContext<List<TagDto>>> listRecursive(Authentication authentication, @RequestBody TagParam param,
                                                             Locale locale) {
        param.setStatus(StatusEnum.DOING);
        return tagService.listRecursive(authentication.getName(), param)
                .map(tags -> ResultContext.success(tags, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/addTag")
    @PreAuthorize("hasAnyAuthority('admin','tag:add')")
    public Mono<ResultContext<Boolean>> addTag(Authentication authentication, @RequestBody TagDto param, Locale locale) {
        return write(tagService.addTag(authentication.getName(), param), locale);
    }

    @PostMapping("/updateTag")
    @PreAuthorize("hasAnyAuthority('admin','tag:update')")
    public Mono<ResultContext<Boolean>> updateTag(Authentication authentication, @RequestBody TagDto param, Locale locale) {
        return write(tagService.updateTag(authentication.getName(), param), locale);
    }

    @PostMapping("/deleteTag")
    @PreAuthorize("hasAnyAuthority('admin','tag:delete')")
    public Mono<ResultContext<Boolean>> deleteTag(Authentication authentication, @RequestBody TagParam param, Locale locale) {
        return write(tagService.removeRecursive(authentication.getName(), param.getId()), locale);
    }

    @PostMapping("/reorderTags")
    @PreAuthorize("hasAnyAuthority('admin','tag:update')")
    public Mono<ResultContext<Boolean>> reorderTags(Authentication authentication, @RequestBody List<TagDto> list,
                                                      Locale locale) {
        return tagService.reorderTags(authentication.getName(), list)
                .map(reordered -> ResultContext.success(reordered, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    private static Mono<ResultContext<Boolean>> write(Mono<Boolean> operation, Locale locale) {
        return operation.map(written -> written ? ResultContext.success(Boolean.TRUE, ResultCodeEnum.SUCCESS, locale)
                : ResultContext.<Boolean>fail(ResultCodeEnum.FAIL, locale));
    }
}
