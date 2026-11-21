package com.arte.app.web.controller.dw;

import cn.hutool.core.lang.Assert;
import com.arte.app.api.dw.StickyService;
import com.arte.app.pojo.dw.StickyDto;
import com.arte.app.pojo.dw.param.StickyParam;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.i18n.MessageUtils;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.ResultContext;
import jakarta.annotation.Resource;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Locale;

/**
 * <p>
 * 便笺表 前端控制器
 * </p>
 *
 * @author zhangsc
 * @since 2025-06-20
 */
@RestController
@RequestMapping("/dw/sticky")
public class StickyController {

    private static final String TIP_ID_CANNOT_BLANK = "便笺 ID 不能为空";

    @Resource
    private StickyService stickyService;

    @RequestMapping("/listStickies")
    @PreAuthorize("hasAnyAuthority('admin','sticky:list')")
    public Mono<PageView<StickyDto>> listStickies(Authentication authentication, @RequestBody StickyParam param,
                                                 Locale locale) {
        return stickyService.listStickies(authentication.getName(), param, locale);
    }

    @RequestMapping("/getStickyById")
    @PreAuthorize("hasAnyAuthority('admin','sticky:list')")
    public Mono<ResultContext<StickyDto>> getStickyById(Authentication authentication, @RequestBody StickyDto param,
                                                        Locale locale) {
        return result(Mono.defer(() -> {
            Assert.notNull(param.getId(), MessageUtils.get(locale, "error.field.stickyQueryIdRequired"));
            return stickyService.getStickyById(authentication.getName(), param.getId());
        }), locale);
    }

    @RequestMapping("/addSticky")
    @PreAuthorize("hasAnyAuthority('admin','sticky:add')")
    public Mono<ResultContext<StickyDto>> addSticky(Authentication authentication, @RequestBody StickyDto param,
                                                    Locale locale) {
        return result(Mono.defer(() -> stickyService.addSticky(authentication.getName(), param)), locale);
    }

    @RequestMapping("/updateSticky")
    @PreAuthorize("hasAnyAuthority('admin','sticky:update')")
    public Mono<ResultContext<Boolean>> updateSticky(Authentication authentication, @RequestBody StickyDto param,
                                                    Locale locale) {
        Assert.notNull(param.getId(), TIP_ID_CANNOT_BLANK);
        return result(Mono.defer(() -> stickyService.updateSticky(authentication.getName(), param)), locale);
    }

    @RequestMapping("/resizeSticky")
    @PreAuthorize("hasAnyAuthority('admin','sticky:update')")
    public Mono<ResultContext<Boolean>> resizeSticky(Authentication authentication, @RequestBody StickyDto param,
                                                    Locale locale) {
        Assert.notNull(param.getId(), TIP_ID_CANNOT_BLANK);
        return result(Mono.defer(() -> stickyService.resizeSticky(authentication.getName(), param)), locale);
    }

    @RequestMapping("/orderSticky")
    @PreAuthorize("hasAnyAuthority('admin','sticky:update')")
    public Mono<ResultContext<Boolean>> orderSticky(Authentication authentication, @RequestBody StickyDto param,
                                                    Locale locale) {
        Assert.notNull(param.getId(), TIP_ID_CANNOT_BLANK);
        return result(Mono.defer(() -> stickyService.orderSticky(authentication.getName(), param)), locale);
    }

    @RequestMapping("/foldSticky")
    @PreAuthorize("hasAnyAuthority('admin','sticky:update')")
    public Mono<ResultContext<Boolean>> foldSticky(Authentication authentication, @RequestBody StickyDto param,
                                                    Locale locale) {
        Assert.notNull(param.getId(), TIP_ID_CANNOT_BLANK);
        return result(Mono.defer(() -> stickyService.foldSticky(authentication.getName(), param)), locale);
    }

    @RequestMapping("/switchThemeColor")
    @PreAuthorize("hasAnyAuthority('admin','sticky:update')")
    public Mono<ResultContext<Boolean>> switchThemeColor(Authentication authentication, @RequestBody StickyDto param,
                                                    Locale locale) {
        Assert.notNull(param.getId(), TIP_ID_CANNOT_BLANK);
        return result(Mono.defer(() -> stickyService.switchThemeColor(authentication.getName(), param)), locale);
    }

    @RequestMapping("/deleteSticky")
    @PreAuthorize("hasAnyAuthority('admin','sticky:delete')")
    public Mono<ResultContext<Boolean>> deleteSticky(Authentication authentication, @RequestBody StickyDto param,
                                                    Locale locale) {
        Assert.notNull(param.getId(), TIP_ID_CANNOT_BLANK);
        return result(Mono.defer(() -> stickyService.deleteSticky(authentication.getName(), param)), locale);
    }

    private static <T> Mono<ResultContext<T>> result(Mono<T> operation, Locale locale) {
        return operation.map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale))
                .switchIfEmpty(Mono.fromSupplier(() -> ResultContext.success(null, ResultCodeEnum.SUCCESS, locale)))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }
}
