package com.arte.app.platform.workspace;

import com.arte.core.pojo.platform.Scope;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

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
                .map((row, metadata) -> new Scope(row.get("default_tenant_id", String.class), row.get("default_workspace_id", String.class)))
                .one().singleOptional();
    }
}
