package com.arte.app.platform.article;

import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

/**
 * 保存文章 AI 准备快照和已固定的聊天提议，按有效期读取及清理。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 13:12 ✾
 */
final class R2dbcArticleAiPreparationStore {
    private final DatabaseClient database;

    R2dbcArticleAiPreparationStore(DatabaseClient database) {
        this.database = database;
    }

    Mono<String> prepared(String id) {
        return database.sql("SELECT plan_json FROM arte_article_ai_preparation WHERE id = :id")
                .bind("id", id).mapValue(String.class).one();
    }

    Mono<String> current(String id, long now) {
        return database.sql("SELECT plan_json FROM arte_article_ai_preparation WHERE id = :id AND expires_ms > :now")
                .bind("id", id).bind("now", now).mapValue(String.class).one();
    }

    Mono<Void> savePreparation(String key, long expiry, String encoded, long now) {
        return database.sql("""
                        SELECT id FROM arte_article_ai_preparation WHERE expires_ms <= :now ORDER BY expires_ms, id LIMIT 32
                        """).bind("now", now).mapValue(String.class).all().collectList()
                .filter(ids -> !ids.isEmpty()).flatMap(ids -> database.sql("""
                        DELETE FROM arte_article_ai_preparation WHERE id IN (:ids) AND expires_ms <= :now
                        """).bind("ids", ids).bind("now", now).then())
                .then(database.sql("""
                        INSERT INTO arte_article_ai_preparation (id, expires_ms, plan_json) VALUES (:id, :expires, :plan)
                        """).bind("id", key).bind("expires", expiry).bind("plan", encoded).fetch().rowsUpdated())
                .filter(updated -> updated == 1)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Article AI preparation registration failed"))).then();
    }

    Mono<Void> saveProposal(String id, long expiry, String payload, long now) {
        return database.sql("""
                        DELETE FROM arte_article_chat_proposal WHERE expires_ms <= :now ORDER BY expires_ms, id LIMIT 16
                        """).bind("now", now).then().then(database.sql("""
                        INSERT INTO arte_article_chat_proposal (id, expires_ms, payload)
                        VALUES (:id, :expires, :payload)
                        """).bind("id", id).bind("expires", expiry).bind("payload", payload).then());
    }

    Mono<String> proposal(String id, long now, boolean lock) {
        return database.sql("""
                        SELECT payload FROM arte_article_chat_proposal WHERE id = :id AND expires_ms > :now
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", id).bind("now", now).mapValue(String.class).one();
    }
}
