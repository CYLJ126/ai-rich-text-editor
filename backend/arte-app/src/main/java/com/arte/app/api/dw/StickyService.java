package com.arte.app.api.dw;

import com.arte.app.pojo.dw.StickyDto;
import com.arte.app.pojo.dw.param.StickyParam;
import com.arte.core.pojo.PageView;
import reactor.core.publisher.Mono;

import java.util.Locale;

/**
 * 个人便笺服务
 *
 * @author zhangsc
 * @since 2025-06-20
 */
public interface StickyService {
    Mono<PageView<StickyDto>> listStickies(String owner, StickyParam param, Locale locale);

    Mono<StickyDto> getStickyById(String owner, int id);

    Mono<StickyDto> addSticky(String owner, StickyDto param);

    Mono<Boolean> updateSticky(String owner, StickyDto param);

    Mono<Boolean> resizeSticky(String owner, StickyDto param);

    Mono<Boolean> orderSticky(String owner, StickyDto param);

    Mono<Boolean> foldSticky(String owner, StickyDto param);

    Mono<Boolean> switchThemeColor(String owner, StickyDto param);

    Mono<Boolean> deleteSticky(String owner, StickyDto param);
}
