package com.arte.app.platform.article;

import com.arte.app.AIRichTextEditorApplication;
import com.arte.app.platform.persistence.JdbcPublicTransactionRunner;
import com.arte.article.api.ArticleCommandService;
import com.arte.article.configuration.ArticleModuleConfiguration;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.article.transport.ArticleCapabilitiesController;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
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
    void articlePersistenceUsesTheSamePhysicalConnectionAndRollbackAsPlatform() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:ac0_assembly;DB_CLOSE_DELAY=-1", "sa", "");
        var legacy = new DriverManagerDataSource("jdbc:h2:mem:ac0_legacy", "sa", "");
        var tx = new JdbcPublicTransactionRunner(ds, new DataSourceTransactionManager(ds), 5);
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("ac0",
                    Map.of("arte.platform.workspace.enabled", "true")));
            ctx.registerBean("appDataSource", DataSource.class, () -> ds);
            ctx.registerBean("legacyRoutingDataSource", DataSource.class, () -> legacy, bd -> bd.setPrimary(true));
            ctx.registerBean("platformTransactionRunner", JdbcPublicTransactionRunner.class, () -> tx);
            ctx.register(ArticlePersistenceConfiguration.class);
            ctx.refresh();
            var article = ctx.getBean(ArticlePersistenceContext.class);
            assertSame(ds, article.dataSource());
            assertSame(tx, article.transactions());
            var jdbc = new JdbcTemplate(article.dataSource());
            jdbc.execute("CREATE TABLE article_transaction_probe(id INT PRIMARY KEY)");
            assertThrows(IllegalStateException.class, () -> tx.required(() -> {
                article.transactions().requireWritable();
                jdbc.update("INSERT INTO article_transaction_probe VALUES(1)");
                throw new IllegalStateException("rollback platform and article writes");
            }));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM article_transaction_probe", Integer.class));
        }
    }
}
