package com.arte.app.platform.article;

import com.arte.app.AIRichTextEditorApplication;
import com.arte.article.api.ArticleCommandService;
import com.arte.article.configuration.ArticleModuleConfiguration;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.article.transport.ArticleCapabilitiesController;
import com.arte.article.transport.ArticleCollaborationController;
import com.arte.article.transport.ArticleWritingController;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableReactiveMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArticleAssemblyTest {
    @Configuration(proxyBeanMethods = false)
    @EnableReactiveMethodSecurity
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
            var anonymous = new AnonymousAuthenticationToken("ac0", "anonymous",
                    List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
            assertThrows(AccessDeniedException.class, () -> controller.capabilities()
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(anonymous)).block(Duration.ofSeconds(3)));
            var user = new TestingAuthenticationToken("writer", "", "ROLE_USER");
            WebTestClient.bindToController(controller)
                    .webFilter((exchange, chain) -> chain.filter(exchange)
                            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(user)))
                    .build().get().uri("/article/capabilities").exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.data.implementationStage").isEqualTo("AC0")
                    .jsonPath("$.data.capabilities.writing").isEqualTo(false)
                    .jsonPath("$.data.capabilities.distributedImport").isEqualTo(false)
                    .jsonPath("$.data.capabilities.semanticSearch").isEqualTo(false);
        }
    }

    @Test
    void articleControllersAdvertiseImportWithoutAdditionalProperties() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean(ArticleWritingController.class, () -> new ArticleWritingController(null, null));
            ctx.registerBean(ArticleCollaborationController.class, () -> new ArticleCollaborationController(null, null, null));
            ctx.register(ArticleCapabilitiesController.class);
            ctx.refresh();

            ArticleCapabilitiesController capabilities = ctx.getBean(ArticleCapabilitiesController.class);
            assertTrue(capabilities.capabilities().block(Duration.ofSeconds(3)).getData()
                    .capabilities().get("distributedImport"));
        }
    }

    @Test
    void articleSchemaConfigurationAloneDoesNotCreateDatabaseInfrastructure() {
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(ArticlePersistenceConfiguration.class);
            ctx.refresh();
            assertTrue(ctx.getBeansOfType(ArticlePersistenceContext.class).isEmpty());
            assertTrue(ctx.getBeansOfType(io.r2dbc.spi.ConnectionFactory.class).isEmpty());
            assertTrue(ctx.getBeansOfType(org.springframework.transaction.ReactiveTransactionManager.class).isEmpty());
        }
    }
}
