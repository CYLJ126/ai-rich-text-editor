package com.arte.app.platform.article;

import io.micrometer.core.instrument.MeterRegistry;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.R2dbcException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.r2dbc.connection.init.ConnectionFactoryInitializer;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 用应用 R2DBC 工厂核验当前启用的文章表。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ArticleSearchFallbackProperties.class)
public class ArticlePersistenceConfiguration {

    @Bean
    @ConditionalOnProperty(name = "arte.article.writing.enabled", havingValue = "true")
    ConnectionFactoryInitializer articleImportSchemaCheck(ConnectionFactory connectionFactory) {
        ConnectionFactoryInitializer initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(ArticlePersistenceConfiguration::prepareImportSchema);
        return initializer;
    }

    /** 仅缺少导入表时安装同一份建表脚本，已有表使用普通读权限校验。 */
    static Mono<Void> prepareImportSchema(Connection connection) {
        return checkImportTables(connection).onErrorResume(R2dbcException.class, error -> {
            if (error.getErrorCode() != 1146) {
                return Mono.error(error);
            }
            ClassPathResource script = new ClassPathResource("article-db/arte-article-import-task-ddl-mysql.sql");
            return new ResourceDatabasePopulator(script).populate(connection)
                    .onErrorMap(failure -> new IllegalStateException(
                            "缺少文章导入表。请通过数据库升级账号执行 arte-article-import-task-ddl-mysql.sql。", failure))
                    .then(checkImportTables(connection));
        }).then(Mono.defer(() -> probe(connection, "SELECT security_epoch FROM arte_rbac_user WHERE 1 = 0")));
    }

    private static Mono<Void> checkImportTables(Connection connection) {
        return Flux.just(
                        "SELECT request_hash, cleanup_epoch FROM arte_article_import_task WHERE 1 = 0",
                        "SELECT upload_id FROM arte_article_import_artifact WHERE 1 = 0",
                        "SELECT artifact_id, part_no FROM arte_article_import_blob_part WHERE 1 = 0")
                .concatMap(sql -> probe(connection, sql), 1).then();
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
    ArticleSearchFallbackGate articleSearchFallbackGate(ArticleSearchFallbackProperties properties, ObjectProvider<MeterRegistry> registries) {
        return new ArticleSearchFallbackGate(properties, registries.getIfUnique());
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
    ConnectionFactoryInitializer articleWritingSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just(
                        "SELECT access_restriction_mode FROM arte_article_document WHERE 1 = 0",
                        "SELECT canonical_json FROM arte_article_revision WHERE 1 = 0",
                        "SELECT draft_revision FROM arte_article_draft WHERE 1 = 0",
                        "SELECT folder_id, membership_generation FROM arte_article_location WHERE 1 = 0",
                        "SELECT parent_id FROM arte_article_folder WHERE 1 = 0",
                        "SELECT name FROM arte_article_revision_checkpoint WHERE 1 = 0")
                .concatMap(sql -> probe(connection, sql), 1).then());
        return initializer;
    }

    @Bean
    @ConditionalOnProperty(name = "arte.article.writing.enabled", havingValue = "true")
    ConnectionFactoryInitializer articleOrganizationSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just("collection", "collection_item", "personal",
                        "access_restriction_subject", "share_rule", "share_rule_exclusion", "share_rule_grant", "share_job")
                .concatMap(table -> probe(connection, "SELECT * FROM arte_article_" + table + " WHERE 1 = 0"), 1).then());
        return initializer;
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article", name = {"writing.enabled", "canvas.enabled"}, havingValue = "true")
    ConnectionFactoryInitializer articleCanvasSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just("canvas", "canvas_version", "canvas_draft", "canvas_link", "canvas_preview")
                .concatMap(table -> probe(connection, "SELECT 1 FROM arte_article_" + table + " WHERE 1 = 0"), 1).then());
        return initializer;
    }

    @Bean
    @ConditionalOnProperty(name = "arte.article.writing.enabled", havingValue = "true")
    ConnectionFactoryInitializer articleCollaborationSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just("comment_thread", "comment", "attachment", "attachment_link", "delivery_policy",
                        "delivery", "delivery_item", "delivery_asset", "link_session", "delivery_candidate", "export", "public_copy_source")
                .concatMap(table -> probe(connection, "SELECT * FROM arte_article_" + table + " WHERE 1 = 0"), 1)
                .then(Mono.defer(() -> probe(connection, "SELECT allow_copy FROM arte_article_delivery WHERE 1 = 0")))
                .then(Mono.defer(() -> probe(connection,
                        "SELECT attachment_id, token, lease_until FROM arte_article_attachment_storage_lease WHERE 1 = 0"))));
        return initializer;
    }

    @Bean
    @ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.ai.enabled"}, havingValue = "true")
    ConnectionFactoryInitializer articleAiSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just(
                        "SELECT conversation_id FROM arte_article_ai_conversation WHERE 1 = 0",
                        "SELECT plan_json, invocation_id FROM arte_article_ai_operation WHERE 1 = 0",
                        "SELECT section_digest FROM arte_article_section_summary WHERE 1 = 0",
                        "SELECT plan_json FROM arte_article_ai_preparation WHERE 1 = 0",
                        "SELECT id, expires_ms, payload FROM arte_article_chat_proposal WHERE 1 = 0")
                .concatMap(sql -> probe(connection, sql), 1).then());
        return initializer;
    }

    @Bean
    @ConditionalOnProperty(name = "arte.article.writing.enabled", havingValue = "true")
    ConnectionFactoryInitializer articleSearchSchemaCheck(ConnectionFactory connectionFactory,
                                                          @Value("${arte.article.search.elasticsearch.enabled:false}") boolean semantic) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just(
                        "SELECT fencing, applied_version FROM arte_article_search_work WHERE 1 = 0",
                        "SELECT active_generation, build_generation FROM arte_article_search_scope WHERE 1 = 0",
                        "SELECT sequence_no, kind FROM arte_article_notice WHERE 1 = 0")
                .concatMap(sql -> probe(connection, sql), 1)
                .then(Mono.defer(() -> semantic
                        ? probe(connection, "SELECT applied_model, applied_version, applied_fence, cleanup_pending FROM arte_article_semantic_work WHERE 1 = 0")
                        : Mono.empty())));
        return initializer;
    }

    @Bean
    @ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.ai.enabled"}, havingValue = "true")
    public ConnectionFactoryInitializer articleCanvasAiSchemaCheck(ConnectionFactory connectionFactory, R2dbcArticleCanvasAiHistory canvas,
                                                                   @Value("${arte.article.canvas.enabled:false}") boolean required) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just(
                        "SELECT id FROM arte_article_canvas_ai_material WHERE 1 = 0",
                        "SELECT id FROM arte_article_canvas_ai_thread WHERE 1 = 0",
                        "SELECT id, candidate_state, lease_until, fencing, next_attempt_at FROM arte_article_canvas_ai_turn WHERE 1 = 0",
                        "SELECT id FROM arte_article_canvas_ai_candidate WHERE 1 = 0",
                        "SELECT id FROM arte_article_canvas_ai_adoption WHERE 1 = 0")
                .concatMap(sql -> probe(connection, sql), 1)
                .then(Mono.<Void>fromRunnable(canvas::markSchemaAvailable))
                .onErrorResume(R2dbcException.class, failure -> {
                    if (failure.getErrorCode() != 1146 && failure.getErrorCode() != 1054) return Mono.error(failure);
                    if (!required) return Mono.empty();
                    return Mono.error(new IllegalStateException("请先执行 arte-article-ac11-b2-canvas-ddl-mysql.sql", failure));
                }));
        return initializer;
    }

    private static Mono<Void> probe(Connection connection, String sql) {
        return Flux.from(connection.createStatement(sql).execute()).concatMap(result -> result.map((row, metadata) -> 1), 1).then();
    }

}
