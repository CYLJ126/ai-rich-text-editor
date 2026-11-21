package com.arte.app.platform.article;

import com.arte.app.AIRichTextEditorApplication;
import com.arte.article.api.ArticleCommandService;
import com.arte.article.configuration.ArticleModuleConfiguration;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.article.transport.ArticleCapabilitiesController;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ArticleAssemblyTest {
    @Configuration(proxyBeanMethods = false)
    @EnableMethodSecurity
    static class HttpSecurityFixture {
    }

    @Test
    void appImportsTheBaselineAndOnlyAuthenticatedCallersCanReadCapabilityStatus() throws Exception {
        assertTrue(List.of(AIRichTextEditorApplication.class.getAnnotation(Import.class).value())
                .contains(ArticleModuleConfiguration.class));
        try (var ctx = new AnnotationConfigApplicationContext(ArticleModuleConfiguration.class,
                ArticlePersistenceConfiguration.class, HttpSecurityFixture.class)) {
            assertTrue(ctx.getBeansOfType(ArticleCommandService.class).isEmpty());
            assertTrue(ctx.getBeansOfType(ArticlePersistenceContext.class).isEmpty());
            var controller = ctx.getBean(ArticleCapabilitiesController.class);
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new AnonymousAuthenticationToken("ac0", "anonymous",
                    List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
            SecurityContextHolder.setContext(context);
            assertThrows(AccessDeniedException.class, controller::capabilities);
            context.setAuthentication(new TestingAuthenticationToken("writer", "", "ROLE_USER"));
            MockMvcBuilders.standaloneSetup(controller).build()
                    .perform(get("/arte/article/capabilities").contextPath("/arte"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.implementationStage").value("AC0"))
                    .andExpect(jsonPath("$.data.capabilities.writing").value(false));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void articleSchemaConfigurationDoesNotCreateJdbcInfrastructure() {
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("article-schema",
                    Map.of("arte.platform.workspace.enabled", "true")));
            ctx.register(ArticlePersistenceConfiguration.class);
            ctx.refresh();
            assertTrue(ctx.getBeansOfType(ArticlePersistenceContext.class).isEmpty());
            assertTrue(ctx.getBeansOfType(DataSource.class).isEmpty());
            assertTrue(ctx.getBeansOfType(com.arte.core.spi.platform.JdbcTransactionRunner.class).isEmpty());
        }
    }
}
