package com.arte.app.service.base;

import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

/**
 * 在调用方的写事务中锁定和保存全局摘要。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 10:29 ✾
 */
final class R2dbcSummaryWriteStore {
    private static final String SAVE_MATCH = """
            SELECT id, target_id, type, content FROM arte_base_summary WHERE target_id = :targetId AND type = :type
            """;

    private final DatabaseClient database;

    R2dbcSummaryWriteStore(DatabaseClient database) {
        this.database = database;
    }

    /** 按自然键锁定摘要，提供主键时同时核对主键。 */
    Mono<Integer> findIdForUpdate(int targetId, String type, Integer requestedId) {
        String sql = SAVE_MATCH + (requestedId == null ? " FOR UPDATE" : " AND id = :id FOR UPDATE");
        DatabaseClient.GenericExecuteSpec query = database.sql(sql).bind("targetId", targetId).bind("type", type);
        if (requestedId != null) {
            query = query.bind("id", requestedId);
        }
        return query.mapValue(Integer.class).one();
    }

    /** 更新调用方已锁定的摘要，返回受影响行数。 */
    Mono<Long> updateContent(int id, String content) {
        return database.sql("UPDATE arte_base_summary SET content = :content WHERE id = :id")
                .bind("content", content).bind("id", id).fetch().rowsUpdated();
    }

    /** 插入摘要，主键由调用方显式提供或由数据库生成。 */
    Mono<Long> insert(int targetId, String type, Integer requestedId, String content) {
        String sql = requestedId == null
                ? "INSERT INTO arte_base_summary (target_id, type, content) VALUES (:targetId, :type, :content)"
                : "INSERT INTO arte_base_summary (id, target_id, type, content) VALUES (:id, :targetId, :type, :content)";
        DatabaseClient.GenericExecuteSpec query = database.sql(sql).bind("targetId", targetId).bind("type", type)
                .bind("content", content);
        if (requestedId != null) {
            query = query.bind("id", requestedId);
        }
        return query.fetch().rowsUpdated();
    }
}
