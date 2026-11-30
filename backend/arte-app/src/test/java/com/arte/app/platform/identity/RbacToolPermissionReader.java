package com.arte.app.platform.identity;

import com.arte.app.platform.fixture.FixtureDatabase;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 在 app 物理库的当前事务读取既有 RBAC 关系，不使用登录缓存或 ThreadLocal 路由。
 * 关系与角色使用锁定读，允许依据持续到本次工具变更提交；不创建新权限权威。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 12:52 ✾
 */
public final class RbacToolPermissionReader {
    private final FixtureDatabase source;
    private final Permissions mapper;

    public RbacToolPermissionReader(FixtureDatabase source, Permissions queries) {
        this.source = Objects.requireNonNull(source);
        this.mapper = Objects.requireNonNull(queries);
    }

    @FunctionalInterface
    public interface Factory {
        RbacToolPermissionReader create(FixtureDatabase source);
    }

    /**
     * 与既有 pcs 一致支持 admin 操作标记；空间资格仍单独检查，角色名称不自动等于权限。
     */
    public Set<String> current(String accountName) {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || !source.transactionActive())
            throw new IllegalStateException("Current RBAC reads require platformFixtureDatabase transaction");
        return RbacAuthorizationReads.read(source, this, accountName, () -> load(accountName, true));
    }

    /**
     * 供页面资格展示，最终写入仍须使用 current。
     */
    public Set<String> snapshot(String accountName) {
        return load(accountName, false);
    }

    private Set<String> load(String accountName, boolean current) {
        var direct = mapper.relations(accountName, "user_to_operation", current);
        var roles = mapper.relations(accountName, "user_to_role", current);
        if (direct.size() > 256 || roles.size() > 256)
            throw new AccessDeniedException("RBAC relation capacity exceeded");
        var result = new HashSet<>(direct);
        if (!roles.isEmpty()) {
            var active = mapper.roles(roles, current).stream().filter(r -> "1".equals(r.status())).map(RoleState::code).sorted().toList();
            if (!active.isEmpty()) {
                var inherited = mapper.roleOperations(active, current);
                if (inherited.size() > 1024) throw new AccessDeniedException("RBAC operation capacity exceeded");
                result.addAll(inherited);
            }
        }
        return Set.copyOf(result);
    }

    public record RoleState(String code, String status) {
    }

    public interface Permissions {
        List<String> relations(String name, String kind, boolean current);

        List<RoleState> roles(List<String> codes, boolean current);

        List<String> roleOperations(List<String> codes, boolean current);
    }
}
