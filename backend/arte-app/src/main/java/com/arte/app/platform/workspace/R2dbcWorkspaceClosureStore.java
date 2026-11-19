package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.workspace.DefaultWorkspaceLifecycleService.Record;
import com.arte.core.enums.workspace.ClosureWorkStateEnum;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.ClosureBlocker;
import com.arte.core.pojo.workspace.ClosureOperation;
import com.arte.core.pojo.workspace.ClosureView;
import com.arte.core.pojo.workspace.ClosureWorkItem;
import io.r2dbc.spi.Row;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Set;

/**
 * 读取保留型关闭操作和工作项，并校验 JSON 与物理索引的一致性。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 20:01 ✾
 */
final class R2dbcWorkspaceClosureStore {
    private static final String GOVERNOR = """
            EXISTS(SELECT 1 FROM arte_platform_tenant t JOIN arte_platform_tenant_member tm ON tm.tenant_id = t.id
                WHERE t.id = c.tenant_id AND t.state = 0 AND tm.subject_id = :actor AND tm.state = 0
                  AND (tm.role = 0 OR EXISTS(SELECT 1 FROM arte_platform_workspace_member wm
                    WHERE wm.tenant_id = c.tenant_id AND wm.workspace_id = c.workspace_id
                      AND wm.subject_id = :actor AND wm.state = 0 AND wm.role = 0)))
            """;
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcWorkspaceClosureStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    Mono<Boolean> ready() {
        return database.sql("SELECT id, tenant_id, workspace_id, state, version, updated_at, payload FROM arte_platform_workspace_closure WHERE 1 = 0").then()
                .then(database.sql("SELECT operation_id, domain, work_key, version, fencing, lease_until, payload FROM arte_platform_workspace_closure_work WHERE 1 = 0").then())
                .thenReturn(true).onErrorReturn(DataAccessException.class, false);
    }

    Mono<ClosureOperation> lockOperation(Scope scope, String id) {
        return database.sql("""
                        SELECT * FROM arte_platform_workspace_closure
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("id", id)
                .map((row, metadata) -> operation(row)).one();
    }

    Mono<Void> insertOperation(ClosureOperation operation, CommandMeta meta) {
        return R2dbcWorkspaceWriteService.writeOne(database.sql("""
                        INSERT INTO arte_platform_workspace_closure (id, tenant_id, workspace_id, state, version, updated_at, payload)
                        VALUES (:id, :tenant, :space, :state, :version, :updated, :payload)
                        """).bind("id", operation.id()).bind("tenant", operation.scope().tenantId())
                .bind("space", operation.scope().workspaceId()).bind("state", operation.state().getValue())
                .bind("version", operation.version()).bind("updated", PlatformUtcTimes.encode(operation.updatedAt()))
                .bind("payload", json.write(operation)), meta);
    }

    Mono<Void> ensureWork(ClosureOperation operation, String domain) {
        var item = new ClosureWorkItem(operation.id(), operation.scope(), domain, "retention", Set.of(operation.scope().workspaceId()),
                ClosureWorkStateEnum.PENDING, 0, null, null, null);
        return database.sql("""
                        INSERT INTO arte_platform_workspace_closure_work (operation_id, domain, work_key, version, fencing, lease_until, payload)
                        VALUES (:id, :domain, :key, 0, 0, NULL, :payload)
                        """).bind("id", item.operationId()).bind("domain", domain).bind("key", item.workKey())
                .bind("payload", json.write(new WorkSnapshot(item, List.of()))).then()
                .onErrorResume(DuplicateKeyException.class, failure -> Mono.empty());
    }

    Mono<ClosureView> view(ClosureOperation operation) {
        return database.sql("""
                        SELECT * FROM arte_platform_workspace_closure_work
                        WHERE operation_id = :id ORDER BY domain, work_key
                        """).bind("id", operation.id()).map((row, metadata) -> work(row, operation)).all()
                .concatMapIterable(WorkSnapshot::blockers).collectList()
                .map(blockers -> new ClosureView(operation.id(), operation.scope(), operation.state(), blockers, operation.version()));
    }

    Mono<PageResult<Record>> listForGovernor(String subject, PageQuery query) {
        long offset = Math.multiplyExact(query.current() - 1, query.size());
        return database.sql("SELECT COUNT(*) FROM arte_platform_workspace_closure c WHERE " + GOVERNOR)
                .bind("actor", subject).mapValue(Long.class).one().flatMap(total -> list(subject, query.size(), offset).collectList()
                        .map(records -> new PageResult<>(query.current(), query.size(), total, records)));
    }

    private Flux<Record> list(String subject, long size, long offset) {
        return database.sql("""
                        SELECT c.*, w.name AS workspace_name FROM arte_platform_workspace_closure c
                        JOIN arte_platform_workspace w ON w.tenant_id = c.tenant_id AND w.id = c.workspace_id
                        WHERE
                        """ + GOVERNOR + " ORDER BY c.updated_at, c.id LIMIT :size OFFSET :offset")
                .bind("actor", subject).bind("size", size).bind("offset", offset)
                .map((row, metadata) -> new NamedOperation(row.get("workspace_name", String.class), operation(row)))
                .all().collectList().flatMapMany(Flux::fromIterable)
                .concatMap(named -> view(named.operation()).map(closure -> new Record(named.workspaceName(), closure)), 1);
    }

    private ClosureOperation operation(Row row) {
        var value = json.read(row.get("payload", String.class), ClosureOperation.class);
        if (!value.id().equals(row.get("id", String.class)) || !value.scope().tenantId().equals(row.get("tenant_id", String.class))
                || !value.scope().workspaceId().equals(row.get("workspace_id", String.class))
                || value.version() != row.get("version", Long.class) || !value.state().getValue().equals(row.get("state", Integer.class)))
            throw new IllegalStateException("Invalid closure envelope");
        return value;
    }

    private WorkSnapshot work(Row row, ClosureOperation operation) {
        var value = json.read(row.get("payload", String.class), WorkSnapshot.class);
        var item = value.item();
        if (!item.scope().equals(operation.scope()) || !item.operationId().equals(row.get("operation_id", String.class))
                || !item.domain().equals(row.get("domain", String.class)) || !item.workKey().equals(row.get("work_key", String.class))
                || item.version() != row.get("version", Long.class))
            throw new IllegalStateException("Invalid closure work envelope");
        return value;
    }

    /**
     * 保持与已有关闭工作项 JSON 的结构一致。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 20:01 ✾
     */
    private record WorkSnapshot(ClosureWorkItem item, List<ClosureBlocker> blockers) {
        private WorkSnapshot {
            blockers = List.copyOf(blockers);
        }
    }

    /**
     * 列表中工作区名称与同一快照中的关闭操作。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 20:01 ✾
     */
    private record NamedOperation(String workspaceName, ClosureOperation operation) {
    }
}
