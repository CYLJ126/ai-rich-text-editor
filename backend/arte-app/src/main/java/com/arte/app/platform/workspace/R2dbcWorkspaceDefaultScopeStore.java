package com.arte.app.platform.workspace;

import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 使用共享 R2DBC 客户端读取默认工作空间的复合范围。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/01 21:35 ✾
 */
@Component
public final class R2dbcWorkspaceDefaultScopeStore implements WorkspaceDefaultScopeStore {
    private final DatabaseClient database;

    public R2dbcWorkspaceDefaultScopeStore(DatabaseClient database) {
        this.database = database;
    }

    @Override
    public Mono<Optional<Scope>> findDefaultScope(String subjectId) {
        return database.sql("""
                        SELECT default_tenant_id, default_workspace_id FROM arte_platform_workspace_preference WHERE subject_id = :subject
                        """).bind("subject", subjectId)
                .map((row, metadata) -> mapDefaultScope(row))
                .one().singleOptional();
    }

    @Override
    public Mono<Map<String, Scope>> findDefaultScopes(List<String> subjectIds) {
        if (subjectIds.isEmpty()) {
            return Mono.just(Map.of());
        }
        return database.sql("""
                        SELECT subject_id, default_tenant_id, default_workspace_id
                        FROM arte_platform_workspace_preference WHERE subject_id IN (:owners)
                        """).bind("owners", subjectIds)
                .map((row, metadata) -> Map.entry(row.get("subject_id", String.class), mapDefaultScope(row)))
                .all().collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private static Scope mapDefaultScope(Row row) {
        return new Scope(row.get("default_tenant_id", String.class), row.get("default_workspace_id", String.class));
    }
}
