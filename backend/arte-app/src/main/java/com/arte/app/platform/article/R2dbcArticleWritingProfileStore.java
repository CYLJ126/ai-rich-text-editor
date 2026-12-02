package com.arte.app.platform.article;

import com.arte.article.contract.ArticleFailure;
import com.arte.article.infrastructure.ArticleGovernanceStore;
import com.arte.article.infrastructure.ArticleGovernanceStore.Versioned;
import com.arte.core.pojo.platform.Scope;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;

/**
 * 读取并锁定个人写作偏好和空间术语，以预期版本更新存量配置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:52 ✾
 */
final class R2dbcArticleWritingProfileStore {
    private final DatabaseClient database;

    R2dbcArticleWritingProfileStore(DatabaseClient database) {
        this.database = database;
    }

    <T> Mono<Versioned<T>> read(Scope scope, String subject, Class<T> type, T defaultValue) {
        return read(scope, subject, type, defaultValue, false);
    }

    <T> Mono<Versioned<T>> read(Scope scope, String subject, Class<T> type, T defaultValue, boolean lock) {
        return database.sql("SELECT version, profile_json FROM arte_article_writing_profile WHERE id = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", ArticleGovernanceStore.profileId(scope, subject))
                .map((row, metadata) -> new Versioned<>(row.get("version", Long.class),
                        ArticleGovernanceStore.readProfile(row.get("profile_json", String.class), type)))
                .one().defaultIfEmpty(new Versioned<>(0, defaultValue));
    }

    Mono<Long> lockVersion(String settingsId, Class<?> type) {
        return database.sql("SELECT version, profile_json FROM arte_article_writing_profile WHERE id = :id FOR UPDATE")
                .bind("id", settingsId).map((row, metadata) -> {
                    ArticleGovernanceStore.readProfile(row.get("profile_json", String.class), type);
                    return row.get("version", Long.class);
                }).one().defaultIfEmpty(0L);
    }

    Mono<Void> write(Scope scope, String id, long previous, String payload) {
        DatabaseClient.GenericExecuteSpec statement = previous == 0
                ? database.sql("""
                        INSERT INTO arte_article_writing_profile (id, tenant_id, workspace_id, version, profile_json)
                        VALUES (:id, :tenant, :workspace, 1, :payload)
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                : database.sql("""
                        UPDATE arte_article_writing_profile SET version = version + 1, profile_json = :payload
                        WHERE id = :id AND version = :previous
                        """).bind("previous", previous);
        return statement.bind("id", id).bind("payload", payload).fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class, failure -> new ArticleFailure(VERSION_CONFLICT)).then();
    }
}
