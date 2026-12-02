package com.arte.app.service.base;

import com.arte.app.pojo.base.SummaryDto;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

/**
 * 按目标 ID 和存量类型读取全局摘要。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 10:05 ✾
 */
final class R2dbcSummaryReadStore {
    private final DatabaseClient database;

    R2dbcSummaryReadStore(DatabaseClient database) {
        this.database = database;
    }

    /**
     * 读取唯一键对应的摘要，缺失时返回空结果。
     *
     * @param targetId 摘要的目标 ID
     * @param type 持久化的摘要类型
     * @return 摘要记录
     */
    Mono<SummaryDto> findByTargetAndType(Integer targetId, String type) {
        return database.sql("""
                        SELECT id, target_id, type, content FROM arte_base_summary
                        WHERE target_id = :targetId AND type = :type
                        """)
                .bind("targetId", targetId)
                .bind("type", type)
                .map((row, metadata) -> {
                    SummaryDto summary = new SummaryDto();
                    summary.setId(row.get("id", Integer.class));
                    summary.setTargetId(row.get("target_id", Integer.class));
                    summary.setType(row.get("type", String.class));
                    summary.setContent(row.get("content", String.class));
                    return summary;
                })
                .one();
    }
}
