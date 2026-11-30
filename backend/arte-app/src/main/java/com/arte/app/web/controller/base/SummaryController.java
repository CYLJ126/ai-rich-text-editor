package com.arte.app.web.controller.base;

import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.i18n.MessageUtils;

import cn.hutool.core.lang.Assert;
import com.arte.app.api.base.SummaryService;
import com.arte.app.pojo.base.SummaryDto;
import com.arte.core.pojo.ResultContext;
import jakarta.annotation.Resource;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Locale;

/**
 * <p>
 * 总结内容表 前端控制器
 * </p>
 *
 * @author zhangsc
 * @since 2025-02-08
 */
@RestController
@RequestMapping("/base/summary")
public class SummaryController {

    @Resource
    private SummaryService summaryService;

    @PostMapping("/saveSummary")
    @PreAuthorize("hasAnyAuthority('admin','summary:add')")
    public Mono<ResultContext<Boolean>> saveSummary(@RequestBody SummaryDto param, Locale locale) {
        Assert.notNull(param.getTargetId(), MessageUtils.get("error.field.summaryTargetIdRequired"));
        Assert.notNull(param.getType(), MessageUtils.get("error.field.summaryTargetTypeRequired"));
        return summaryService.saveSummary(param).map(saved -> ResultContext.success(saved, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getSummaryByTargetIdAndType")
    @PreAuthorize("hasAnyAuthority('admin','summary:list')")
    public Mono<ResultContext<SummaryDto>> getSummaryByTargetIdAndType(@RequestBody SummaryDto param, Locale locale) {
        Assert.notNull(param.getTargetId(), MessageUtils.get("error.field.summaryTargetIdRequired"));
        Assert.notNull(param.getType(), MessageUtils.get("error.field.summaryTargetTypeRequired"));
        return summaryService.getSummaryByTargetIdAndType(param.getTargetId(), param.getType())
                .map(summary -> ResultContext.success(summary, ResultCodeEnum.SUCCESS, locale))
                .defaultIfEmpty(ResultContext.success(null, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/formatContent")
    @PreAuthorize("hasAnyAuthority('admin','summary:format')")
    public Mono<ResultContext<String>> formatContent(@RequestBody SummaryDto param) {
        return Mono.fromSupplier(() -> {
            Assert.notNull(param.getContent(), MessageUtils.get("error.field.contentRequired"));
            Assert.notNull(param.getOperationType(), MessageUtils.get("error.field.operationTypeRequired"));
            return ResultContext.wrap(param.getContent(), param.getOperationType(), summaryService::formatContent);
        });
    }

}
