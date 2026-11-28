package com.arte.ai.tool.management;

import com.arte.ai.application.tool.management.ToolManagementService;
import com.arte.ai.config.AiToolManagementConfiguration;
import com.arte.ai.spi.auth.ToolManagementAccess;
import com.arte.ai.web.controller.AiToolController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.security.access.prepost.PreAuthorize;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 开关关闭时没有管理路由／依赖；开启时没有宿主授权不能以空实现启动。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 12:52 ✾
 */
public class ToolManagementAssemblyTest {

    @Test
    public void bothSwitchesAreRequiredWithoutDependenciesOrStartupSideEffects() {
        for (var flags : List.of(Map.<String, Object>of(), Map.<String, Object>of("arte.ai-new.enabled", true), Map.<String, Object>of("arte.ai-new-tool.enabled", true))) {
            try (var c = new AnnotationConfigApplicationContext()) {
                c.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", flags));
                c.register(AiToolController.class, AiToolManagementConfiguration.class);
                c.refresh();
                assertTrue(c.getBeansOfType(AiToolController.class).isEmpty());
                assertTrue(c.getBeansOfType(ToolManagementService.class).isEmpty());
            }
        }
    }

    @Test
    public void enabledControllerWithoutHostAuthorizationFailsClosed() {
        try (var c = context()) {
            c.register(AiToolController.class);
            assertThrows(BeansException.class, c::refresh);
        }
    }

    @Test
    public void assemblyDoesNotAuthenticateReadSourcesOrWriteSql() {
        try (var c = context()) {
            c.registerBean(ToolManagementAccess.class, () -> auth -> {
                throw new AssertionError("No startup authentication");
            });
            c.register(AiToolController.class);
            c.refresh();
            assertNotNull(c.getBean(AiToolController.class));
        }
    }

    @Test
    public void everyRouteRequiresAuthenticationAndOnlyImplementedManagementRoutesExist() {
        assertEquals("isAuthenticated()", AnnotatedElementUtils.findMergedAnnotation(AiToolController.class, PreAuthorize.class).value());
        var routes = Arrays.stream(AiToolController.class.getDeclaredMethods()).map(m -> m.getAnnotation(org.springframework.web.bind.annotation.PostMapping.class))
                .filter(Objects::nonNull).flatMap(a -> Arrays.stream(a.value())).collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of("/listTools", "/getTool", "/listProviders", "/refreshLocalCatalog", "/validateTool",
                "/publishTool", "/setToolState", "/getToolHistory", "/listBindings", "/listActiveBindings", "/activateBinding",
                "/getBinding", "/getBindingRevision", "/saveBinding", "/prepareDefaultBinding", "/setBindingState",
                "/previewBindingUpgrade", "/upgradeBinding", "/getBindingHistory"), routes);
    }

    private AnnotationConfigApplicationContext context() {
        var c = new AnnotationConfigApplicationContext();
        c.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of("arte.ai-new.enabled", true, "arte.ai-new-tool.enabled", true)));
        c.registerBean(ToolManagementService.class, () -> new ToolManagementService(null, null, null, null, null, null, null, null));
        return c;
    }
}
