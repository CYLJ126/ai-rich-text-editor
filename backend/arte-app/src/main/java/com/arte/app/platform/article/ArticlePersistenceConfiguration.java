package com.arte.app.platform.article;

import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.R2dbcException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.connection.init.ConnectionFactoryInitializer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.sql.DataSource;

/**
 * 文章表使用应用 R2DBC 工厂核验，兼容业务仍使用平台 JDBC 事务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public class ArticlePersistenceConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
    ConnectionFactoryInitializer articleWritingSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just(
                        "SELECT access_restriction_mode FROM arte_article_document WHERE 1 = 0",
                        "SELECT canonical_json FROM arte_article_revision WHERE 1 = 0",
                        "SELECT draft_revision FROM arte_article_draft WHERE 1 = 0",
                        "SELECT folder_id FROM arte_article_location WHERE 1 = 0",
                        "SELECT parent_id FROM arte_article_folder WHERE 1 = 0",
                        "SELECT name FROM arte_article_revision_checkpoint WHERE 1 = 0")
                .concatMap(sql -> probe(connection, sql), 1).then());
        return initializer;
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article", name = {"writing.enabled", "organization.enabled"}, havingValue = "true")
    ConnectionFactoryInitializer articleOrganizationSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just("collection", "collection_item", "personal", "tag", "document_tag",
                        "access_restriction_subject", "share_rule", "share_rule_exclusion", "share_rule_grant", "folder_membership", "share_job")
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
    @ConditionalOnProperty(prefix = "arte.article", name = {"writing.enabled", "organization.enabled", "collaboration.enabled"}, havingValue = "true")
    ConnectionFactoryInitializer articleCollaborationSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just("comment_thread", "comment", "attachment", "attachment_link", "delivery_policy",
                        "delivery", "delivery_item", "delivery_asset", "link_session", "delivery_candidate", "export", "public_copy_source")
                .concatMap(table -> probe(connection, "SELECT * FROM arte_article_" + table + " WHERE 1 = 0"), 1)
                .then(Mono.defer(() -> probe(connection, "SELECT allow_copy FROM arte_article_delivery WHERE 1 = 0"))));
        return initializer;
    }

    @Bean
    @ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.article.ai-writing.enabled", "arte.article.ai-context.enabled",
            "arte.ai-new.enabled", "arte.ai-new-execution.enabled"}, havingValue = "true")
    ConnectionFactoryInitializer articleAiSchemaCheck(ConnectionFactory connectionFactory,
                                                       @Value("${arte.ai-new-action.enabled:false}") boolean actions,
                                                       @Value("${arte.article.ai-chat-proposal.enabled:false}") boolean proposals,
                                                       @Value("${arte.ai-new-chat-command.gate-enabled:false}") boolean chatCommands) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just(
                        "SELECT conversation_id FROM arte_article_ai_conversation WHERE 1 = 0",
                        "SELECT plan_json, invocation_id FROM arte_article_ai_operation WHERE 1 = 0",
                        "SELECT section_digest FROM arte_article_section_summary WHERE 1 = 0")
                .concatMap(sql -> probe(connection, sql), 1)
                .then(Mono.defer(() -> actions
                        ? probe(connection, "SELECT plan_json FROM arte_article_ai_preparation WHERE 1 = 0") : Mono.empty()))
                .then(Mono.defer(() -> proposals && chatCommands
                        ? probe(connection, "SELECT id, expires_ms, payload FROM arte_article_chat_proposal WHERE 1 = 0") : Mono.empty())));
        return initializer;
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article", name = {"writing.enabled", "organization.enabled", "collaboration.enabled", "search.enabled"},
            havingValue = "true")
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
    @ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.article.ai-context.enabled", "arte.ai-new.enabled",
            "arte.ai-new-execution.enabled", "arte.ai-new-action.enabled"}, havingValue = "true")
    public ConnectionFactoryInitializer articleCanvasAiSchemaCheck(ConnectionFactory connectionFactory, R2dbcArticleCanvasAiHistory canvas,
                                                                     @Value("${arte.article.canvas.ai.enabled:false}") boolean required) {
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

    @Bean("articlePersistenceContext")
    ArticlePersistenceContext articlePersistenceContext(
            @Qualifier("appDataSource") DataSource source,
            @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions) {
        return new ArticlePersistenceContext(source, transactions, true);
    }
}
