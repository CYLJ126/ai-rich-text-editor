package com.arte.app.service.platform;

import com.arte.app.platform.persistence.mapper.PlatformWorkspaceQueries;
import com.arte.app.pojo.platform.PlatformWorkspaceDto;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceCandidateKey;
import com.arte.core.pojo.workspace.WorkspaceCandidatePage;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.spi.workspace.WorkspaceStore;
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.boot.test.context.TestComponent;

import java.util.List;
import java.util.Optional;

/**
 * 空间存储与稳定游标目录服务
 * <p>
 * 业务侧通过 core SPI 调用，数据库写入参与原物理库事务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:28 ✾
 */
@TestComponent
@Service("workspaceStoreService")
@ConditionalOnProperty(prefix = "arte.platform.persistence", name = "enabled", havingValue = "true")
public class WorkspaceStoreServiceImpl extends PlatformStoreSupport<PlatformWorkspaceQueries, PlatformWorkspaceDto> implements WorkspaceStore {

    public WorkspaceStoreServiceImpl(
            @Qualifier("platformWorkspaceQueries") PlatformWorkspaceQueries mapper,
            @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx) {
        super(mapper, tx);
    }

    @Override
    public Optional<Workspace> find(Scope scope) {
        return one(() -> baseMapper.selectScoped(scope, false), PlatformRecords::workspace);
    }

    @Override
    public Optional<Workspace> lock(Scope scope) {
        requireTenant(scope.tenantId());
        Optional<Workspace> found = one(() -> baseMapper.selectScoped(scope, true), PlatformRecords::workspace);
        found.ifPresent(v -> scopeHeld(scope));
        return found;
    }

    @Override
    public boolean insert(Workspace value) {
        requireTenant(value.scope().tenantId());
        boolean inserted = insertRecord(() -> baseMapper.insert(PlatformRecords.workspace(value)));
        if (inserted) {
            scopeHeld(value.scope());
        }
        return inserted;
    }

    @Override
    public boolean replace(Workspace value, long expected) {
        requireScope(value.scope());
        next(value.version(), expected);
        return updateRecord(() -> baseMapper.replaceCas(PlatformRecords.workspace(value), expected));
    }

    @Override
    public WorkspaceCandidatePage scanMembershipCandidates(String subject, WorkspaceCandidateKey after, int limit, String tenantId) {
        PlatformChecks.id(subject, "subjectId");
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Invalid scan limit");
        }
        PlatformWorkspaceDto key = null;
        if (after != null) {
            key = new PlatformWorkspaceDto();
            key.setTenantId(after.scope().tenantId());
            key.setId(after.scope().workspaceId());
            key.setCreatedAt(PlatformUtcTimes.encode(after.createdAt()));
        }
        if (tenantId != null) {
            PlatformChecks.id(tenantId, "tenantId");
            PlatformChecks.require(after == null || tenantId.equals(after.scope().tenantId()), "browse boundary outside tenant");
        }
        List<WorkspaceCandidateKey> rows = baseMapper.scanCandidates(subject, subjectDigest(subject), key, limit + 1, tenantId).stream()
                .map(row -> new WorkspaceCandidateKey(PlatformUtcTimes.decode(row.getCreatedAt()),
                        new Scope(row.getTenantId(), row.getId()))).toList();
        boolean more = rows.size() > limit;
        List<WorkspaceCandidateKey> records = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
        return new WorkspaceCandidatePage(records, !more);
    }
}
