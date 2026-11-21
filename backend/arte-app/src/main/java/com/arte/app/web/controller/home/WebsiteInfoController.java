package com.arte.app.web.controller.home;

import com.arte.core.i18n.MessageUtils;

import cn.hutool.core.lang.Assert;
import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.home.WebsiteInfoService;
import com.arte.app.common.enums.WebsiteInfoTypeEnum;
import com.arte.app.pojo.home.website.WebsiteInfoDto;
import com.arte.core.pojo.ResultContext;
import jakarta.annotation.Resource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Objects;

/**
 * <p>
 * 资讯网站信息 前端控制器
 * </p>
 *
 * @author zhangsc
 * @since 2025-04-12
 */
@RestController
@RequestMapping("/homePage/websiteInfo")
public class WebsiteInfoController {

    @Resource
    private WebsiteInfoService websiteInfoService;

    @PostMapping("/listWebsiteNews")
    @PreAuthorize("hasAnyAuthority('admin','website:list')")
    public Mono<ResultContext<List<WebsiteInfoDto>>> listWebsiteNews(@RequestBody WebsiteInfoDto param) {
        Assert.notNull(param.getTagName(), MessageUtils.get("error.field.newsTagNameRequired"));
        WebsiteInfoTypeEnum websiteInfoType = WebsiteInfoTypeEnum.getByLabel(param.getTagName());
        if (Objects.isNull(websiteInfoType)) {
            return Mono.just(ResultContext.fail("error.news.typeNotFound"));
        }
        param.setType(websiteInfoType.getValue());
        return websiteInfoService.listByType(param).map(ResultContext::success);
    }

    @PostMapping("/refreshNews")
    @PreAuthorize("hasAnyAuthority('admin','website:refresh')")
    public Mono<ResultContext<Boolean>> refreshNews() {
        return websiteInfoService.refreshNews().map(ResultContext::success);
    }

    @PostMapping("/getWebsiteLogo")
    @PreAuthorize("hasAnyAuthority('admin','website:list')")
    public Mono<ResponseEntity<org.springframework.core.io.Resource>> getWebsiteLogo(@RequestBody WebsiteInfoDto param) {
        Assert.notNull(param.getId(), MessageUtils.get("error.field.websiteIdRequired"));
        Assert.notNull(param.getLogoUrl(), "logo 地址不能为空");
        return websiteInfoService.getLogoImg(param).filter(imageBytes -> imageBytes.length != 0)
                .map(imageBytes -> ResponseEntity.ok()
                        .contentType(getMediaType(param.getLogoUrl()))
                        .<org.springframework.core.io.Resource>body(new ByteArrayResource(imageBytes)))
                .defaultIfEmpty(ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    private MediaType getMediaType(String url) {
        String suffix = CharSequenceUtil.subAfter(url, ".", true);
        if (CharSequenceUtil.equalsAnyIgnoreCase(suffix, "jpg", "jpeg")) {
            return MediaType.IMAGE_JPEG;
        } else if (CharSequenceUtil.equalsAnyIgnoreCase(suffix, "gif")) {
            return MediaType.IMAGE_GIF;
        } else if (CharSequenceUtil.equalsAnyIgnoreCase(suffix, "svg")) {
            return new MediaType("image", "svg+xml");
        }
        // 默认 png
        return MediaType.IMAGE_PNG;
    }

}
