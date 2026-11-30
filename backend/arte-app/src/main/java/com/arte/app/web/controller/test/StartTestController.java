package com.arte.app.web.controller.test;

import org.springframework.security.access.prepost.PreAuthorize;
import com.arte.core.cache.CacheManager;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import reactor.core.publisher.Mono;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/2/25 22:15 ✾
 */
@Slf4j
@RestController
@ConditionalOnProperty(name = "arte.diagnostics.start-test-enabled", havingValue = "true")
@RequestMapping("/test")
public class StartTestController {

    @Resource
    private ApplicationContext applicationContext;

    @Resource
    private CacheManager cacheManager;

    @PreAuthorize("hasAnyAuthority('admin','rbac:grant')")
    @GetMapping(value = "/start", produces = "application/json")
    @ResponseBody
    public Mono<Map<String, Object>> start() {
        Map<String, Object> result = new HashMap<>();
        // 检查所有 ServletRegistrationBean
        String[] beanNames = applicationContext.getBeanNamesForType(ServletRegistrationBean.class);
        result.put("servletBeans", Arrays.asList(beanNames));
        // 检查缓存管理器
        return Mono.defer(() -> {
            var testCache = cacheManager.getCache("testCache", String.class, MyTestCacheDto.class);
            return testCache.put("testAAA", new MyTestCacheDto("testAAA", "testValue", LocalDateTime.now()))
                    .then(testCache.get("testAAA"))
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException("Cache diagnostic value missing")))
                    .map(value -> {
                        result.put("testAAA", value);
                        result.put("testCacheExists", true);
                        return result;
                    });
        }).onErrorResume(failure -> {
            log.error("检查缓存管理器失败", failure);
            result.put("testCacheExists", false);
            result.put("testCacheError", failure.getMessage());
            return Mono.just(result);
        });
    }

    public record MyTestCacheDto(String key, String value, LocalDateTime time) {
    }
}
